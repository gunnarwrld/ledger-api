package dev.ledgerforge.ledger.domain

class AccountNotFoundException(
    id: java.util.UUID,
) : RuntimeException("Account $id was not found")

class InsufficientFundsException : RuntimeException("The source account has insufficient funds")

class IdempotencyConflictException : RuntimeException("This idempotency key was already used for a different request")

class BalanceLimitExceededException : RuntimeException("The resulting account balance exceeds the supported range")

class SystemCashAccountCreationRaceException(
    cause: Throwable,
) : RuntimeException("Cash account was created concurrently", cause)

class HoldNotFoundException(
    id: java.util.UUID,
) : RuntimeException("Hold $id was not found")

class HoldNotUsableException(
    val code: String,
    val problemType: String,
    message: String,
) : RuntimeException(message) {
    companion object {
        fun expired(): HoldNotUsableException = HoldNotUsableException("HOLD_EXPIRED", "hold-expired", "The hold has expired")

        fun insufficient(): HoldNotUsableException =
            HoldNotUsableException(
                "HOLD_INSUFFICIENT",
                "hold-insufficient",
                "The hold does not have enough remaining amount",
            )

        fun notActive(): HoldNotUsableException = HoldNotUsableException("HOLD_NOT_ACTIVE", "hold-not-active", "The hold is not active")
    }
}

class HoldLimitExceededException(
    message: String,
) : RuntimeException(message)
