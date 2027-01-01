package dev.ledgerforge.ledger.service

import com.jayway.jsonpath.JsonPath
import dev.ledgerforge.ledger.support.HoldTestClockConfiguration
import dev.ledgerforge.ledger.support.MutableClock
import dev.ledgerforge.ledger.support.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(HoldTestClockConfiguration::class)
// Its own pool: close it, or the cached contexts together use up PostgreSQL's connections.
@DirtiesContext
@TestPropertySource(
    properties = [
        "spring.datasource.hikari.maximum-pool-size=40",
        "spring.datasource.hikari.connection-timeout=10000",
        "server.error.include-message=always",
        "spring.task.scheduling.enabled=false",
        "ledger.holds.sweep-interval=PT24H",
        "ledger.holds.max-active-per-account=20",
        "ledger.holds.list-limit=2",
    ],
)
class HoldIssueFixesIntegrationTest
    @Autowired
    constructor(
        private val jdbc: JdbcTemplate,
        private val mvc: MockMvc,
        private val clock: MutableClock,
        private val expiryJob: HoldExpiryJob,
    ) {
        @LocalServerPort
        private var port: Int = 0

        private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

        @BeforeEach
        fun reset() {
            clock.set(Instant.parse("2026-06-01T00:00:00Z"))
            jdbc.execute(
                "TRUNCATE TABLE holds, idempotency_records, postings, journal_entries, accounts RESTART IDENTITY CASCADE",
            )
        }

        @Test
        fun `capturing a swept expired hold still returns HOLD_EXPIRED`() {
            val source = createAccount("Source", 2_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("swept", source, 1_500, ttlSeconds = 60))

            clock.advance(Duration.ofSeconds(61))
            expiryJob.sweep()
            assertEquals("EXPIRED", statusOf(holdId))

            val refused = postTransfer("swept-capture", source, destination, 100, holdId)
            assertProblem(refused, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals("HOLD_EXPIRED", JsonPath.read(refused.body, "$.code"))
            assertEquals(
                "https://ledgerforge.dev/problems/hold-expired",
                JsonPath.read(refused.body, "$.type"),
            )
        }

        @Test
        fun `capturing a released or exhausted hold after its deadline returns HOLD_NOT_ACTIVE`() {
            val source = createAccount("Source", 4_000)
            val destination = createAccount("Destination", 0)
            val releasedId = holdId(postHold("released", source, 800, ttlSeconds = 60))
            val exhaustedId = holdId(postHold("exhausted", source, 1_000, ttlSeconds = 60))

            assertEquals(HttpStatus.OK, postRelease(releasedId).statusCode)
            assertEquals(HttpStatus.CREATED, postTransfer("exhaust", source, destination, 1_000, exhaustedId).statusCode)
            assertEquals("RELEASED", statusOf(releasedId))
            assertEquals("EXHAUSTED", statusOf(exhaustedId))

            clock.advance(Duration.ofSeconds(61))

            val releasedCapture = postTransfer("after-release-expiry", source, destination, 100, releasedId)
            assertProblem(releasedCapture, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals("HOLD_NOT_ACTIVE", JsonPath.read(releasedCapture.body, "$.code"))
            assertEquals(
                "https://ledgerforge.dev/problems/hold-not-active",
                JsonPath.read(releasedCapture.body, "$.type"),
            )

            val exhaustedCapture = postTransfer("after-exhaust-expiry", source, destination, 1, exhaustedId)
            assertProblem(exhaustedCapture, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals("HOLD_NOT_ACTIVE", JsonPath.read(exhaustedCapture.body, "$.code"))
            assertEquals(
                "https://ledgerforge.dev/problems/hold-not-active",
                JsonPath.read(exhaustedCapture.body, "$.type"),
            )
        }

        @Test
        fun `GET of an unswept expired hold reports EXPIRED and leaves the stored row unchanged`() {
            val wallet = createAccount("Everyday", 2_000)
            val holdId = holdId(postHold("unswept", wallet, 500, ttlSeconds = 60))

            clock.advance(Duration.ofSeconds(61))
            val response = getHold(holdId)
            assertEquals(HttpStatus.OK, response.statusCode, response.body)
            assertEquals("EXPIRED", JsonPath.read(response.body, "$.status"))
            assertEquals("ACTIVE", jdbc.queryForObject("select status from holds where id = ?", String::class.java, holdId))
            assertEquals(0L, heldOf(wallet))
            assertEquals(2_000L, availableOf(wallet))
        }

        @Test
        fun `GET after a capture or release returns the newest committed hold`() {
            val source = createAccount("Source", 3_000)
            val destination = createAccount("Destination", 0)
            val capturedId = holdId(postHold("captured", source, 1_000))
            val releasedId = holdId(postHold("released", source, 400))

            assertEquals(HttpStatus.CREATED, postTransfer("partial", source, destination, 250, capturedId).statusCode)
            val captured = getHold(capturedId)
            assertEquals(HttpStatus.OK, captured.statusCode, captured.body)
            assertEquals("ACTIVE", JsonPath.read(captured.body, "$.status"))
            assertEquals(250, JsonPath.read<Int>(captured.body, "$.capturedMinor"))
            assertEquals(750, JsonPath.read<Int>(captured.body, "$.remainingMinor"))

            assertEquals(HttpStatus.OK, postRelease(releasedId).statusCode)
            val released = getHold(releasedId)
            assertEquals(HttpStatus.OK, released.statusCode, released.body)
            assertEquals("RELEASED", JsonPath.read(released.body, "$.status"))
            assertEquals(400, JsonPath.read<Int>(released.body, "$.remainingMinor"))
        }

        @Test
        fun `listing active holds keeps newest unexpired rows even when newer holds expired unswept`() {
            val wallet = createAccount("Everyday", 5_000)
            val older = holdId(postHold("older", wallet, 100, ttlSeconds = 3_600))
            clock.advance(Duration.ofSeconds(1))
            holdId(postHold("newer-a", wallet, 100, ttlSeconds = 30))
            clock.advance(Duration.ofSeconds(1))
            holdId(postHold("newer-b", wallet, 100, ttlSeconds = 30))

            clock.advance(Duration.ofSeconds(31))
            val listed = listHolds(wallet)
            assertEquals(HttpStatus.OK, listed.statusCode, listed.body)
            val ids = JsonPath.read<List<String>>(listed.body, "$[*].id")
            assertEquals(listOf(older.toString()), ids)
            assertEquals(listOf("ACTIVE"), JsonPath.read<List<String>>(listed.body, "$[*].status"))
        }

        @Test
        fun `listing active holds returns newest first up to the list limit`() {
            val wallet = createAccount("Everyday", 5_000)
            val first = holdId(postHold("first", wallet, 100, ttlSeconds = 3_600))
            clock.advance(Duration.ofSeconds(1))
            val second = holdId(postHold("second", wallet, 100, ttlSeconds = 3_600))
            clock.advance(Duration.ofSeconds(1))
            val third = holdId(postHold("third", wallet, 100, ttlSeconds = 3_600))

            val listed = listHolds(wallet)
            assertEquals(HttpStatus.OK, listed.statusCode, listed.body)
            assertEquals(
                listOf(third.toString(), second.toString()),
                JsonPath.read<List<String>>(listed.body, "$[*].id"),
            )
            assertTrue(first.toString() !in JsonPath.read<List<String>>(listed.body, "$[*].id"))
        }

        @Test
        fun `listing holds rejects unknown status and unknown accounts`() {
            val wallet = createAccount("Everyday", 1_000)
            val badStatusResponse = mvc.perform(get("/api/v1/accounts/$wallet/holds").param("status", "EXPIRED")).andReturn().response
            val badStatus =
                ResponseEntity
                    .status(badStatusResponse.status)
                    .headers(
                        HttpHeaders().apply {
                            badStatusResponse.contentType?.let { contentType = MediaType.parseMediaType(it) }
                        },
                    ).body(badStatusResponse.contentAsString)
            assertProblem(badStatus, HttpStatus.BAD_REQUEST)

            val missing = UUID.randomUUID()
            val unknownResponse = mvc.perform(get("/api/v1/accounts/$missing/holds")).andReturn().response
            val unknown =
                ResponseEntity
                    .status(unknownResponse.status)
                    .headers(
                        HttpHeaders().apply {
                            unknownResponse.contentType?.let { contentType = MediaType.parseMediaType(it) }
                        },
                    ).body(unknownResponse.contentAsString)
            assertProblem(unknown, HttpStatus.NOT_FOUND)
        }

        @Test
        fun `a hold that overflows the active sum is refused as insufficient funds`() {
            val wallet = createAccount("Everyday", 100)
            assertEquals(HttpStatus.CREATED, postHold("held-one", wallet, 1).statusCode)

            val rejected = postHold("overflow-max", wallet, Long.MAX_VALUE)
            assertProblem(rejected, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals(1L, countHolds())
            assertEquals(1L, heldOf(wallet))

            val reused = postHold("overflow-max", wallet, 10)
            assertEquals(HttpStatus.CREATED, reused.statusCode, reused.body)
            assertEquals(2L, countHolds())
        }

        @Test
        fun `postgres rejects overflowing active holds with the balance invariant`() {
            val wallet = createAccount("Everyday", Long.MAX_VALUE)
            insertActiveHold(wallet, Long.MAX_VALUE, "raw-max")

            val failure =
                assertThrows(DataAccessException::class.java) {
                    insertActiveHold(wallet, 1, "raw-overflow")
                }
            val sql = sqlException(failure)
            assertEquals("P0001", sql.sqlState, sql.message)
            assertTrue("exceed posted balance" in sql.message.orEmpty(), sql.message)
            assertEquals(1L, countHolds())
        }

        @Test
        fun `concurrent retries of one hold idempotency key create only one hold`() {
            val wallet = createAccount("Everyday", 1_000)
            val responses =
                parallel(16) {
                    postLive("/api/v1/holds", holdJson(wallet, 600), "same-hold-key")
                }
            assertTrue(responses.all { it.statusCode.value() == 201 }, responses.joinToString { describe(it) })
            val holdIds = responses.map { JsonPath.read<String>(it.body, "$.id") }.toSet()
            assertEquals(1, holdIds.size, responses.joinToString { describe(it) })
            assertEquals(1L, countHolds())
            assertEquals(600L, heldOf(wallet))
            assertEquals(
                1L,
                jdbc.queryForObject("select count(*) from holds where idempotency_key = ?", Long::class.java, "same-hold-key"),
            )

            val replay = postHold("same-hold-key", wallet, 600)
            assertEquals(HttpStatus.CREATED, replay.statusCode, replay.body)
            assertEquals(holdIds.first(), JsonPath.read<String>(replay.body, "$.id"))
        }

        private fun createAccount(
            name: String,
            opening: Long,
        ): UUID {
            val response =
                postJson(
                    "/api/v1/accounts",
                    """{"name":"$name","currencyCode":"SEK","openingBalanceMinor":$opening}""",
                )
            assertEquals(HttpStatus.CREATED, response.statusCode, response.body)
            return UUID.fromString(JsonPath.read(response.body, "$.id"))
        }

        private fun postHold(
            key: String,
            accountId: UUID,
            amount: Long,
            ttlSeconds: Long? = null,
        ): ResponseEntity<String> = postJson("/api/v1/holds", holdJson(accountId, amount, ttlSeconds), key)

        private fun holdJson(
            accountId: UUID,
            amount: Long,
            ttlSeconds: Long? = null,
        ): String {
            val ttl = if (ttlSeconds == null) "" else ""","ttlSeconds":$ttlSeconds"""
            return """{"accountId":"$accountId","amountMinor":$amount,"currencyCode":"SEK"$ttl}"""
        }

        private fun postTransfer(
            key: String,
            sourceId: UUID,
            destinationId: UUID,
            amount: Long,
            holdId: UUID?,
        ): ResponseEntity<String> = postJson("/api/v1/transfers", transferJson(sourceId, destinationId, amount, holdId), key)

        private fun transferJson(
            sourceId: UUID,
            destinationId: UUID,
            amount: Long,
            holdId: UUID?,
        ): String {
            val hold = if (holdId == null) "" else ""","holdId":"$holdId""""
            return """
                {
                  "sourceAccountId":"$sourceId",
                  "destinationAccountId":"$destinationId",
                  "amountMinor":$amount,
                  "currencyCode":"SEK"$hold
                }
                """.trimIndent()
        }

        private fun postRelease(holdId: UUID): ResponseEntity<String> = postJson("/api/v1/holds/$holdId/release", "{}")

        private fun getHold(holdId: UUID): ResponseEntity<String> {
            val response = mvc.perform(get("/api/v1/holds/$holdId")).andReturn().response
            return ResponseEntity.status(response.status).body(response.contentAsString)
        }

        private fun listHolds(accountId: UUID): ResponseEntity<String> {
            val response = mvc.perform(get("/api/v1/accounts/$accountId/holds")).andReturn().response
            return ResponseEntity.status(response.status).body(response.contentAsString)
        }

        private fun holdId(response: ResponseEntity<String>): UUID {
            assertEquals(HttpStatus.CREATED, response.statusCode, response.body)
            return UUID.fromString(JsonPath.read(response.body, "$.id"))
        }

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
            if (idempotencyKey != null) builder.header("Idempotency-Key", idempotencyKey)
            val response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            val headers = HttpHeaders()
            response.headers().firstValue("content-type").ifPresent { headers.contentType = MediaType.parseMediaType(it) }
            return ResponseEntity.status(response.statusCode()).headers(headers).body(response.body())
        }

        private fun postJson(
            path: String,
            json: String,
            idempotencyKey: String? = null,
        ): ResponseEntity<String> {
            val request = post(path).contentType(MediaType.APPLICATION_JSON).content(json)
            if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey)
            val response = mvc.perform(request).andReturn().response
            val headers = HttpHeaders()
            response.contentType?.let { headers.contentType = MediaType.parseMediaType(it) }
            return ResponseEntity.status(response.status).headers(headers).body(response.contentAsString)
        }

        private fun heldOf(accountId: UUID): Long = accountField(accountId, "heldMinor")

        private fun availableOf(accountId: UUID): Long = accountField(accountId, "availableMinor")

        private fun accountField(
            accountId: UUID,
            field: String,
        ): Long {
            val response = mvc.perform(get("/api/v1/accounts/$accountId/balance")).andReturn().response
            assertEquals(200, response.status, response.contentAsString)
            return JsonPath.read<Number>(response.contentAsString, "$.$field").toLong()
        }

        private fun statusOf(holdId: UUID): String = JsonPath.read(getHold(holdId).body, "$.status")

        private fun insertActiveHold(
            accountId: UUID,
            amount: Long,
            key: String,
        ) {
            jdbc.execute(
                ConnectionCallback<Unit> { connection: Connection ->
                    val previous = connection.autoCommit
                    connection.autoCommit = false
                    try {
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
                        connection.commit()
                    } catch (exception: Exception) {
                        connection.rollback()
                        throw exception
                    } finally {
                        connection.autoCommit = previous
                    }
                },
            )
        }

        private fun sqlException(error: Throwable): java.sql.SQLException {
            var current: Throwable? = error
            while (current != null) {
                if (current is java.sql.SQLException) return current
                current = current.cause
            }
            throw AssertionError("expected a SQLException in $error")
        }

        private fun countHolds(): Long = jdbc.queryForObject("select count(*) from holds", Long::class.java)!!

        private fun assertProblem(
            response: ResponseEntity<String>,
            status: HttpStatus,
        ) {
            assertEquals(status.value(), response.statusCode.value(), response.body)
            val contentType = response.headers.contentType
            assertTrue(
                contentType != null && contentType.isCompatibleWith(MediaType.parseMediaType("application/problem+json")),
                "expected problem+json but was $contentType body=${response.body}",
            )
        }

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
