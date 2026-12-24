package dev.ledgerforge.ledger.persistence

import dev.ledgerforge.ledger.domain.Account
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

interface AccountRepository : JpaRepository<Account, UUID> {
    fun findBySystemKey(systemKey: String): Account?

    /**
     * Posted balance and unexpired held amount from one statement, so both come from the
     * same snapshot. `ACTIVE` holds count as held while they expire after [asOf]; the earliest
     * of those expiries is returned too. Every committed state keeps the `ACTIVE` remainder
     * within the posted balance, so the sum fits in a `Long`.
     */
    @Query(
        """
        select new dev.ledgerforge.ledger.persistence.PostedAndHeld(
                   a.balanceMinor,
                   coalesce((select sum(h.amountMinor - h.capturedMinor)
                               from Hold h
                              where h.accountId = a.id
                                and h.status = dev.ledgerforge.ledger.domain.HoldStatus.ACTIVE
                                and h.expiresAt > :asOf), 0L),
                   (select min(n.expiresAt)
                      from Hold n
                     where n.accountId = a.id
                       and n.status = dev.ledgerforge.ledger.domain.HoldStatus.ACTIVE
                       and n.expiresAt > :asOf))
          from Account a
         where a.id = :accountId
        """,
    )
    fun findPostedAndHeld(
        @Param("accountId") accountId: UUID,
        @Param("asOf") asOf: Instant,
    ): PostedAndHeld?

    /**
     * [findPostedAndHeld] for a read that holds the wallet's share lock and sampled [asOf]
     * after taking it. An `EXPIRED` hold that expires after [asOf] was marked by a sweep that
     * ran after the cutoff, so it still counts at [asOf]. Only under that lock: without it, a
     * hold replaced after the cutoff counts twice (the old row `EXPIRED`, the new one
     * `ACTIVE`), and the sum can exceed a `Long`.
     */
    @Query(
        """
        select new dev.ledgerforge.ledger.persistence.PostedAndHeld(
                   a.balanceMinor,
                   coalesce((select sum(h.amountMinor - h.capturedMinor)
                               from Hold h
                              where h.accountId = a.id
                                and h.status in (dev.ledgerforge.ledger.domain.HoldStatus.ACTIVE,
                                                 dev.ledgerforge.ledger.domain.HoldStatus.EXPIRED)
                                and h.expiresAt > :asOf), 0L),
                   (select min(n.expiresAt)
                      from Hold n
                     where n.accountId = a.id
                       and n.status in (dev.ledgerforge.ledger.domain.HoldStatus.ACTIVE,
                                        dev.ledgerforge.ledger.domain.HoldStatus.EXPIRED)
                       and n.expiresAt > :asOf))
          from Account a
         where a.id = :accountId
        """,
    )
    fun findPostedAndHeldLocked(
        @Param("accountId") accountId: UUID,
        @Param("asOf") asOf: Instant,
    ): PostedAndHeld?
}

data class PostedAndHeld(
    val balanceMinor: Long,
    val heldMinor: Long,
    val nextExpiry: Instant?,
)
