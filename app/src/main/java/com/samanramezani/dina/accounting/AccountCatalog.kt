package com.samanramezani.dina.accounting

/** Persistence contract for the configurable chart of accounts. */
interface AccountCatalogStore {
    fun findAccount(id: String): Account?
    fun findAccountByCode(code: String): Account?
    fun accounts(): List<Account>
    fun saveAccount(account: Account)
}

/**
 * Validates account hierarchy and codes before persisting. The chart is configurable:
 * no country-specific account numbering or mandatory account names are imposed here.
 */
class AccountCatalog(private val store: AccountCatalogStore) {
    fun list(): List<Account> = store.accounts().sortedBy { it.code }

    fun create(account: Account): LedgerResult<Account> {
        val normalized = account.copy(code = account.code.trim(), name = account.name.trim())
        if (normalized.id.isBlank() || normalized.code.isBlank() || normalized.name.isBlank()) {
            return failure("MISSING_ACCOUNT_FIELD", "Account ID, code and name are required.")
        }
        if (store.findAccount(normalized.id) != null || store.findAccountByCode(normalized.code) != null) {
            return failure("DUPLICATE_ACCOUNT", "Account ID or code already exists.")
        }
        if (normalized.parentId == normalized.id) {
            return failure("INVALID_ACCOUNT_PARENT", "An account cannot be its own parent.")
        }
        if (normalized.parentId != null) {
            val parent = store.findAccount(normalized.parentId)
                ?: return failure("PARENT_ACCOUNT_NOT_FOUND", "Parent account does not exist.")
            if (!parent.isActive) {
                return failure("PARENT_ACCOUNT_INACTIVE", "An inactive account cannot be used as a parent.")
            }
            if (parent.type != normalized.type) {
                return failure("ACCOUNT_TYPE_MISMATCH", "Parent and child accounts must have the same account type.")
            }
        }
        return try {
            store.saveAccount(normalized)
            LedgerResult.Success(normalized)
        } catch (t: Throwable) {
            failure("ACCOUNT_SAVE_FAILED", t.message ?: "Could not save account.")
        }
    }

    fun setActive(accountId: String, active: Boolean): LedgerResult<Account> {
        val account = store.findAccount(accountId)
            ?: return failure("ACCOUNT_NOT_FOUND", "Account was not found.")
        if (active && account.parentId != null) {
            val parent = store.findAccount(account.parentId)
                ?: return failure("PARENT_ACCOUNT_NOT_FOUND", "Parent account does not exist.")
            if (!parent.isActive) {
                return failure("PARENT_ACCOUNT_INACTIVE", "Activate the parent account first.")
            }
        }
        if (!active && store.accounts().any { it.parentId == accountId && it.isActive }) {
            return failure("ACTIVE_CHILD_ACCOUNTS", "Deactivate child accounts before deactivating this account.")
        }
        val updated = account.copy(isActive = active)
        return try {
            store.saveAccount(updated)
            LedgerResult.Success(updated)
        } catch (t: Throwable) {
            failure("ACCOUNT_UPDATE_FAILED", t.message ?: "Could not update account.")
        }
    }

    private fun <T> failure(code: String, message: String): LedgerResult<T> =
        LedgerResult.Failure(code, message)
}
