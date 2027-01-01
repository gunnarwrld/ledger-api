package dev.ledgerforge.ledger.service

import dev.ledgerforge.ledger.api.CreateHoldRequest
import dev.ledgerforge.ledger.api.HoldResponse
import dev.ledgerforge.ledger.domain.AccountKind
import dev.ledgerforge.ledger.domain.AccountNotFoundException
import dev.ledgerforge.ledger.domain.Hold
import dev.ledgerforge.ledger.domain.HoldLimitExceededException
import dev.ledgerforge.ledger.domain.HoldNotFoundException
import dev.ledgerforge.ledger.domain.HoldStatus
import dev.ledgerforge.ledger.domain.IdempotencyConflictException
import dev.ledgerforge.ledger.domain.InsufficientFundsException
import dev.ledgerforge.ledger.persistence.AccountRepository
import dev.ledgerforge.ledger.persistence.HoldRepository
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@Service
class HoldService(
    private val transaction: HoldTransaction,
    private val holds: HoldRepository,
    private val properties: HoldProperties,
    private val clock: Clock,
) {
    fun create(
        key: String,
        request: CreateHoldRequest,
    ): HoldResponse {
        require(key.isNotBlank() && key.length <= 128) { "Idempotency-Key must contain 1 to 128 characters" }
        val currency = requireIsoCurrency(request.currencyCode)
        require(request.amountMinor > 0) { "amountMinor must be positive" }
        val ttl = resolveTtl(request.ttlSeconds)
        val canonical = "${request.accountId}|${request.amountMinor}|$currency|${ttl.seconds}"
        val hash = sha256(canonical)
        val normalized = CreateHoldRequest(request.accountId, request.amountMinor, currency, ttl.seconds)
        return retryingTransientConflicts {
            try {
                transaction.create(key, hash, normalized, ttl)
            } catch (exception: DataIntegrityViolationException) {
                replayCommitted(key, hash, exception)
            }
        }
    }

    fun get(id: UUID): HoldResponse = transaction.get(id)

    fun release(id: UUID): HoldResponse = retryingTransientConflicts { transaction.release(id) }

    @Transactional(readOnly = true)
    fun listActive(accountId: UUID): List<HoldResponse> {
        if (!transaction.accountExists(accountId)) throw AccountNotFoundException(accountId)
        val now = now()
        return holds
            .findByAccountIdAndStatusOrderByCreatedAtDescIdDesc(
                accountId,
                HoldStatus.ACTIVE,
                PageRequest.of(0, properties.listLimit),
            ).filter { it.expiresAt.isAfter(now) }
            .map { HoldResponse.from(it, now) }
    }

    private fun replayCommitted(
        key: String,
        hash: String,
        exception: DataIntegrityViolationException,
    ): HoldResponse {
        if (!isHoldIdempotencyConflict(exception)) throw exception
        val existing = holds.findByIdempotencyKey(key) ?: throw exception
        if (existing.requestHash != hash) throw IdempotencyConflictException()
        return HoldResponse.from(existing, now())
    }

    private fun resolveTtl(ttlSeconds: Long?): Duration {
        val ttl = if (ttlSeconds == null) properties.defaultTtl else Duration.ofSeconds(ttlSeconds)
        require(!ttl.isZero && !ttl.isNegative) { "ttlSeconds must be positive" }
        require(ttl <= properties.maxTtl) { "ttlSeconds exceeds the maximum hold lifetime" }
        return ttl
    }

    private fun isHoldIdempotencyConflict(exception: DataIntegrityViolationException): Boolean {
        val message =
            generateSequence<Throwable>(exception) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" ")
        return message.contains("holds_idempotency_key_key") || message.contains("idempotency_key")
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}

@Service
class HoldTransaction(
    private val accounts: AccountRepository,
    private val locks: AccountLocks,
    private val holds: HoldRepository,
    private val properties: HoldProperties,
    private val clock: Clock,
    private val entityManager: EntityManager,
) {
    @Transactional(readOnly = true)
    fun accountExists(accountId: UUID): Boolean = accounts.existsById(accountId)

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun create(
        key: String,
        requestHash: String,
        request: CreateHoldRequest,
        ttl: Duration,
    ): HoldResponse {
        holds.findByIdempotencyKey(key)?.let { existing ->
            if (existing.requestHash != requestHash) throw IdempotencyConflictException()
            return HoldResponse.from(existing, now())
        }
        if (!accounts.existsById(request.accountId)) throw AccountNotFoundException(request.accountId)

        val account = locks.lockInOrder(listOf(request.accountId)).getValue(request.accountId)
        require(account.kind == AccountKind.CUSTOMER_WALLET) { "Holds are allowed only on customer wallets" }
        require(account.currencyCode == request.currencyCode) { "Hold currency must match the account currency" }
        // Sample time only after the wallet lock: a hold can expire while this create waits.
        val now = now()
        val hold =
            Hold(
                accountId = request.accountId,
                amountMinor = request.amountMinor,
                capturedMinor = 0,
                currencyCode = request.currencyCode,
                status = HoldStatus.ACTIVE,
                expiresAt = now.plus(ttl),
                createdAt = now,
                idempotencyKey = key,
                requestHash = requestHash,
            )
        holds.saveAndFlush(hold)
        holds.expireDue(account.id, now)
        if (holds.countByAccountIdAndStatus(account.id, HoldStatus.ACTIVE) > properties.maxActivePerAccount) {
            throw HoldLimitExceededException("Account already has the maximum number of active holds")
        }
        if (holds.sumActiveRemaining(account.id) > account.balanceMinor) throw InsufficientFundsException()
        return HoldResponse.from(hold, now)
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun get(id: UUID): HoldResponse {
        val hold = holds.findById(id).orElseThrow { HoldNotFoundException(id) }
        locks.lockInOrder(listOf(hold.accountId))
        holds.expireDue(hold.accountId, now())
        val current = holds.findById(id).orElseThrow { HoldNotFoundException(id) }
        return HoldResponse.from(current, now())
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun release(id: UUID): HoldResponse {
        val existing = holds.findById(id).orElseThrow { HoldNotFoundException(id) }
        locks.lockInOrder(listOf(existing.accountId))
        val now = now()
        holds.expireDue(existing.accountId, now)
        val hold = holds.findByIdForUpdate(id) ?: throw HoldNotFoundException(id)
        entityManager.refresh(hold, LockModeType.PESSIMISTIC_WRITE)
        if (hold.status == HoldStatus.ACTIVE) {
            hold.status = HoldStatus.RELEASED
            hold.resolvedAt = now
            holds.saveAndFlush(hold)
        }
        return HoldResponse.from(hold, now)
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun expireDueBatch(): Int {
        val now = now()
        val dueIds = holds.findDueIdsForUpdate(now, properties.sweepBatchSize)
        if (dueIds.isEmpty()) return 0
        dueIds.forEach { id ->
            val hold = holds.findById(id).orElse(null) ?: return@forEach
            if (hold.status == HoldStatus.ACTIVE && !hold.expiresAt.isAfter(now)) {
                hold.status = HoldStatus.EXPIRED
                hold.resolvedAt = now
            }
        }
        holds.flush()
        return dueIds.size
    }

    fun lockHold(id: UUID): Hold {
        val hold = holds.findByIdForUpdate(id) ?: throw HoldNotFoundException(id)
        entityManager.refresh(hold, LockModeType.PESSIMISTIC_WRITE)
        return hold
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}

internal fun sha256(canonical: String): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
