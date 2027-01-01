package dev.ledgerforge.ledger.service

import com.jayway.jsonpath.JsonPath
import dev.ledgerforge.ledger.support.HeldSumStatementInspector
import dev.ledgerforge.ledger.support.HoldTestClockConfiguration
import dev.ledgerforge.ledger.support.MutableClock
import dev.ledgerforge.ledger.support.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

@SpringBootTest
@AutoConfigureMockMvc
@Import(HoldTestClockConfiguration::class)
// Its own pool: close it, or the cached contexts together use up PostgreSQL's connections.
@DirtiesContext
@TestPropertySource(
    properties = [
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=" +
            "dev.ledgerforge.ledger.support.HeldSumStatementInspector",
        "spring.task.scheduling.enabled=false",
        "ledger.holds.sweep-interval=PT24H",
    ],
)
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HoldGetReadRaceIntegrationTest
    @Autowired
    constructor(
        private val jdbc: JdbcTemplate,
        private val mvc: MockMvc,
        private val clock: MutableClock,
        private val dataSource: DataSource,
    ) {
        @BeforeEach
        fun reset() {
            clock.set(Instant.parse("2026-06-01T00:00:00Z"))
            jdbc.execute(
                "TRUNCATE TABLE holds, idempotency_records, postings, journal_entries, accounts RESTART IDENTITY CASCADE",
            )
        }

        @AfterEach
        fun clearHook() {
            HeldSumStatementInspector.beforeHeldSum.set(null)
        }

        @Test
        fun `replaying an account creation reads the amounts like GET does while holds keep expiring`() {
            val wallet = createAccount("Wallet", 1_000, key = "wallet-once")
            val start = clock.instant()
            for (i in 0 until 5) {
                clock.set(start.minusSeconds(60).plusMillis(5L + 10 * i))
                createHold(wallet, 10L * (i + 1), ttlSeconds = 60, key = "expiring-$i")
            }
            clock.set(start)
            val statements = AtomicInteger()
            lateinit var eachStatement: () -> Unit
            eachStatement = {
                clock.advance(Duration.ofMillis(10))
                if (statements.incrementAndGet() < 5) HeldSumStatementInspector.beforeHeldSum.set(eachStatement)
            }
            HeldSumStatementInspector.beforeHeldSum.set(eachStatement)

            val response = postAccount("Wallet", 1_000, "wallet-once")
            assertEquals(201, response.status, response.contentAsString)
            assertEquals(wallet.toString(), JsonPath.read(response.contentAsString, "$.id"))
            assertEquals(5, statements.get(), "four reads that each saw a hold expire, then the locked one")
            assertEquals(1_000, JsonPath.read<Int>(response.contentAsString, "$.balanceMinor"))
            assertEquals(50, JsonPath.read<Int>(response.contentAsString, "$.heldMinor"))
        }

        @Test
        fun `GET hold returns without waiting on a wallet write lock and sees a committed release`() {
            val wallet = createAccount("Wallet", 1_000)
            val holdId = createHold(wallet, 400)
            val executor = Executors.newSingleThreadExecutor()
            try {
                dataSource.connection.use { blocker ->
                    blocker.autoCommit = false
                    blocker.prepareStatement("select id from accounts where id = ? for update").use { statement ->
                        statement.setObject(1, wallet)
                        statement.executeQuery().close()
                    }
                    val read =
                        executor.submit<MockHttpServletResponse> {
                            mvc.perform(get("/api/v1/holds/$holdId")).andReturn().response
                        }
                    val response = read.get(5, TimeUnit.SECONDS)
                    assertEquals(200, response.status, response.contentAsString)
                    assertEquals("ACTIVE", JsonPath.read(response.contentAsString, "$.status"))
                    assertEquals(400, JsonPath.read<Int>(response.contentAsString, "$.remainingMinor"))

                    blocker
                        .prepareStatement(
                            "update holds set status = 'RELEASED', resolved_at = now() where id = ?",
                        ).use { statement ->
                            statement.setObject(1, holdId)
                            statement.executeUpdate()
                        }
                    blocker.commit()
                }
            } finally {
                executor.shutdownNow()
            }
            val after = mvc.perform(get("/api/v1/holds/$holdId")).andReturn().response
            assertEquals(200, after.status, after.contentAsString)
            assertEquals("RELEASED", JsonPath.read(after.contentAsString, "$.status"))
            assertEquals(400, JsonPath.read<Int>(after.contentAsString, "$.remainingMinor"))
        }

        private fun postAccount(
            name: String,
            opening: Long,
            key: String?,
        ): MockHttpServletResponse {
            val request =
                post("/api/v1/accounts")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"name":"$name","currencyCode":"SEK","openingBalanceMinor":$opening}""")
            if (key != null) request.header("Idempotency-Key", key)
            return mvc.perform(request).andReturn().response
        }

        private fun createAccount(
            name: String,
            opening: Long,
            key: String? = null,
        ): UUID {
            val response = postAccount(name, opening, key)
            assertEquals(201, response.status, response.contentAsString)
            return UUID.fromString(JsonPath.read(response.contentAsString, "$.id"))
        }

        private fun createHold(
            accountId: UUID,
            amount: Long,
            ttlSeconds: Long = 900,
            key: String = "get-hold",
        ): UUID {
            val response =
                mvc
                    .perform(
                        post("/api/v1/holds")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Idempotency-Key", key)
                            .content(
                                """{"accountId":"$accountId","amountMinor":$amount,"currencyCode":"SEK","ttlSeconds":$ttlSeconds}""",
                            ),
                    ).andReturn()
                    .response
            assertEquals(201, response.status, response.contentAsString)
            return UUID.fromString(JsonPath.read(response.contentAsString, "$.id"))
        }

        companion object {
            @DynamicPropertySource
            @JvmStatic
            fun datasource(registry: DynamicPropertyRegistry) {
                val postgres = PostgresTestcontainersConfiguration.container
                registry.add("spring.datasource.url", postgres::getJdbcUrl)
                registry.add("spring.datasource.username", postgres::getUsername)
                registry.add("spring.datasource.password", postgres::getPassword)
            }
        }
    }
