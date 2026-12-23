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
     * same snapshot. Holds count as held while they expire after [asOf]; the earliest of
     * those expiries is returned too.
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
}

data class PostedAndHeld(
    val balanceMinor: Long,
    val heldMinor: Long,
    val nextExpiry: Instant?,
)
