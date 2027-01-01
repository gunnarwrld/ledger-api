package dev.ledgerforge.ledger.service

import com.jayway.jsonpath.JsonPath
import dev.ledgerforge.ledger.support.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
// Its own pool: close it, or the cached contexts together use up PostgreSQL's connections.
@DirtiesContext
@TestPropertySource(
    properties = [
        "spring.datasource.hikari.maximum-pool-size=40",
        "spring.datasource.hikari.connection-timeout=10000",
        "server.error.include-message=always",
        "server.error.include-binding-errors=always",
        "spring.task.scheduling.enabled=false",
    ],
)
class AccountCreationIdempotencyIntegrationTest
    @Autowired
    constructor(
        private val jdbc: JdbcTemplate,
        private val mvc: MockMvc,
    ) {
        @LocalServerPort
        private var port: Int = 0

        private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

        @BeforeEach
        fun clearLedger() {
            jdbc.execute(
                "TRUNCATE TABLE holds, idempotency_records, postings, journal_entries, accounts RESTART IDENTITY CASCADE",
            )
        }

        @Test
        fun `creating an account without an idempotency key still opens a new wallet each time`() {
            val first = postJson("/api/v1/accounts", accountJson("Plain", "SEK", 100))
            val second = postJson("/api/v1/accounts", accountJson("Plain", "SEK", 100))
            assertEquals(HttpStatus.CREATED, first.statusCode, first.body)
            assertEquals(HttpStatus.CREATED, second.statusCode, second.body)
            assertTrue(JsonPath.read<String>(first.body, "$.id") != JsonPath.read<String>(second.body, "$.id"))
            assertEquals(2L, countEntries("OPENING_BALANCE"))
        }

        @Test
        fun `replaying account creation with the same key returns the same account and posts once`() {
            val body = accountJson("Replay", "SEK", 1_000)
            val first = postJson("/api/v1/accounts", body, "account-once")
            val destination = createAccount("Destination", "SEK", 0)
            val accountId = UUID.fromString(JsonPath.read(first.body, "$.id"))
            assertEquals(HttpStatus.CREATED, postTransfer("spend", accountId, destination, 250).statusCode)

            val replay = postJson("/api/v1/accounts", body, "account-once")
            assertEquals(HttpStatus.CREATED, first.statusCode, first.body)
            assertEquals(HttpStatus.CREATED, replay.statusCode, replay.body)
            assertEquals(JsonPath.read<String>(first.body, "$.id"), JsonPath.read<String>(replay.body, "$.id"))
            assertEquals(first.headers.location, replay.headers.location)
            assertEquals("/api/v1/accounts/$accountId", replay.headers.location?.path)
            assertEquals(750, JsonPath.read<Int>(replay.body, "$.balanceMinor"))
            assertEquals(1L, countEntries("OPENING_BALANCE"))
            assertEquals(1L, countAccountCreationKeys())
        }

        @Test
        fun `reusing an account idempotency key with different content conflicts`() {
            val first = postJson("/api/v1/accounts", accountJson("One", "SEK", 100), "account-conflict")
            val conflict = postJson("/api/v1/accounts", accountJson("Two", "SEK", 100), "account-conflict")
            assertEquals(HttpStatus.CREATED, first.statusCode, first.body)
            assertEquals(HttpStatus.CONFLICT, conflict.statusCode, conflict.body)
            assertEquals(1L, countCustomerAccounts())
            assertEquals(1L, countEntries("OPENING_BALANCE"))
        }

        @Test
        fun `account creation hash treats a pipe in the name as part of the name`() {
            val first = postJson("/api/v1/accounts", accountJson("Cash|SEK", "SEK", 50), "pipe-name")
            val replay = postJson("/api/v1/accounts", accountJson("Cash|SEK", "SEK", 50), "pipe-name")
            val other = postJson("/api/v1/accounts", accountJson("Cash", "SEK", 50), "pipe-name")
            assertEquals(HttpStatus.CREATED, first.statusCode, first.body)
            assertEquals(HttpStatus.CREATED, replay.statusCode, replay.body)
            assertEquals(JsonPath.read<String>(first.body, "$.id"), JsonPath.read<String>(replay.body, "$.id"))
            assertEquals(HttpStatus.CONFLICT, other.statusCode, other.body)
        }

        @Test
        fun `a refused account creation leaves the idempotency key free`() {
            val refused = postJson("/api/v1/accounts", accountJson("Nope", "ZZZ", 0), "reuse-after-refuse")
            assertEquals(HttpStatus.BAD_REQUEST, refused.statusCode, refused.body)
            assertEquals(0L, countAccountCreationKeys())

            val created = postJson("/api/v1/accounts", accountJson("Nope", "SEK", 0), "reuse-after-refuse")
            assertEquals(HttpStatus.CREATED, created.statusCode, created.body)
            assertEquals(1L, countAccountCreationKeys())
        }

        @Test
        fun `blank or too long account idempotency keys are refused`() {
            val blank = postJson("/api/v1/accounts", accountJson("Blank", "SEK", 0), " ")
            val tooLong = postJson("/api/v1/accounts", accountJson("Long", "SEK", 0), "k".repeat(129))
            assertEquals(HttpStatus.BAD_REQUEST, blank.statusCode, blank.body)
            assertEquals(HttpStatus.BAD_REQUEST, tooLong.statusCode, tooLong.body)
            assertEquals(0L, countCustomerAccounts())
        }

        @Test
        fun `concurrent retries of one account idempotency key create one wallet`() {
            val body = accountJson("Shared", "SEK", 400)
            val responses = parallel(16) { postLive("/api/v1/accounts", body, "same-account-key") }
            assertTrue(responses.all { it.statusCode == HttpStatus.CREATED }, responses.joinToString { describe(it) })
            val ids = responses.map { JsonPath.read<String>(it.body, "$.id") }.toSet()
            assertEquals(1, ids.size)
            val locations = responses.map { it.headers.location?.path }.toSet()
            assertEquals(setOf("/api/v1/accounts/${ids.first()}"), locations)
            assertEquals(1L, countCustomerAccounts())
            assertEquals(1L, countEntries("OPENING_BALANCE"))
            assertEquals(400L, cashBalance("SEK"))
        }

        @Test
        fun `keyed and unkeyed opening balances still survive the cash account race`() {
            val responses =
                parallel(12) { index ->
                    val json = accountJson("Race-$index", "SEK", 100)
                    if (index % 2 == 0) {
                        postLive("/api/v1/accounts", json, "race-key-$index")
                    } else {
                        postLive("/api/v1/accounts", json)
                    }
                }
            val unexpected = responses.filter { it.statusCode.value() != 201 }
            assertEquals(emptyList<String>(), unexpected.map { describe(it) })
            assertEquals(12, responses.map { JsonPath.read<String>(it.body, "$.id") }.toSet().size)
            assertEquals(1_200L, cashBalance("SEK"))
            assertEquals(12L, countEntries("OPENING_BALANCE"))
            assertEquals(6L, countAccountCreationKeys())
        }

        private fun createAccount(
            name: String,
            currency: String,
            opening: Long,
        ): UUID {
            val response = postJson("/api/v1/accounts", accountJson(name, currency, opening))
            assertEquals(HttpStatus.CREATED, response.statusCode, response.body)
            return UUID.fromString(JsonPath.read(response.body, "$.id"))
        }

        private fun postTransfer(
            key: String,
            sourceId: UUID,
            destinationId: UUID,
            amount: Long,
        ): ResponseEntity<String> =
            postJson(
                "/api/v1/transfers",
                """
                {
                  "sourceAccountId":"$sourceId",
                  "destinationAccountId":"$destinationId",
                  "amountMinor":$amount,
                  "currencyCode":"SEK"
                }
                """.trimIndent(),
                key,
            )

        private fun accountJson(
            name: String,
            currency: String,
            opening: Long,
        ): String = """{"name":"$name","currencyCode":"$currency","openingBalanceMinor":$opening}"""

        private fun postLive(
            path: String,
            json: String,
            idempotencyKey: String? = null,
        ): ResponseEntity<String> {
            val builder =
                HttpRequest
                    .newBuilder()
                    .uri(URI.create("http://127.0.0.1:$port$path"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
            if (idempotencyKey != null) {
                builder.header("Idempotency-Key", idempotencyKey)
            }
            val response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            val headers = HttpHeaders()
            response.headers().firstValue("content-type").ifPresent { headers.contentType = MediaType.parseMediaType(it) }
            response.headers().firstValue("location").ifPresent { headers.location = URI.create(it) }
            return ResponseEntity.status(response.statusCode()).headers(headers).body(response.body())
        }

        private fun postJson(
            path: String,
            json: String,
            idempotencyKey: String? = null,
        ): ResponseEntity<String> {
            val request = post(path).contentType(MediaType.APPLICATION_JSON).content(json)
            if (idempotencyKey != null) {
                request.header("Idempotency-Key", idempotencyKey)
            }
            val response = mvc.perform(request).andReturn().response
            val headers = HttpHeaders()
            response.contentType?.let { headers.contentType = MediaType.parseMediaType(it) }
            response.getHeader("Location")?.let { headers.location = URI.create(it) }
            return ResponseEntity.status(response.status).headers(headers).body(response.contentAsString)
        }

        private fun cashBalance(currency: String): Long =
            jdbc.queryForObject(
                "select balance_minor from accounts where system_key = ?",
                Long::class.java,
                "CASH:$currency",
            )!!

        private fun countEntries(entryType: String): Long =
            jdbc.queryForObject(
                "select count(*) from journal_entries where entry_type = ?",
                Long::class.java,
                entryType,
            )!!

        private fun countCustomerAccounts(): Long =
            jdbc.queryForObject("select count(*) from accounts where kind = 'CUSTOMER_WALLET'", Long::class.java)!!

        private fun countAccountCreationKeys(): Long = jdbc.queryForObject("select count(*) from account_creation_keys", Long::class.java)!!

        private fun describe(response: ResponseEntity<String>): String = "${response.statusCode.value()} ${response.body}"

        private fun <T> parallel(
            times: Int,
            action: (Int) -> T,
        ): List<T> {
            val ready = CountDownLatch(times)
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(times)
            try {
                val futures =
                    (0 until times).map { index ->
                        executor.submit<T> {
                            ready.countDown()
                            check(start.await(20, TimeUnit.SECONDS)) { "workers missed the start barrier" }
                            action(index)
                        }
                    }
                assertTrue(ready.await(20, TimeUnit.SECONDS), "workers did not reach the start barrier")
                start.countDown()
                return futures.map { it.get(60, TimeUnit.SECONDS) }
            } finally {
                executor.shutdownNow()
            }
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
