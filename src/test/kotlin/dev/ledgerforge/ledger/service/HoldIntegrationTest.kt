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
import kotlin.random.Random

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(HoldTestClockConfiguration::class)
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
class HoldIntegrationTest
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
        fun `creating a hold reduces available funds without posting a journal entry`() {
            val wallet = createAccount("Everyday", 10_000)
            val created = postHold("hold-1", wallet, 2_500, ttlSeconds = 900)

            assertEquals(HttpStatus.CREATED, created.statusCode, created.body)
            assertEquals("ACTIVE", JsonPath.read(created.body, "$.status"))
            assertEquals(2_500, JsonPath.read<Int>(created.body, "$.remainingMinor"))
            assertEquals(10_000L, balanceOf(wallet))
            assertEquals(2_500L, heldOf(wallet))
            assertEquals(7_500L, availableOf(wallet))
            assertEquals(0L, countTransferEntries())
            assertEquals(0L, countPostingsAfterOpening(wallet))
            assertHoldInvariants()
        }

        @Test
        fun `insufficient available funds reject the hold and do not consume the key`() {
            val wallet = createAccount("Everyday", 1_000)
            val rejected = postHold("hold-short", wallet, 1_001)
            assertProblem(rejected, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals(0L, countHolds())

            val created = postHold("hold-short", wallet, 400)
            assertEquals(HttpStatus.CREATED, created.statusCode, created.body)
            assertEquals(1L, countHolds())
            assertHoldInvariants()
        }

        @Test
        fun `replaying a hold returns the original reservation and a different body conflicts`() {
            val wallet = createAccount("Everyday", 5_000)
            val first = postHold("same-hold", wallet, 700)
            val replay = postHold("same-hold", wallet, 700)
            val conflict = postHold("same-hold", wallet, 800)

            assertEquals(HttpStatus.CREATED, first.statusCode)
            assertEquals(HttpStatus.CREATED, replay.statusCode)
            assertEquals(JsonPath.read<String>(first.body, "$.id"), JsonPath.read<String>(replay.body, "$.id"))
            assertProblem(conflict, HttpStatus.CONFLICT)
            assertEquals(1L, countHolds())
            assertEquals(700L, heldOf(wallet))
            assertHoldInvariants()
        }

        @Test
        fun `a plain transfer cannot spend held money but a matching capture can`() {
            val source = createAccount("Source", 5_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("reserve", source, 3_000))

            val blocked = postTransfer("plain", source, destination, 2_500, null)
            assertProblem(blocked, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals(5_000L, balanceOf(source))

            val captured = postTransfer("capture", source, destination, 1_250, holdId)
            assertEquals(HttpStatus.CREATED, captured.statusCode, captured.body)
            assertEquals(3_750L, balanceOf(source))
            assertEquals(1_250L, balanceOf(destination))
            assertEquals(1_750, remainingOf(holdId))
            assertEquals("ACTIVE", statusOf(holdId))
            assertHoldInvariants()
        }

        @Test
        fun `two partial captures exhaust the hold and over-capture is refused`() {
            val source = createAccount("Source", 4_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("allowance", source, 1_000))

            assertEquals(HttpStatus.CREATED, postTransfer("cap-1", source, destination, 400, holdId).statusCode)
            assertEquals(HttpStatus.CREATED, postTransfer("cap-2", source, destination, 600, holdId).statusCode)
            assertEquals("EXHAUSTED", statusOf(holdId))
            assertEquals(0, remainingOf(holdId))

            val extra = postTransfer("cap-3", source, destination, 1, holdId)
            assertProblem(extra, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals("HOLD_NOT_ACTIVE", JsonPath.read(extra.body, "$.code"))
            assertHoldInvariants()
        }

        @Test
        fun `capturing more than remaining or another wallet hold is refused`() {
            val source = createAccount("Source", 4_000)
            val other = createAccount("Other", 4_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("source-hold", source, 500))
            val otherHold = holdId(postHold("other-hold", other, 500))

            val over = postTransfer("over", source, destination, 501, holdId)
            assertProblem(over, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals("HOLD_INSUFFICIENT", JsonPath.read(over.body, "$.code"))

            val wrong = postTransfer("wrong", source, destination, 100, otherHold)
            assertProblem(wrong, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals("HOLD_NOT_ACTIVE", JsonPath.read(wrong.body, "$.code"))
            assertEquals(4_000L, balanceOf(source))
            assertHoldInvariants()
        }

        @Test
        fun `replaying a capturing transfer does not capture twice`() {
            val source = createAccount("Source", 3_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("reserve", source, 1_000))

            val first = postTransfer("capture-once", source, destination, 400, holdId)
            val replay = postTransfer("capture-once", source, destination, 400, holdId)

            assertEquals(HttpStatus.CREATED, first.statusCode)
            assertEquals(HttpStatus.CREATED, replay.statusCode)
            assertEquals(JsonPath.read<String>(first.body, "$.transferId"), JsonPath.read<String>(replay.body, "$.transferId"))
            assertEquals(2_600L, balanceOf(source))
            assertEquals(600, remainingOf(holdId))
            assertEquals(1L, countTransferEntries())
            assertHoldInvariants()
        }

        @Test
        fun `an expired hold stops counting immediately and capture is refused`() {
            val source = createAccount("Source", 2_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("short", source, 1_500, ttlSeconds = 60))

            clock.advance(Duration.ofSeconds(61))
            assertEquals(0L, heldOf(source))
            assertEquals(2_000L, availableOf(source))
            assertEquals("EXPIRED", JsonPath.read(getHold(holdId).body, "$.status"))

            val refused = postTransfer("late-capture", source, destination, 100, holdId)
            assertProblem(refused, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals("HOLD_EXPIRED", JsonPath.read(refused.body, "$.code"))
            assertEquals(
                "https://ledgerforge.dev/problems/hold-expired",
                JsonPath.read(refused.body, "$.type"),
            )

            val plain = postTransfer("after-expiry", source, destination, 1_500, null)
            assertEquals(HttpStatus.CREATED, plain.statusCode, plain.body)
            assertHoldInvariants()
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
            assertHoldInvariants()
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
            assertHoldInvariants()
        }

        @Test
        fun `release restores available funds and is idempotent`() {
            val source = createAccount("Source", 2_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("reserve", source, 800))

            val released = postRelease(holdId)
            val replay = postRelease(holdId)
            assertEquals(HttpStatus.OK, released.statusCode)
            assertEquals("RELEASED", JsonPath.read(released.body, "$.status"))
            assertEquals("RELEASED", JsonPath.read(replay.body, "$.status"))
            assertEquals(2_000L, availableOf(source))

            val capture = postTransfer("after-release", source, destination, 100, holdId)
            assertProblem(capture, HttpStatus.UNPROCESSABLE_ENTITY)
            assertEquals("HOLD_NOT_ACTIVE", JsonPath.read(capture.body, "$.code"))
            assertHoldInvariants()
        }

        @Test
        fun `the sweeper expires only due holds`() {
            val wallet = createAccount("Everyday", 5_000)
            val due = holdId(postHold("due", wallet, 100, ttlSeconds = 30))
            val later = holdId(postHold("later", wallet, 100, ttlSeconds = 3_600))

            clock.advance(Duration.ofSeconds(31))
            expiryJob.sweep()

            assertEquals("EXPIRED", jdbc.queryForObject("select status from holds where id = ?", String::class.java, due))
            assertEquals("ACTIVE", jdbc.queryForObject("select status from holds where id = ?", String::class.java, later))
            assertEquals("EXPIRED", statusOf(due))
            assertEquals("ACTIVE", statusOf(later))
            assertEquals(100L, heldOf(wallet))
            assertHoldInvariants()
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
            assertHoldInvariants()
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
            assertHoldInvariants()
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
            assertHoldInvariants()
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
                ResponseEntity.status(badStatusResponse.status).headers(
                    HttpHeaders().apply {
                        badStatusResponse.contentType?.let { contentType = MediaType.parseMediaType(it) }
                    },
                ).body(badStatusResponse.contentAsString)
            assertProblem(badStatus, HttpStatus.BAD_REQUEST)

            val missing = UUID.randomUUID()
            val unknownResponse = mvc.perform(get("/api/v1/accounts/$missing/holds")).andReturn().response
            val unknown =
                ResponseEntity.status(unknownResponse.status).headers(
                    HttpHeaders().apply {
                        unknownResponse.contentType?.let { contentType = MediaType.parseMediaType(it) }
                    },
                ).body(unknownResponse.contentAsString)
            assertProblem(unknown, HttpStatus.NOT_FOUND)
        }

        @Test
        fun `ttl and active-hold caps are refused`() {
            val wallet = createAccount("Everyday", 50_000)
            val tooLong = postHold("too-long", wallet, 10, ttlSeconds = Duration.ofDays(8).seconds)
            assertProblem(tooLong, HttpStatus.BAD_REQUEST)

            repeat(20) { index ->
                assertEquals(HttpStatus.CREATED, postHold("cap-$index", wallet, 10).statusCode)
            }
            val overflow = postHold("cap-20", wallet, 10)
            assertProblem(overflow, HttpStatus.UNPROCESSABLE_ENTITY)
            assertHoldInvariants()
        }

        @Test
        fun `postgres rejects a hold larger than the posted balance`() {
            val wallet = createAccount("Everyday", 100)
            assertThrows(DataAccessException::class.java) {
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
                                    ) values (?, ?, 250, 0, 'SEK', 'ACTIVE', now() + interval '1 hour', now(), ?, ?, 0)
                                    """.trimIndent(),
                                ).use { statement ->
                                    statement.setObject(1, UUID.randomUUID())
                                    statement.setObject(2, wallet)
                                    statement.setString(3, "raw-hold")
                                    statement.setString(4, "a".repeat(64))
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
            assertEquals(0L, countHolds())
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
            assertHoldInvariants()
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
            assertHoldInvariants()
        }

        @Test
        fun `concurrent hold creations cannot reserve more than the posted balance`() {
            val wallet = createAccount("Everyday", 1_000)
            val responses =
                parallel(20) { index ->
                    postLive("/api/v1/holds", holdJson(wallet, 600), "parallel-hold-$index")
                }
            val succeeded = responses.count { it.statusCode.value() == 201 }
            val rejected = responses.count { it.statusCode.value() == 422 }
            val unexpected = responses.filter { it.statusCode.value() !in setOf(201, 422) }
            assertEquals(emptyList<String>(), unexpected.map { describe(it) })
            assertEquals(1, succeeded)
            assertEquals(19, rejected)
            assertEquals(600L, heldOf(wallet))
            assertHoldInvariants()
        }

        @Test
        fun `hold creation racing a plain transfer never spends reserved money`() {
            val source = createAccount("Source", 1_000)
            val destination = createAccount("Destination", 0)
            val responses =
                parallel(2) { index ->
                    if (index == 0) {
                        postLive("/api/v1/holds", holdJson(source, 600), "race-hold")
                    } else {
                        postLive("/api/v1/transfers", transferJson(source, destination, 600, null), "race-transfer")
                    }
                }
            val unexpected = responses.filter { it.statusCode.value() !in setOf(201, 422) }
            assertEquals(emptyList<String>(), unexpected.map { describe(it) })
            assertTrue(responses.any { it.statusCode.value() == 201 })
            assertTrue(availableOf(source) >= 0)
            assertHoldInvariants()
        }

        @Test
        fun `two captures racing for the last of a hold post at most once`() {
            val source = createAccount("Source", 1_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("shared", source, 300))
            val responses =
                parallel(2) { index ->
                    postLive(
                        "/api/v1/transfers",
                        transferJson(source, destination, 300, holdId),
                        "race-capture-$index",
                    )
                }
            val succeeded = responses.count { it.statusCode.value() == 201 }
            val rejected = responses.count { it.statusCode.value() == 422 }
            assertEquals(1, succeeded)
            assertEquals(1, rejected)
            assertEquals(700L, balanceOf(source))
            assertEquals("EXHAUSTED", statusOf(holdId))
            assertHoldInvariants()
        }

        @Test
        fun `capture racing the sweeper at expiry never double-spends`() {
            val source = createAccount("Source", 1_000)
            val destination = createAccount("Destination", 0)
            val holdId = holdId(postHold("expiring", source, 400, ttlSeconds = 30))
            clock.advance(Duration.ofSeconds(30))

            val responses =
                parallel(2) { index ->
                    if (index == 0) {
                        postLive(
                            "/api/v1/transfers",
                            transferJson(source, destination, 400, holdId),
                            "expiry-capture",
                        )
                    } else {
                        expiryJob.sweep()
                        ResponseEntity.ok("swept")
                    }
                }
            val capture = responses.first { it.body != "swept" }
            assertTrue(capture.statusCode.value() in setOf(201, 422), describe(capture))
            if (capture.statusCode.value() == 201) {
                assertEquals(600L, balanceOf(source))
            } else {
                assertEquals(1_000L, balanceOf(source))
            }
            assertHoldInvariants()
        }

        @Test
        fun `opposite transfers with holds do not deadlock`() {
            val left = createAccount("Left", 10_000)
            val right = createAccount("Right", 10_000)
            val leftHold = holdId(postHold("left-hold", left, 2_000))
            val rightHold = holdId(postHold("right-hold", right, 2_000))

            val responses =
                parallel(20) { index ->
                    if (index % 2 == 0) {
                        postLive(
                            "/api/v1/transfers",
                            transferJson(left, right, 100, leftHold),
                            "left-hold-$index",
                        )
                    } else {
                        postLive(
                            "/api/v1/transfers",
                            transferJson(right, left, 100, rightHold),
                            "right-hold-$index",
                        )
                    }
                }
            val unexpected = responses.filter { it.statusCode.value() != 201 }
            assertEquals(emptyList<String>(), unexpected.map { describe(it) })
            assertEquals(10_000L, balanceOf(left))
            assertEquals(10_000L, balanceOf(right))
            assertHoldInvariants()
        }

        @Test
        fun `a random mix of hold operations keeps available funds non-negative`() {
            val left = createAccount("Left", 20_000)
            val right = createAccount("Right", 20_000)
            val random = Random(3)
            val holds = mutableListOf<UUID>()

            repeat(1_000) { step ->
                when (random.nextInt(5)) {
                    0 -> {
                        val created = postHold("mix-hold-$step", left, 50 + random.nextLong(200), ttlSeconds = 120)
                        if (created.statusCode == HttpStatus.CREATED) holds += holdId(created)
                    }
                    1 -> {
                        val holdId = holds.randomOrNull(random)
                        postTransfer("mix-cap-$step", left, right, 25, holdId)
                    }
                    2 -> holds.randomOrNull(random)?.let { postRelease(it) }
                    3 -> {
                        clock.advance(Duration.ofSeconds(15))
                        expiryJob.sweep()
                    }
                    else -> postTransfer("mix-plain-$step", left, right, 40, null)
                }
                assertTrue(availableOf(left) >= 0)
                assertTrue(availableOf(right) >= 0)
                assertHoldInvariants()
            }
        }

        @Test
        fun `lost responses can be retried on every hold endpoint`() {
            val wallet = createAccount("Everyday", 3_000)
            val first = postHold("retry-hold", wallet, 500)
            val replay = postHold("retry-hold", wallet, 500)
            assertEquals(JsonPath.read<String>(first.body, "$.id"), JsonPath.read<String>(replay.body, "$.id"))

            val holdId = holdId(first)
            val getFirst = getHold(holdId)
            val getReplay = getHold(holdId)
            assertEquals(getFirst.body, getReplay.body)

            val releaseFirst = postRelease(holdId)
            val releaseReplay = postRelease(holdId)
            assertEquals("RELEASED", JsonPath.read(releaseFirst.body, "$.status"))
            assertEquals("RELEASED", JsonPath.read(releaseReplay.body, "$.status"))
            assertHoldInvariants()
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

        private fun balanceOf(accountId: UUID): Long = accountField(accountId, "balanceMinor")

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

        private fun remainingOf(holdId: UUID): Int = JsonPath.read(getHold(holdId).body, "$.remainingMinor")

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

        private fun countTransferEntries(): Long =
            jdbc.queryForObject("select count(*) from journal_entries where entry_type = 'TRANSFER'", Long::class.java)!!

        private fun countPostingsAfterOpening(accountId: UUID): Long =
            jdbc.queryForObject(
                """
                select count(*) from postings p
                join journal_entries e on e.id = p.entry_id
                where p.account_id = ? and e.entry_type <> 'OPENING_BALANCE'
                """.trimIndent(),
                Long::class.java,
                accountId,
            )!!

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

        private fun assertHoldInvariants() {
            val overHeld =
                jdbc.queryForObject(
                    """
                    select count(*) from accounts a
                    where a.balance_minor < coalesce((
                        select sum(h.amount_minor - h.captured_minor)
                        from holds h
                        where h.account_id = a.id and h.status = 'ACTIVE'
                    ), 0)
                    """.trimIndent(),
                    Long::class.java,
                )
            assertEquals(0L, overHeld, "active holds exceeded posted balance")

            val drifted =
                jdbc.queryForObject(
                    """
                    select count(*) from (
                        select a.id
                        from accounts a
                        left join postings p on p.account_id = a.id
                        group by a.id, a.kind, a.balance_minor
                        having a.balance_minor <> coalesce(sum(
                            case
                                when a.kind = 'CUSTOMER_WALLET' and p.side = 'CREDIT' then p.amount_minor
                                when a.kind = 'CUSTOMER_WALLET' and p.side = 'DEBIT' then -p.amount_minor
                                when a.kind = 'CASH_ASSET' and p.side = 'DEBIT' then p.amount_minor
                                when a.kind = 'CASH_ASSET' and p.side = 'CREDIT' then -p.amount_minor
                                else 0
                            end
                        ), 0)
                    ) drifted
                    """.trimIndent(),
                    Long::class.java,
                )
            assertEquals(0L, drifted, "account balance projection drifted from postings")

            val totals =
                jdbc.queryForMap(
                    """
                    select
                        coalesce(sum(balance_minor) filter (where kind = 'CUSTOMER_WALLET'), 0) as customer,
                        coalesce(sum(balance_minor) filter (where kind = 'CASH_ASSET'), 0) as cash
                    from accounts
                    """.trimIndent(),
                )
            assertEquals((totals["customer"] as Number).toLong(), (totals["cash"] as Number).toLong())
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

private fun <T> List<T>.randomOrNull(random: Random): T? = if (isEmpty()) null else this[random.nextInt(size)]
