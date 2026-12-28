package dev.ledgerforge.ledger.service

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties(prefix = "ledger.holds")
data class HoldProperties(
    val defaultTtl: Duration = Duration.ofMinutes(15),
    val maxTtl: Duration = Duration.ofDays(7),
    val maxActivePerAccount: Int = 20,
    val sweepInterval: Duration = Duration.ofSeconds(30),
    val sweepBatchSize: Int = 200,
    val listLimit: Int = 100,
)
