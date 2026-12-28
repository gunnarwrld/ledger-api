package dev.ledgerforge.ledger.service

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

@Configuration
class LedgerClock {
    @Bean
    fun clock(): Clock = Clock.systemUTC()
}
