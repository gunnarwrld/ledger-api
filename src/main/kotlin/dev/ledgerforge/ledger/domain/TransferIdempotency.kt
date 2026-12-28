package dev.ledgerforge.ledger.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.PostLoad
import jakarta.persistence.PostPersist
import jakarta.persistence.Table
import jakarta.persistence.Transient
import org.springframework.data.domain.Persistable
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Receipt of a posted transfer, keyed by the caller's idempotency key.
 *
 * The key is assigned, so Spring Data would treat every receipt as existing and `merge` it: a key
 * committed by another request after the first lookup would be adopted silently and the transfer
 * posted again. [Persistable] forces an insert, so the primary key rejects the duplicate.
 */
@Entity
@Table(name = "idempotency_records")
class TransferIdempotency(
    @Id
    @Column(name = "idempotency_key", nullable = false, length = 128, updatable = false)
    var idempotencyKey: String = "",
    @Column(name = "request_hash", nullable = false, length = 64, updatable = false)
    var requestHash: String = "",
    @Column(name = "transfer_id", nullable = false, unique = true, updatable = false)
    var transferId: UUID = UUID.randomUUID(),
    @Column(name = "journal_entry_id", nullable = false, updatable = false)
    var journalEntryId: UUID = UUID.randomUUID(),
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS),
) : Persistable<String> {
    @Transient
    private var stored: Boolean = false

    override fun getId(): String = idempotencyKey

    override fun isNew(): Boolean = !stored

    @PostLoad
    @PostPersist
    fun markStored() {
        stored = true
    }
}
