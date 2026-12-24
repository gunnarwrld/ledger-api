package dev.ledgerforge.ledger.service

import dev.ledgerforge.ledger.api.AccountResponse
import dev.ledgerforge.ledger.api.BalanceResponse
import dev.ledgerforge.ledger.api.CreateAccountRequest
import dev.ledgerforge.ledger.api.StatementLineResponse
import dev.ledgerforge.ledger.domain.Account
import dev.ledgerforge.ledger.domain.AccountKind
import dev.ledgerforge.ledger.domain.AccountNotFoundException
import dev.ledgerforge.ledger.domain.BalanceLimitExceededException
import dev.ledgerforge.ledger.domain.EntryType
import dev.ledgerforge.ledger.domain.JournalEntry
import dev.ledgerforge.ledger.domain.JournalEntryRules
import dev.ledgerforge.ledger.domain.Posting
import dev.ledgerforge.ledger.domain.PostingDraft
import dev.ledgerforge.ledger.domain.PostingSide
import dev.ledgerforge.ledger.domain.SystemCashAccountCreationRaceException
import dev.ledgerforge.ledger.persistence.AccountRepository
import dev.ledgerforge.ledger.persistence.JournalEntryRepository
import dev.ledgerforge.ledger.persistence.PostedAndHeld
import dev.ledgerforge.ledger.persistence.PostingRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.TransientDataAccessException
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@Service
class AccountService(
    private val creation: AccountCreationTransaction,
    private val accounts: AccountRepository,
    private val postings: PostingRepository,
    private val locks: AccountLocks,
    private val clock: Clock,
) {
    fun create(request: CreateAccountRequest): AccountResponse {
        var last: RuntimeException? = null
        repeat(TRANSIENT_ATTEMPTS) { attempt ->
            try {
                return creation.create(request)
            } catch (exception: SystemCashAccountCreationRaceException) {
                last = exception
                val key = "CASH:${requireIsoCurrency(request.currencyCode)}"
                val winnerVisible = accounts.findBySystemKey(key) != null
                if (!winnerVisible && attempt == TRANSIENT_ATTEMPTS - 1) {
                    throw exception.cause as? DataIntegrityViolationException ?: exception
                }
            } catch (exception: TransientDataAccessException) {
                last = exception
                if (attempt == TRANSIENT_ATTEMPTS - 1) throw exception
            }
        }
        throw last ?: IllegalStateException("account creation failed")
    }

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

@Service
class AccountCreationTransaction(
    private val accounts: AccountRepository,
    private val locks: AccountLocks,
    private val journalEntries: JournalEntryRepository,
    private val postings: PostingRepository,
) {
    @Transactional
    fun create(request: CreateAccountRequest): AccountResponse {
        val currency = requireIsoCurrency(request.currencyCode)
        require(request.openingBalanceMinor >= 0) { "Opening balance cannot be negative" }
        val customer =
            accounts.saveAndFlush(
                Account(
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
