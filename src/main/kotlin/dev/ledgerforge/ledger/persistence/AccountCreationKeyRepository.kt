package dev.ledgerforge.ledger.persistence

import dev.ledgerforge.ledger.domain.AccountCreationKey
import org.springframework.data.jpa.repository.JpaRepository

interface AccountCreationKeyRepository : JpaRepository<AccountCreationKey, String>
