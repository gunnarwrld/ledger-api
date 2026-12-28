package dev.ledgerforge.ledger.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@Entity
@Table(name = "holds")
class Hold(
    @Id
    @Column(nullable = false, updatable = false)
    var id: UUID = UUID.randomUUID(),
    @Column(name = "account_id", nullable = false, updatable = false)
    var accountId: UUID = UUID.randomUUID(),
    @Column(name = "amount_minor", nullable = false, updatable = false)
    var amountMinor: Long = 0,
    @Column(name = "captured_minor", nullable = false)
    var capturedMinor: Long = 0,
    @Column(name = "currency_code", nullable = false, length = 3, updatable = false)
    var currencyCode: String = "USD",
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 12)
    var status: HoldStatus = HoldStatus.ACTIVE,
    @Column(name = "expires_at", nullable = false, updatable = false)
    var expiresAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS),
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS),
    @Column(name = "resolved_at")
    var resolvedAt: Instant? = null,
    @Column(name = "idempotency_key", nullable = false, unique = true, length = 128, updatable = false)
    var idempotencyKey: String = "",
    @Column(name = "request_hash", nullable = false, length = 64, updatable = false)
    var requestHash: String = "",
    @Version
    @Column(nullable = false)
    var version: Long = 0,
) {
    fun remainingMinor(): Long = amountMinor - capturedMinor
}

enum class HoldStatus {
    ACTIVE,
    EXHAUSTED,
    RELEASED,
    EXPIRED,
}
