package dev.ledgerforge.ledger.support

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

@TestConfiguration
class HoldTestClockConfiguration {
    @Bean
    @Primary
    fun mutableClock(): MutableClock = MutableClock()
}
