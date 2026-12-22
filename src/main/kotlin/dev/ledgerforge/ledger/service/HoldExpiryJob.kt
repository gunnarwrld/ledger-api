package dev.ledgerforge.ledger.service

import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Component
class HoldExpiryJob(
    private val transaction: HoldTransaction,
) {
    @Scheduled(fixedDelayString = "\${ledger.holds.sweep-interval:PT30S}")
    fun sweep() {
        transaction.expireDueBatch()
    }
}
