package dev.ledgerforge.ledger.service

import com.jayway.jsonpath.JsonPath
import dev.ledgerforge.ledger.support.HeldSumStatementInspector
import dev.ledgerforge.ledger.support.HoldTestClockConfiguration
import dev.ledgerforge.ledger.support.MutableClock
import dev.ledgerforge.ledger.support.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Races in the hold flow that need a transaction held open at a chosen point:
 * a capture waiting on the wallet lock, overlapping raw hold inserts, and a capture
 * committed between the two reads of an account balance.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(HoldTestClockConfiguration::class)
@TestPropertySource(
    properties = [
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=" +
            "dev.ledgerforge.ledger.support.HeldSumStatementInspector",
        "spring.task.scheduling.enabled=false",
        "ledger.holds.sweep-interval=PT24H",
    ],
)
class HoldRaceIntegrationTest
    @Autowired
    constructor(
        private val jdbc: JdbcTemplate,
        private val mvc: MockMvc,
        private val clock: MutableClock,
        private val dataSource: DataSource,
    ) {
        @BeforeEach
        fun reset() {
            HeldSumStatementInspector.beforeHeldSum.set(null)
            clock.set(Instant.parse("2026-06-01T00:00:00Z"))
            jdbc.execute(
                "TRUNCATE TABLE holds, idempotency_records, postings, journal_entries, accounts RESTART IDENTITY CASCADE",
            )
        }

        @AfterEach
        fun clearHook() {
            HeldSumStatementInspector.beforeHeldSum.set(null)
        }

        @ParameterizedTest
        @ValueSource(strings = ["/balance", ""])
        fun `posted and held amounts come from one snapshot when a full capture lands between the reads`(suffix: String) {
            val wallet = createAccount("Wallet", 100)
            val destination = createAccount("Destination", 0)
            val holdId = createHold(wallet, 100)
            val executor = Executors.newSingleThreadExecutor()
            try {
                HeldSumStatementInspector.beforeHeldSum.set {
                    val status =
                        executor
                            .submit<Int> {
                                postCapture("capture-between-reads", wallet, destination, 100, holdId).status
                            }.get(30, TimeUnit.SECONDS)
                    check(status == 201) { "capture between the reads failed with $status" }
                }

                val response = mvc.perform(get("/api/v1/accounts/$wallet$suffix")).andReturn().response
                assertEquals(200, response.status, response.contentAsString)
                assertNull(HeldSumStatementInspector.beforeHeldSum.get(), "the capture did not run between the reads")

                val body = response.contentAsString
                val posted = JsonPath.read<Number>(body, "$.balanceMinor").toLong()
                val held = JsonPath.read<Number>(body, "$.heldMinor").toLong()
                val available = JsonPath.read<Number>(body, "$.availableMinor").toLong()
                // Before the capture: 100 posted, 100 held. After: 0 and 0. Never 100 posted with 0 held.
                assertEquals(posted, held, body)
                assertEquals(0L, available, body)
            } finally {
                executor.shutdownNow()
            }
        }

        @Test
        fun `a capture that waits on the wallet lock past expiry is refused`() {
            val source = createAccount("Source", 1_000)
            val destination = createAccount("Destination", 0)
            val holdId = createHold(source, 400, ttlSeconds = 60)
            val executor = Executors.newSingleThreadExecutor()
            try {
                dataSource.connection.use { blocker ->
                    blocker.autoCommit = false
                    blocker.prepareStatement("select id from accounts where id = ? for update").use { statement ->
                        statement.setObject(1, source)
                        statement.executeQuery().close()
                    }
                    val capture =
                        executor.submit<Pair<Int, String>> {
                            val response = postCapture("blocked-capture", source, destination, 400, holdId)
                            response.status to response.contentAsString
                        }
                    awaitLockWaiter(capture)
                    clock.advance(Duration.ofSeconds(61))
                    blocker.commit()

                    val (status, body) = capture.get(30, TimeUnit.SECONDS)
                    assertEquals(422, status, body)
                    assertEquals("HOLD_EXPIRED", JsonPath.read(body, "$.code"))
                }
            } finally {
                executor.shutdownNow()
            }
            assertEquals(1_000L, postedBalance(source))
            assertEquals("EXPIRED", jdbc.queryForObject("select status from holds where id = ?", String::class.java, holdId))
            assertEquals(
                0L,
                jdbc.queryForObject("select count(*) from journal_entries where entry_type = 'TRANSFER'", Long::class.java),
            )
        }

        @Test
        fun `overlapping raw hold inserts cannot both pass the deferred balance check`() {
            val wallet = createAccount("Everyday", 100)
            val executor = Executors.newSingleThreadExecutor()
            try {
                dataSource.connection.use { first ->
                    dataSource.connection.use { second ->
                        first.autoCommit = false
                        second.autoCommit = false
                        insertRawHold(first, wallet, 60, "raw-overlap-1")
                        insertRawHold(second, wallet, 60, "raw-overlap-2")
                        // Run the deferred check now, inside the still-open first transaction.
                        first.createStatement().use { it.execute(CHECK_HOLDS_NOW) }

                        val secondCheck =
                            executor.submit<Unit> {
                                second.createStatement().use { it.execute(CHECK_HOLDS_NOW) }
                                second.commit()
                            }
                        awaitLockWaiter(secondCheck)
                        first.commit()

                        val failure = assertThrows(ExecutionException::class.java) { secondCheck.get(30, TimeUnit.SECONDS) }
                        assertTrue(failure.cause is SQLException, "expected a database error but got ${failure.cause}")
                        second.rollback()
                    }
                }
            } finally {
                executor.shutdownNow()
            }
            assertEquals(60L, activeHeld(wallet))
            assertTrue(activeHeld(wallet) <= postedBalance(wallet))
        }

        private fun postCapture(
            key: String,
            source: UUID,
            destination: UUID,
            amount: Long,
            holdId: UUID,
        ) = mvc
            .perform(
                post("/api/v1/transfers")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", key)
                    .content(
                        """
                        {
                          "sourceAccountId":"$source",
                          "destinationAccountId":"$destination",
                          "amountMinor":$amount,
                          "currencyCode":"SEK",
                          "holdId":"$holdId"
                        }
                        """.trimIndent(),
                    ),
            ).andReturn()
            .response

        private fun postedBalance(accountId: UUID): Long =
            jdbc.queryForObject("select balance_minor from accounts where id = ?", Long::class.java, accountId)!!

        private fun activeHeld(accountId: UUID): Long =
            jdbc.queryForObject(
                "select coalesce(sum(amount_minor - captured_minor), 0) from holds where account_id = ? and status = 'ACTIVE'",
                Long::class.java,
                accountId,
            )!!

        private fun insertRawHold(
            connection: Connection,
            accountId: UUID,
            amount: Long,
            key: String,
        ) {
            connection
                .prepareStatement(
                    """
                    insert into holds (
                        id, account_id, amount_minor, captured_minor, currency_code, status,
                        expires_at, created_at, idempotency_key, request_hash, version
                    ) values (?, ?, ?, 0, 'SEK', 'ACTIVE', now() + interval '1 hour', now(), ?, ?, 0)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, accountId)
                    statement.setLong(3, amount)
                    statement.setString(4, key)
                    statement.setString(5, "a".repeat(64))
                    statement.executeUpdate()
                }
        }

        /** Waits until a backend is blocked on a lock, or until [work] has already finished. */
        private fun awaitLockWaiter(work: Future<*>) {
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (System.nanoTime() < deadline) {
                if (work.isDone) return
                val waiting =
                    jdbc.queryForObject(
                        "select count(*) from pg_stat_activity where wait_event_type = 'Lock' and datname = current_database()",
                        Long::class.java,
                    )!!
                if (waiting > 0) return
                Thread.sleep(20)
            }
            error("no backend started waiting on a lock")
        }

        private fun createAccount(
            name: String,
            opening: Long,
        ): UUID {
            val response =
                mvc
                    .perform(
                        post("/api/v1/accounts")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"name":"$name","currencyCode":"SEK","openingBalanceMinor":$opening}"""),
                    ).andReturn()
                    .response
            assertEquals(201, response.status, response.contentAsString)
            return UUID.fromString(JsonPath.read(response.contentAsString, "$.id"))
        }

        private fun createHold(
            accountId: UUID,
            amount: Long,
            ttlSeconds: Long = 900,
        ): UUID {
            val response =
                mvc
                    .perform(
                        post("/api/v1/holds")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Idempotency-Key", "snapshot-hold-$accountId")
                            .content("""{"accountId":"$accountId","amountMinor":$amount,"currencyCode":"SEK","ttlSeconds":$ttlSeconds}"""),
                    ).andReturn()
                    .response
            assertEquals(201, response.status, response.contentAsString)
            return UUID.fromString(JsonPath.read(response.contentAsString, "$.id"))
        }

        companion object {
            private const val CHECK_HOLDS_NOW = "set constraints holds_within_balance immediate"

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
