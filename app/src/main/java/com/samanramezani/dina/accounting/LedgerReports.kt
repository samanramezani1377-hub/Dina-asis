package com.samanramezani.dina.accounting

/**
 * Read-only accounting reports. Draft journals are excluded. A reversed original
 * remains part of the ledger together with its posted reversal, so both are included.
 */
data class TrialBalanceRow(
    val account: Account,
    val currency: String,
    val unit: MoneyUnit,
    val debitBalance: Money,
    val creditBalance: Money
)

data class TrialBalanceReport(
    val rows: List<TrialBalanceRow>,
    val totalDebits: Money,
    val totalCredits: Money
) {
    val isBalanced: Boolean
        get() = totalDebits.amount == totalCredits.amount &&
            totalDebits.currency == totalCredits.currency &&
            totalDebits.unit == totalCredits.unit
}

object LedgerReports {
    private data class AccountCurrencyKey(
        val accountId: String,
        val currency: String,
        val unit: MoneyUnit
    )

    private data class Movement(var debit: Long = 0L, var credit: Long = 0L)

    fun trialBalance(
        accounts: List<Account>,
        entries: List<JournalEntry>
    ): LedgerResult<TrialBalanceReport> {
        val accountById = accounts.associateBy { it.id }
        if (accountById.size != accounts.size) {
            return LedgerResult.Failure("DUPLICATE_ACCOUNT_ID", "Account IDs must be unique.")
        }

        val postedEntries = entries.filter {
            it.status == JournalStatus.POSTED || it.status == JournalStatus.REVERSED
        }
        val reportCurrencies = postedEntries.flatMap { entry ->
            entry.lines.map { it.debit.currency to it.debit.unit }
        }.distinct()
        if (reportCurrencies.size > 1) {
            return LedgerResult.Failure(
                "MULTIPLE_REPORT_CURRENCIES",
                "A trial balance must be requested separately for each currency and unit."
            )
        }

        val movements = linkedMapOf<AccountCurrencyKey, Movement>()
        try {
            postedEntries.forEach { entry ->
                    entry.lines.forEach { line ->
                        if (line.debit.currency != line.credit.currency || line.debit.unit != line.credit.unit) {
                            return LedgerResult.Failure(
                                "INVALID_JOURNAL_CURRENCY",
                                "Journal ${entry.number} contains a line with mismatched currency or unit."
                            )
                        }
                        val account = accountById[line.accountId]
                            ?: return LedgerResult.Failure(
                                "ACCOUNT_NOT_FOUND",
                                "Journal ${entry.number} references missing account ${line.accountId}."
                            )
                        val key = AccountCurrencyKey(account.id, line.debit.currency, line.debit.unit)
                        val movement = movements.getOrPut(key) { Movement() }
                        movement.debit = Math.addExact(movement.debit, line.debit.amount)
                        movement.credit = Math.addExact(movement.credit, line.credit.amount)
                    }
                }

            val rows = movements.mapNotNull { (key, movement) ->
                val net = Math.subtractExact(movement.debit, movement.credit)
                if (net == 0L) return@mapNotNull null
                val account = accountById.getValue(key.accountId)
                TrialBalanceRow(
                    account = account,
                    currency = key.currency,
                    unit = key.unit,
                    debitBalance = Money(if (net > 0L) net else 0L, key.currency, key.unit),
                    creditBalance = Money(if (net < 0L) Math.negateExact(net) else 0L, key.currency, key.unit)
                )
            }.sortedWith(compareBy<TrialBalanceRow> { it.account.code }.thenBy { it.currency }.thenBy { it.unit.name })

            val currency = reportCurrencies.firstOrNull()?.first ?: "IRR"
            val unit = reportCurrencies.firstOrNull()?.second ?: MoneyUnit.RIAL
            var totalDebits = 0L
            var totalCredits = 0L
            rows.forEach {
                totalDebits = Math.addExact(totalDebits, it.debitBalance.amount)
                totalCredits = Math.addExact(totalCredits, it.creditBalance.amount)
            }
            return LedgerResult.Success(
                TrialBalanceReport(
                    rows = rows,
                    totalDebits = Money(totalDebits, currency, unit),
                    totalCredits = Money(totalCredits, currency, unit)
                )
            )
        } catch (_: ArithmeticException) {
            return LedgerResult.Failure("REPORT_AMOUNT_OVERFLOW", "Trial balance exceeds the supported amount range.")
        }
    }
}
