package dev.ledgerforge.ledger.support

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

class MutableClock(
    @Volatile private var current: Instant = Instant.parse("2026-06-01T00:00:00Z"),
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    /** One-shot action run inside the next [instant] call, before it reads the time. */
    val beforeNextInstant = AtomicReference<(() -> Unit)?>(null)

    override fun instant(): Instant {
        beforeNextInstant.getAndSet(null)?.invoke()
        return current
    }

    fun set(instant: Instant) {
        current = instant
    }

    fun advance(duration: Duration) {
        current = current.plus(duration)
    }
}
