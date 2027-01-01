package dev.ledgerforge.ledger.service

import dev.ledgerforge.ledger.api.AccountResponse
import dev.ledgerforge.ledger.api.BalanceResponse
import dev.ledgerforge.ledger.api.CreateAccountRequest
import dev.ledgerforge.ledger.api.StatementLineResponse
import dev.ledgerforge.ledger.domain.Account
import dev.ledgerforge.ledger.domain.AccountCreationKey
import dev.ledgerforge.ledger.domain.AccountKind
import dev.ledgerforge.ledger.domain.AccountNotFoundException
import dev.ledgerforge.ledger.domain.BalanceLimitExceededException
import dev.ledgerforge.ledger.domain.EntryType
import dev.ledgerforge.ledger.domain.IdempotencyConflictException
import dev.ledgerforge.ledger.domain.JournalEntry
import dev.ledgerforge.ledger.domain.JournalEntryRules
import dev.ledgerforge.ledger.domain.Posting
import dev.ledgerforge.ledger.domain.PostingDraft
import dev.ledgerforge.ledger.domain.PostingSide
import dev.ledgerforge.ledger.domain.SystemCashAccountCreationRaceException
import dev.ledgerforge.ledger.persistence.AccountCreationKeyRepository
import dev.ledgerforge.ledger.persistence.AccountRepository
import dev.ledgerforge.ledger.persistence.JournalEntryRepository
import dev.ledgerforge.ledger.persistence.PostedAndHeld
import dev.ledgerforge.ledger.persistence.PostingRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.TransientDataAccessException
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@Service
class AccountService(
    private val creation: AccountCreationTransaction,
    private val accounts: AccountRepository,
    private val creationKeys: AccountCreationKeyRepository,
    private val postings: PostingRepository,
    private val locks: AccountLocks,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val readCommitted =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
        }

    fun create(
        request: CreateAccountRequest,
        idempotencyKey: String? = null,
    ): AccountResponse {
        if (idempotencyKey != null) {
            require(idempotencyKey.isNotBlank() && idempotencyKey.length <= 128) {
                "Idempotency-Key must contain 1 to 128 characters"
            }
        }
        val currency = requireIsoCurrency(request.currencyCode)
        // The name comes with its length, so a name cannot imitate another field.
        val name = request.name.trim()
        val receipt =
            idempotencyKey?.let { CreationReceipt(it, sha256("${name.length}:$name:$currency:${request.openingBalanceMinor}")) }
        receipt?.let { replay(it) }?.let { return it }
        var last: RuntimeException? = null
        repeat(TRANSIENT_ATTEMPTS) { attempt ->
            try {
                return creation.create(request, receipt)
            } catch (exception: SystemCashAccountCreationRaceException) {
                last = exception
                val cashKey = "CASH:$currency"
                val winnerVisible = accounts.findBySystemKey(cashKey) != null
                if (!winnerVisible && attempt == TRANSIENT_ATTEMPTS - 1) {
                    throw exception.cause as? DataIntegrityViolationException ?: exception
                }
            } catch (exception: DataIntegrityViolationException) {
                // Another request with this key committed first: answer with its account.
                if (receipt == null || !isCreationKeyConflict(exception)) throw exception
                return replay(receipt) ?: throw exception
            } catch (exception: TransientDataAccessException) {
                last = exception
                if (attempt == TRANSIENT_ATTEMPTS - 1) throw exception
            }
        }
        throw last ?: IllegalStateException("account creation failed")
    }

    private fun replay(receipt: CreationReceipt): AccountResponse? {
        val existing = creationKeys.findById(receipt.key).orElse(null) ?: return null
        if (existing.requestHash != receipt.hash) throw IdempotencyConflictException()
        // get() needs its transaction, and a call inside this class does not pass the proxy.
        return readCommitted.execute { get(existing.accountId) }
    }

    private fun isCreationKeyConflict(exception: DataIntegrityViolationException): Boolean =
        generateSequence<Throwable>(exception) { it.cause }
            .any { it.message.orEmpty().contains("account_creation_keys_pkey") }

    // READ COMMITTED: every statement must see the commits made before it (see postedAndHeld).
    // Not read-only, because its last attempt takes a share lock that PostgreSQL refuses there.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun get(id: UUID): AccountResponse {
        val account = requireAccount(id)
        val amounts = postedAndHeld(account.id)
        return AccountResponse.from(account, amounts.heldMinor, amounts.balanceMinor)
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun balance(id: UUID): BalanceResponse {
        val account = requireAccount(id)
        val amounts = postedAndHeld(account.id)
        return BalanceResponse(
            account.id,
            account.currencyCode,
            amounts.balanceMinor,
            amounts.heldMinor,
            amounts.balanceMinor - amounts.heldMinor,
        )
    }

    @Transactional(readOnly = true)
    fun statement(id: UUID): List<StatementLineResponse> {
        requireAccount(id)
        val page = PageRequest.of(0, 500)
        return postings
            .findRecentForAccount(id, page)
            .asReversed()
            .map(StatementLineResponse::from)
    }

    private fun requireAccount(id: UUID): Account = accounts.findById(id).orElseThrow { AccountNotFoundException(id) }

    // Both amounts come from one statement, so one snapshot, taken between the cutoff sample
    // and a second clock read after the statement. If no counted hold expires between the
    // two reads, the cutoff gives the same amounts as the snapshot's own time would; if one
    // does, money may have moved after the cutoff (an incoming transfer does not expire the
    // wallet's holds), so read again. If holds keep expiring, the last read first waits for the
    // wallet's writers and keeps them out: then no money moves between its cutoff and its
    // snapshot, and the result is the one at its cutoff. Only that read counts holds a sweep
    // expired after the cutoff (see findPostedAndHeldLocked).
    private fun postedAndHeld(accountId: UUID): PostedAndHeld {
        repeat(TRANSIENT_ATTEMPTS - 1) {
            val amounts = read(accountId, accounts::findPostedAndHeld)
            val nextExpiry = amounts.nextExpiry
            if (nextExpiry == null || nextExpiry.isAfter(clock.instant())) return amounts
        }
        locks.lockShared(accountId)
        return read(accountId, accounts::findPostedAndHeldLocked)
    }

    private fun read(
        accountId: UUID,
        query: (UUID, Instant) -> PostedAndHeld?,
    ): PostedAndHeld {
        val asOf = clock.instant().truncatedTo(ChronoUnit.MICROS)
        return query(accountId, asOf) ?: throw AccountNotFoundException(accountId)
    }
}

