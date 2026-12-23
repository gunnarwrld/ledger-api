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
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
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
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Races in the hold flow that need a transaction held open at a chosen point:
 * a capture waiting on the wallet lock, overlapping raw hold inserts or a hold and a
 * balance decrease under each isolation level, a capture or an incoming transfer
 * committed while an account balance is being read, and holds that keep expiring during it.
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
// A separate thread lets a test that is stuck in a JDBC call fail on time instead of hanging the build.
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
open class HoldRaceIntegrationTest
    @Autowired
    constructor(
        protected val jdbc: JdbcTemplate,
        private val mvc: MockMvc,
        private val clock: MutableClock,
        private val dataSource: DataSource,
        private val holdTransaction: HoldTransaction,
    ) {
        @BeforeEach
        fun reset() {
            HeldSumStatementInspector.beforeHeldSum.set(null)
            clock.beforeNextInstant.set(null)
            clock.set(Instant.parse("2026-06-01T00:00:00Z"))
            // The class timeout does not cover setup: a transaction left open elsewhere fails it here.
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.execute("set local lock_timeout = '10s'")
                    statement.execute(
                        "TRUNCATE TABLE holds, idempotency_records, postings, journal_entries, accounts RESTART IDENTITY CASCADE",
                    )
                }
                connection.commit()
            }
        }

        @AfterEach
        fun clearHook() {
            HeldSumStatementInspector.beforeHeldSum.set(null)
            clock.beforeNextInstant.set(null)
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

                // Before the capture: 100 posted, 100 held. The capture committed before the statement,
                // so the statement must report 0 and 0, never 100 posted with 0 held.
                assertAmounts(response.contentAsString, posted = 0, held = 0)
            } finally {
                executor.shutdownNow()
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["/balance", ""])
        fun `posted and held amounts stay consistent when a capture lands and the hold expires before the clock is read`(suffix: String) {
            val wallet = createAccount("Wallet", 100)
            val destination = createAccount("Destination", 0)
            val holdId = createHold(wallet, 100, ttlSeconds = 60)
            val executor = Executors.newSingleThreadExecutor()
            try {
                // Pause the balance read where it samples the expiry cutoff: a full capture commits
                // before expiry, then time moves past the hold's expiry.
                clock.beforeNextInstant.set {
                    val status =
                        executor
                            .submit<Int> {
                                postCapture("capture-before-clock", wallet, destination, 100, holdId).status
                            }.get(30, TimeUnit.SECONDS)
                    check(status == 201) { "capture before the clock read failed with $status" }
                    clock.advance(Duration.ofSeconds(61))
                }

                val response = mvc.perform(get("/api/v1/accounts/$wallet$suffix")).andReturn().response
                assertEquals(200, response.status, response.contentAsString)
                assertNull(clock.beforeNextInstant.get(), "the read did not sample the clock")

                // 100 posted and 100 held before the capture, 0 and 0 after it, which committed
                // before the clock read: never 100 available.
                assertAmounts(response.contentAsString, posted = 0, held = 0)
            } finally {
                executor.shutdownNow()
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["/balance", ""])
        fun `an incoming transfer after the cutoff and the hold's expiry is not read against the old cutoff`(suffix: String) {
            val wallet = createAccount("Wallet", 100)
            val payer = createAccount("Payer", 50)
            createHold(wallet, 100, ttlSeconds = 60)
            val executor = Executors.newSingleThreadExecutor()
            try {
                // The read has sampled its cutoff before expiry. Before its statement runs, the hold
                // expires without a sweep and 50 arrives from a wallet that only expires its own holds.
                HeldSumStatementInspector.beforeHeldSum.set {
                    clock.advance(Duration.ofSeconds(61))
                    val status =
                        executor
                            .submit<Int> { postTransfer("incoming-after-cutoff", payer, wallet, 50).status }
                            .get(30, TimeUnit.SECONDS)
                    check(status == 201) { "incoming transfer failed with $status" }
                }

                val response = mvc.perform(get("/api/v1/accounts/$wallet$suffix")).andReturn().response
                assertEquals(200, response.status, response.contentAsString)
                assertNull(HeldSumStatementInspector.beforeHeldSum.get(), "the transfer did not run before the statement")

                // Available went 0 (100 posted, 100 held), 100 (expired), 150 (transfer in); never 50.
                // Both happened before the statement, so it must report the last.
                assertAmounts(response.contentAsString, posted = 150, held = 0)
            } finally {
                executor.shutdownNow()
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["/balance", ""])
        fun `a read whose holds keep expiring ends with one that keeps wallet writers out`(suffix: String) {
            val wallet = createAccount("Wallet", 1_000)
            val payer = createAccount("Payer", 50)
            val start = clock.instant()
            // Five holds, of 10 to 50, that expire 5, 15, 25, 35 and 45 ms after start.
            for (i in 0 until 5) {
                clock.set(start.minusSeconds(60).plusMillis(5L + 10 * i))
                createHold(wallet, 10L * (i + 1), ttlSeconds = 60, key = "expiring-$i")
            }
            clock.set(start)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val statements = AtomicInteger()
                var incoming: Future<Int>? = null
                lateinit var eachStatement: () -> Unit
                eachStatement = {
                    if (statements.incrementAndGet() < 5) {
                        // Each read takes 10 ms, so the earliest hold it counted has expired when it ends.
                        clock.advance(Duration.ofMillis(10))
                        HeldSumStatementInspector.beforeHeldSum.set(eachStatement)
                    } else {
                        // The last read, inside its transaction. A sweep after its cutoff expires every hold
                        // without the wallet lock; the read must still report its cutoff.
                        clock.advance(Duration.ofMillis(10))
                        check(executor.submit<Int> { holdTransaction.expireDueBatch() }.get(30, TimeUnit.SECONDS) == 5)
                        // An incoming transfer must wait for it.
                        val readerPid = jdbc.queryForObject("select pg_backend_pid()", Int::class.java)!!
                        val submitted = databaseNow()
                        val transfer = executor.submit<Int> { postTransfer("incoming-during-last-read", payer, wallet, 50).status }
                        incoming = transfer
                        // Polled from another thread: this one's connection belongs to the read.
                        executor.submit { awaitBlockedBy(readerPid, transfer, submittedAfter = submitted) }.get(30, TimeUnit.SECONDS)
                    }
                }
                HeldSumStatementInspector.beforeHeldSum.set(eachStatement)

                val response = mvc.perform(get("/api/v1/accounts/$wallet$suffix")).andReturn().response
                assertEquals(200, response.status, response.contentAsString)
                assertEquals(5, statements.get(), "four reads that each saw a hold expire, then the last one")
                // The last read's cutoff is start + 40 ms: only the 50 hold counts there, and the transfer waited.
                assertAmounts(response.contentAsString, posted = 1_000, held = 50)
                assertEquals(201, incoming!!.get(30, TimeUnit.SECONDS))
                assertEquals(1_050L, postedBalance(wallet))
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
                    val blockerPid = backendPid(blocker)
                    blocker.autoCommit = false
                    blocker.prepareStatement("select id from accounts where id = ? for update").use { statement ->
                        statement.setObject(1, source)
                        statement.executeQuery().close()
                    }
                    val submitted = databaseNow()
                    val capture =
                        executor.submit<Pair<Int, String>> {
                            val response = postCapture("blocked-capture", source, destination, 400, holdId)
                            response.status to response.contentAsString
                        }
                    awaitBlockedBy(blockerPid, capture, submittedAfter = submitted)
                    clock.advance(Duration.ofSeconds(61))
                    blocker.commit()

                    val (status, body) = capture.get(30, TimeUnit.SECONDS)
                    assertEquals(422, status, body)
                    assertEquals("HOLD_EXPIRED", JsonPath.read(body, "$.code"))
                }
            } finally {
                executor.shutdownNow()
            }
            // The refusal rolls back the whole transfer, including its own expiry of the hold.
            assertEquals(1_000L, postedBalance(source))
            assertEquals(0L, jdbc.queryForObject("select captured_minor from holds where id = ?", Long::class.java, holdId))
            assertEquals(
                0L,
                jdbc.queryForObject("select count(*) from journal_entries where entry_type = 'TRANSFER'", Long::class.java),
            )
            assertEquals(0L, jdbc.queryForObject("select count(*) from postings where account_id = ?", Long::class.java, destination))
            assertEquals(
                0L,
                jdbc.queryForObject(
                    "select count(*) from idempotency_records where idempotency_key = 'blocked-capture'",
                    Long::class.java,
                ),
            )
            val balance =
                mvc
                    .perform(get("/api/v1/accounts/$source/balance"))
                    .andReturn()
                    .response.contentAsString
            assertEquals(0L, JsonPath.read<Number>(balance, "$.heldMinor").toLong(), balance)
            assertEquals(1_000L, JsonPath.read<Number>(balance, "$.availableMinor").toLong(), balance)

            holdTransaction.expireDueBatch()
            assertEquals("EXPIRED", jdbc.queryForObject("select status from holds where id = ?", String::class.java, holdId))
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(
            "READ_COMMITTED, P0001",
            "REPEATABLE_READ, 40001",
            "SERIALIZABLE, 40001",
        )
        fun `overlapping raw hold inserts cannot both pass the deferred balance check`(
            isolation: String,
            expectedSqlState: String,
        ) {
            val wallet = createAccount("Everyday", 100)
            val executor = Executors.newSingleThreadExecutor()
            try {
                onTwoConnections { first, second, settleBeforeClose ->
                    // Before any work starts: a worker connection is not touched again until its work settles.
                    val firstPid = backendPid(first)
                    val secondPid = backendPid(second)
                    begin(first, isolation)
                    begin(second, isolation)
                    // Both snapshots are taken here, before either transaction commits.
                    insertRawHold(first, wallet, 60, "raw-overlap-1")
                    insertRawHold(second, wallet, 60, "raw-overlap-2")
                    // Run the deferred check now, inside the still-open first transaction.
                    first.createStatement().use { it.execute(CHECK_HOLDS_NOW) }

                    val secondCheck =
                        executor.submit<Unit> {
                            second.createStatement().use { it.execute(CHECK_HOLDS_NOW) }
                            second.commit()
                        }
                    settleBeforeClose(secondCheck)
                    awaitBlockedBy(firstPid, secondCheck, target = secondPid)
                    first.commit()

                    assertInvariantFailure(secondCheck, expectedSqlState)
                    second.rollback()
                }
            } finally {
                executor.shutdownNow()
            }
            assertEquals(60L, activeHeld(wallet))
            assertTrue(activeHeld(wallet) <= postedBalance(wallet))
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(
            "READ_COMMITTED, P0001",
            "REPEATABLE_READ, 40001",
            "SERIALIZABLE, 40001",
        )
        fun `a raw hold and an overlapping balance decrease cannot both commit`(
            isolation: String,
            expectedSqlState: String,
        ) {
            val wallet = createAccount("Everyday", 100)
            val destination = createAccount("Destination", 0)
            val executor = Executors.newSingleThreadExecutor()
            try {
                onTwoConnections { holder, spender, settleBeforeClose ->
                    val holderPid = backendPid(holder)
                    val spenderPid = backendPid(spender)
                    begin(holder, isolation)
                    begin(spender, isolation)
                    insertRawHold(holder, wallet, 60, "raw-hold-vs-spend")
                    // Take the spender's snapshot before the hold commits.
                    spender.createStatement().use { it.executeQuery("select count(*) from holds").close() }
                    holder.createStatement().use { it.execute(CHECK_HOLDS_NOW) }

                    val spend =
                        executor.submit<Unit> {
                            rawTransfer(spender, wallet, destination, 60)
                            spender.commit()
                        }
                    settleBeforeClose(spend)
                    awaitBlockedBy(holderPid, spend, target = spenderPid)
                    holder.commit()

                    assertInvariantFailure(spend, expectedSqlState)
                    spender.rollback()
                }
            } finally {
                executor.shutdownNow()
            }
            assertEquals(100L, postedBalance(wallet))
            assertEquals(60L, activeHeld(wallet))
        }

        private fun postCapture(
            key: String,
            source: UUID,
            destination: UUID,
            amount: Long,
            holdId: UUID,
        ) = postTransfer(key, source, destination, amount, holdId)

        private fun postTransfer(
            key: String,
            source: UUID,
            destination: UUID,
            amount: Long,
            holdId: UUID? = null,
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
                          "holdId":${holdId?.let { "\"$it\"" } ?: "null"}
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

        private fun begin(
            connection: Connection,
            isolation: String,
        ) {
            connection.autoCommit = false
            connection.transactionIsolation =
                when (isolation) {
                    "READ_COMMITTED" -> Connection.TRANSACTION_READ_COMMITTED
                    "REPEATABLE_READ" -> Connection.TRANSACTION_REPEATABLE_READ
                    "SERIALIZABLE" -> Connection.TRANSACTION_SERIALIZABLE
                    else -> error("unknown isolation $isolation")
                }
            // A lock wait that outlives the test's own waits fails (55P03) instead of hanging the run.
            // SET LOCAL takes no snapshot and ends with the transaction, so the pooled session is unchanged.
            connection.createStatement().use { it.execute("set local lock_timeout = '20s'") }
        }

        /** Moves [amount] from [source] to [destination] with balanced postings, as a transfer does. */
        private fun rawTransfer(
            connection: Connection,
            source: UUID,
            destination: UUID,
            amount: Long,
        ) {
            val entryId = UUID.randomUUID()
            connection.prepareStatement("insert into journal_entries values (?, 'TRANSFER', null, now())").use { statement ->
                statement.setObject(1, entryId)
                statement.executeUpdate()
            }
            for ((account, side) in listOf(source to "DEBIT", destination to "CREDIT")) {
                connection.prepareStatement("insert into postings values (?, ?, ?, ?, ?, 'SEK', now())").use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, entryId)
                    statement.setObject(3, account)
                    statement.setString(4, side)
                    statement.setLong(5, amount)
                    statement.executeUpdate()
                }
            }
            for ((account, delta) in listOf(source to -amount, destination to amount)) {
                connection.prepareStatement("update accounts set balance_minor = balance_minor + ? where id = ?").use { statement ->
                    statement.setLong(1, delta)
                    statement.setObject(2, account)
                    statement.executeUpdate()
                }
            }
        }

        /**
         * The losing transaction fails with the holds invariant (P0001, raised by the trigger) or a
         * serialization failure (40001), never with an unrelated database error.
         */
        private fun assertInvariantFailure(
            work: Future<*>,
            expectedSqlState: String,
        ) {
            val failure = assertThrows(ExecutionException::class.java) { work.get(30, TimeUnit.SECONDS) }
            val cause = failure.cause
            assertTrue(cause is SQLException, "expected a database error but got $cause")
            val sqlException = cause as SQLException
            assertEquals(expectedSqlState, sqlException.sqlState, sqlException.message)
            if (expectedSqlState == "P0001") {
                assertTrue("exceed posted balance" in sqlException.message.orEmpty(), sqlException.message)
            }
        }

        /**
         * Runs [race] on a blocker and a worker connection. On every path, including a failed wait,
         * it ends the blocker's transaction first and then lets the work given to `settleBeforeClose`
         * finish, so the worker connection is never closed while its work still waits on the blocker.
         */
        private fun onTwoConnections(race: (Connection, Connection, (Future<*>) -> Unit) -> Unit) {
            dataSource.connection.use { blocker ->
                dataSource.connection.use { worker ->
                    var work: Future<*>? = null
                    try {
                        race(blocker, worker) { work = it }
                    } finally {
                        runCatching { blocker.rollback() }
                        runCatching { work?.get(30, TimeUnit.SECONDS) }
                    }
                }
            }
        }

        private fun assertAmounts(
            body: String,
            posted: Long,
            held: Long,
        ) {
            assertEquals(posted, JsonPath.read<Number>(body, "$.balanceMinor").toLong(), body)
            assertEquals(held, JsonPath.read<Number>(body, "$.heldMinor").toLong(), body)
            assertEquals(posted - held, JsonPath.read<Number>(body, "$.availableMinor").toLong(), body)
        }

        private fun databaseNow(): Timestamp = jdbc.queryForObject("select clock_timestamp()", Timestamp::class.java)!!

        private fun backendPid(connection: Connection): Int =
            connection.createStatement().use { statement ->
                statement.executeQuery("select pg_backend_pid()").use { result ->
                    result.next()
                    result.getInt(1)
                }
            }

        /**
         * Waits until the [target] backend waits on a lock held by [blocker]. Without a target
         * (an HTTP request, whose pooled backend is unknown) it waits for exactly one backend
         * that started the wallet row lock after [submittedAfter], the request's submission,
         * and waits on [blocker]. Fails if [work] finishes first, since it then never waited on
         * the blocker. Runs on its own pooled connection.
         */
        private fun awaitBlockedBy(
            blocker: Int,
            work: Future<*>,
            target: Int? = null,
            submittedAfter: Timestamp? = null,
        ) {
            check((target == null) != (submittedAfter == null)) { "give a target backend or the submission time" }
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (System.nanoTime() < deadline) {
                check(!work.isDone) { "the work finished without waiting on backend $blocker: ${runCatching { work.get() }}" }
                val blocked =
                    if (target == null) {
                        val waiting =
                            jdbc.queryForObject(
                                """
                                select count(*) from pg_stat_activity
                                 where datname = current_database() and pid <> ? and ? = any(pg_blocking_pids(pid))
                                   and query ~* '\mfrom accounts\M.*\mfor (no key )?update\M' and query_start >= ?
                                """.trimIndent(),
                                Long::class.java,
                                blocker,
                                blocker,
                                submittedAfter,
                            )!!
                        check(waiting <= 1) { "$waiting wallet lock statements wait on backend $blocker" }
                        waiting
                    } else {
                        jdbc.queryForObject(
                            "select count(*) from pg_stat_activity where pid = ? and ? = any(pg_blocking_pids(pid))",
                            Long::class.java,
                            target,
                            blocker,
                        )!!
                    }
                if (blocked > 0) return
                Thread.sleep(20)
            }
            error("no backend started waiting on backend $blocker")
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
            key: String = "snapshot-hold-$accountId",
        ): UUID {
            val response =
                mvc
                    .perform(
                        post("/api/v1/holds")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Idempotency-Key", key)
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

/**
 * The same races with REPEATABLE READ as the datasource default. The balance reads pin READ
 * COMMITTED; inheriting this default would let the account lookup fix the snapshot before the
 * expiry cutoff is sampled.
 */
@TestPropertySource(properties = ["spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"])
class HoldRaceRepeatableReadDefaultIntegrationTest
    @Autowired
    constructor(
        jdbc: JdbcTemplate,
        mvc: MockMvc,
        clock: MutableClock,
        dataSource: DataSource,
        holdTransaction: HoldTransaction,
    ) : HoldRaceIntegrationTest(jdbc, mvc, clock, dataSource, holdTransaction) {
        @Test
        fun `the datasource default really is repeatable read`() {
            assertEquals("repeatable read", jdbc.queryForObject("show transaction_isolation", String::class.java))
        }
    }
