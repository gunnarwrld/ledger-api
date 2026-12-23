package dev.ledgerforge.ledger.support

import org.hibernate.resource.jdbc.spi.StatementInspector
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs a one-shot test action just before Hibernate prepares the unexpired held-sum query,
 * so a test can commit another transaction between an account read and that sum.
 */
class HeldSumStatementInspector : StatementInspector {
    override fun inspect(sql: String): String {
        val normalized = sql.lowercase()
        if ("sum(" in normalized && "from holds" in normalized && "expires_at" in normalized) {
            beforeHeldSum.getAndSet(null)?.invoke()
        }
        return sql
    }

    companion object {
        val beforeHeldSum = AtomicReference<(() -> Unit)?>(null)
    }
}
