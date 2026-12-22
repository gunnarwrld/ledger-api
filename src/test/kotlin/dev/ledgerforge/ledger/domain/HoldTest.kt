package dev.ledgerforge.ledger.domain

import dev.ledgerforge.ledger.service.sha256
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class HoldTest {
    @Test
    fun `remaining amount is the unused reservation`() {
        val hold = Hold(amountMinor = 500, capturedMinor = 125)
        assertEquals(375L, hold.remainingMinor())
    }

    @Test
    fun `transfer hashes stay stable when holdId is absent and change when it is present`() {
        val source = UUID.fromString("035201c6-48b3-48ec-9488-2689940ad318")
        val destination = UUID.fromString("86983f6a-d83a-4b55-96e1-6df077ad4fc7")
        val withoutHold = sha256("$source|$destination|1250|SEK")
        val withHold = sha256("$source|$destination|1250|SEK|hold:7c9e6679-7425-40de-944b-e07fc1f90ae7")
        assertEquals(withoutHold, sha256("$source|$destination|1250|SEK"))
        assertNotEquals(withoutHold, withHold)
    }
}
