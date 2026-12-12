package com.samanramezani.dina.accounting

/**
 * Amounts are stored as integer minor units. Never use Float or Double for money.
 * Currency and unit are explicit so Rial and Toman values cannot be mixed silently.
 */
data class Money(
    val amount: Long,
    val currency: String = "IRR",
    val unit: MoneyUnit = MoneyUnit.RIAL
) {
    init {
        require(amount >= 0L) { "Money amount cannot be negative." }
        require(currency.matches(Regex("[A-Z]{3}"))) { "Currency must be an ISO-style three-letter code." }
    }
}

enum class MoneyUnit { RIAL, TOMAN }
enum class AccountType { ASSET, LIABILITY, EQUITY, REVENUE, EXPENSE }
enum class AccountSide { DEBIT, CREDIT }
enum class JournalStatus { DRAFT, POSTED, REVERSED }

/** A failure carries no value; Success carries the value produced by the operation. */
sealed class LedgerResult<out T> {
    data class Success<T>(val value: T) : LedgerResult<T>()
    data class Failure(val code: String, val message: String) : LedgerResult<Nothing>()
}

data class Account(
    val id: String,
    val code: String,
    val name: String,
    val type: AccountType,
    val parentId: String? = null,
    val isActive: Boolean = true,
    val isControlAccount: Boolean = false
) {
    init {
        require(id.isNotBlank())
        require(code.isNotBlank())
        require(name.isNotBlank())
    }

    val normalSide: AccountSide
        get() = when (type) {
            AccountType.ASSET, AccountType.EXPENSE -> AccountSide.DEBIT
            AccountType.LIABILITY, AccountType.EQUITY, AccountType.REVENUE -> AccountSide.CREDIT
        }
}

data class JournalLine(
    val accountId: String,
    val debit: Money,
    val credit: Money,
    val description: String = ""
)

data class JournalEntry(
    val id: String,
    val number: String,
    val effectiveDateEpochDay: Long,
    val description: String,
    val status: JournalStatus,
    val lines: List<JournalLine>,
    val createdAtEpochMillis: Long,
    val postedAtEpochMillis: Long? = null,
    val createdBy: String,
    val postedBy: String? = null,
    val reversesEntryId: String? = null
)

data class LedgerTotals(
    val debit: Money,
    val credit: Money
) {
    val isBalanced: Boolean
        get() = debit.amount == credit.amount &&
            debit.currency == credit.currency &&
            debit.unit == credit.unit
}
