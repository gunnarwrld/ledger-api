package dev.ledgerforge.ledger.support

import org.hibernate.resource.jdbc.spi.StatementInspector
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs a one-shot test action just before Hibernate prepares the unexpired held-sum query,
 * so a test can commit another transaction between an account read and that sum, or just
 * before a wallet row write lock, so a test can learn which backend runs that request.
 * Each action runs on the thread, and so in the transaction, of the statement that fired it.
 */
class HeldSumStatementInspector : StatementInspector {
    override fun inspect(sql: String): String {
        val normalized = sql.lowercase()
        if ("sum(" in normalized && "from holds" in normalized && "expires_at" in normalized) {
            beforeHeldSum.getAndSet(null)?.invoke()
        }
        if (WALLET_WRITE_LOCK.containsMatchIn(normalized)) {
            beforeWalletLock.getAndSet(null)?.invoke()
        }
        return sql
    }

    companion object {
        private val WALLET_WRITE_LOCK = Regex("""\bfrom\s+accounts\b.*\bfor\s+(no\s+key\s+)?update\b""", RegexOption.DOT_MATCHES_ALL)

        val beforeHeldSum = AtomicReference<(() -> Unit)?>(null)
        val beforeWalletLock = AtomicReference<(() -> Unit)?>(null)
    }
}
