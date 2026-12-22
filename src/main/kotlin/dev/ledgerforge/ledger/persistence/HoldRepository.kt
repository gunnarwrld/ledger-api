package dev.ledgerforge.ledger.persistence

import dev.ledgerforge.ledger.domain.Hold
import dev.ledgerforge.ledger.domain.HoldStatus
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

interface HoldRepository : JpaRepository<Hold, UUID> {
    fun findByIdempotencyKey(idempotencyKey: String): Hold?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select h from Hold h where h.id = :id")
    fun findByIdForUpdate(
        @Param("id") id: UUID,
    ): Hold?

    @Query(
        """
        select coalesce(sum(h.amountMinor - h.capturedMinor), 0)
          from Hold h
         where h.accountId = :accountId
           and h.status = dev.ledgerforge.ledger.domain.HoldStatus.ACTIVE
        """,
    )
    fun sumActiveRemaining(
        @Param("accountId") accountId: UUID,
    ): Long

    @Query(
        """
        select coalesce(sum(h.amountMinor - h.capturedMinor), 0)
          from Hold h
         where h.accountId = :accountId
           and h.status = dev.ledgerforge.ledger.domain.HoldStatus.ACTIVE
           and h.expiresAt > :now
        """,
    )
    fun sumUnexpiredActiveRemaining(
        @Param("accountId") accountId: UUID,
        @Param("now") now: Instant,
    ): Long

    fun countByAccountIdAndStatus(
        accountId: UUID,
        status: HoldStatus,
    ): Long

    fun findByAccountIdAndStatusOrderByCreatedAtDescIdDesc(
        accountId: UUID,
        status: HoldStatus,
        pageable: Pageable,
    ): List<Hold>

    @Transactional
    @Modifying(flushAutomatically = true)
    @Query(
        """
        update Hold h
           set h.status = dev.ledgerforge.ledger.domain.HoldStatus.EXPIRED,
               h.resolvedAt = :now
         where h.accountId = :accountId
           and h.status = dev.ledgerforge.ledger.domain.HoldStatus.ACTIVE
           and h.expiresAt <= :now
        """,
    )
    fun expireDue(
        @Param("accountId") accountId: UUID,
        @Param("now") now: Instant,
    ): Int

    @Query(
        value =
            """
            select id from holds
             where status = 'ACTIVE'
               and expires_at <= :now
             order by expires_at, id
             limit :limit
             for update skip locked
            """,
        nativeQuery = true,
    )
    fun findDueIdsForUpdate(
        @Param("now") now: Instant,
        @Param("limit") limit: Int,
    ): List<UUID>
}