/** An idempotency key and the hash of the request it was sent with. */
data class CreationReceipt(
    val key: String,
    val hash: String,
)

@Service
class AccountCreationTransaction(
    private val accounts: AccountRepository,
    private val creationKeys: AccountCreationKeyRepository,
    private val locks: AccountLocks,
    private val journalEntries: JournalEntryRepository,
    private val postings: PostingRepository,
    private val clock: Clock,
) {
    @Transactional
    fun create(
        request: CreateAccountRequest,
        receipt: CreationReceipt? = null,
    ): AccountResponse {
        val currency = requireIsoCurrency(request.currencyCode)
        require(request.openingBalanceMinor >= 0) { "Opening balance cannot be negative" }
        val accountId = UUID.randomUUID()
        if (receipt != null) {
            // First, so that a second request with this key waits here for the outcome of this one.
            creationKeys.saveAndFlush(
                AccountCreationKey(
                    idempotencyKey = receipt.key,
                    requestHash = receipt.hash,
                    accountId = accountId,
                    createdAt = clock.instant().truncatedTo(ChronoUnit.MICROS),
                ),
            )
        }
        val customer =
            accounts.saveAndFlush(
                Account(
                    id = accountId,
                    name = request.name.trim(),
                    currencyCode = currency,
                    kind = AccountKind.CUSTOMER_WALLET,
                ),
            )
        if (request.openingBalanceMinor > 0) {
            val cash = getOrCreateCashAccount(currency)
            val locked = locks.lockInOrder(listOf(customer.id, cash.id))
            val customerAccount = locked.getValue(customer.id)
            val cashAccount = locked.getValue(cash.id)
            cashAccount.balanceMinor = addExact(cashAccount.balanceMinor, request.openingBalanceMinor)
            customerAccount.balanceMinor = addExact(customerAccount.balanceMinor, request.openingBalanceMinor)
            accounts.saveAll(listOf(cashAccount, customerAccount))

            val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
            val entry =
                journalEntries.save(
                    JournalEntry(entryType = EntryType.OPENING_BALANCE, createdAt = now),
                )
            val draft =
                listOf(
                    PostingDraft(cashAccount.id, PostingSide.DEBIT, request.openingBalanceMinor, currency),
                    PostingDraft(customerAccount.id, PostingSide.CREDIT, request.openingBalanceMinor, currency),
                )
            JournalEntryRules.validate(draft)
            postings.saveAll(
                draft.map { posting ->
                    Posting(
                        journalEntry = entry,
                        account = locked.getValue(posting.accountId),
                        side = posting.side,
                        amountMinor = posting.amountMinor,
                        currencyCode = posting.currencyCode,
                        createdAt = now,
                    )
                },
            )
        }
        return AccountResponse.from(customer)
    }

    private fun getOrCreateCashAccount(currency: String): Account {
        val key = "CASH:$currency"
        accounts.findBySystemKey(key)?.let { return it }
        return try {
            accounts.saveAndFlush(
                Account(
                    name = "Cash control $currency",
                    currencyCode = currency,
                    kind = AccountKind.CASH_ASSET,
                    systemKey = key,
                ),
            )
        } catch (exception: DataIntegrityViolationException) {
            // Let the transaction roll back before the facade checks the winning row and retries.
            throw SystemCashAccountCreationRaceException(exception)
        }
    }

    private fun addExact(
        balance: Long,
        amount: Long,
    ): Long =
        try {
            Math.addExact(balance, amount)
        } catch (_: ArithmeticException) {
            throw BalanceLimitExceededException()
        }
}
