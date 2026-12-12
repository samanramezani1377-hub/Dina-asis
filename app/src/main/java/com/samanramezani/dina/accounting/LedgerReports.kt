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


/** A signed balance represented without negative Money values. */
data class LedgerBalance(
    val amount: Money,
    val side: AccountSide
)

data class GeneralLedgerRow(
    val journalNumber: String,
    val dateEpochDay: Long,
    val description: String,
    val debit: Money,
    val credit: Money,
    val runningBalance: LedgerBalance
)

data class GeneralLedgerReport(
    val account: Account,
    val currency: String,
    val unit: MoneyUnit,
    val openingBalance: LedgerBalance,
    val rows: List<GeneralLedgerRow>,
    val closingBalance: LedgerBalance
)


/**
 * Account ledger. Opening balance includes posted activity strictly before fromDate;
 * rows include fromDate and throughDate. Draft entries never affect the report.
 */
fun LedgerReports.generalLedger(
    accountId: String,
    accounts: List<Account>,
    entries: List<JournalEntry>,
    fromDateEpochDay: Long? = null,
    throughDateEpochDay: Long? = null
): LedgerResult<GeneralLedgerReport> {
    if (fromDateEpochDay != null && throughDateEpochDay != null &&
        fromDateEpochDay > throughDateEpochDay) {
        return LedgerResult.Failure("INVALID_DATE_RANGE", "The start date must not be after the end date.")
    }
    val accountMap = accounts.associateBy { it.id }
    if (accountMap.size != accounts.size) {
        return LedgerResult.Failure("DUPLICATE_ACCOUNT_ID", "Account IDs must be unique.")
    }
    val account = accountMap[accountId]
        ?: return LedgerResult.Failure("ACCOUNT_NOT_FOUND", "Account $accountId does not exist.")

    val eligible = entries.filter {
        (it.status == JournalStatus.POSTED || it.status == JournalStatus.REVERSED) &&
            (throughDateEpochDay == null || it.effectiveDateEpochDay <= throughDateEpochDay)
    }.sortedWith(compareBy<JournalEntry> { it.effectiveDateEpochDay }.thenBy { it.number }.thenBy { it.id })

    val accountLines = eligible.mapNotNull { entry ->
        val lines = entry.lines.filter { it.accountId == accountId }
        if (lines.isEmpty()) null else entry to lines
    }
    val currencies = accountLines.flatMap { (_, lines) ->
        lines.flatMap { listOf(it.debit.currency to it.debit.unit, it.credit.currency to it.credit.unit) }
    }.distinct()
    if (currencies.size > 1) {
        return LedgerResult.Failure("MULTIPLE_REPORT_CURRENCIES", "A general ledger must use one currency and unit.")
    }
    val currency = currencies.firstOrNull()?.first ?: "IRR"
    val unit = currencies.firstOrNull()?.second ?: MoneyUnit.RIAL

    fun balance(amount: Long): LedgerBalance = LedgerBalance(
        amount = Money(if (amount >= 0L) amount else Math.negateExact(amount), currency, unit),
        side = if (amount >= 0L) account.normalSide else
            if (account.normalSide == AccountSide.DEBIT) AccountSide.CREDIT else AccountSide.DEBIT
    )

    return try {
        var running = 0L
        val rows = mutableListOf<GeneralLedgerRow>()
        accountLines.forEach { (entry, lines) ->
            var debit = 0L
            var credit = 0L
            lines.forEach { line ->
                if (line.debit.currency != line.credit.currency || line.debit.unit != line.credit.unit ||
                    line.debit.currency != currency || line.debit.unit != unit) {
                    return LedgerResult.Failure("INVALID_JOURNAL_CURRENCY", "Journal ${entry.number} has inconsistent currency or unit.")
                }
                debit = Math.addExact(debit, line.debit.amount)
                credit = Math.addExact(credit, line.credit.amount)
            }
            val movement = if (account.normalSide == AccountSide.DEBIT) {
                Math.subtractExact(debit, credit)
            } else {
                Math.subtractExact(credit, debit)
            }
            if (fromDateEpochDay == null || entry.effectiveDateEpochDay < fromDateEpochDay) {
                running = Math.addExact(running, movement)
            } else {
                running = Math.addExact(running, movement)
                rows += GeneralLedgerRow(
                    journalNumber = entry.number,
                    dateEpochDay = entry.effectiveDateEpochDay,
                    description = entry.description,
                    debit = Money(debit, currency, unit),
                    credit = Money(credit, currency, unit),
                    runningBalance = balance(running)
                )
            }
        }
        // If a start date is supplied, reconstruct opening balance from all prior activity.
        val opening = if (fromDateEpochDay == null) balance(0L) else {
            var openingSigned = 0L
            accountLines.filter { it.first.effectiveDateEpochDay < fromDateEpochDay }.forEach { (_, lines) ->
                lines.forEach { line ->
                    val movement = if (account.normalSide == AccountSide.DEBIT) {
                        Math.subtractExact(line.debit.amount, line.credit.amount)
                    } else Math.subtractExact(line.credit.amount, line.debit.amount)
                    openingSigned = Math.addExact(openingSigned, movement)
                }
            }
            balance(openingSigned)
        }
        LedgerResult.Success(
            GeneralLedgerReport(
                account = account,
                currency = currency,
                unit = unit,
                openingBalance = opening,
                rows = rows,
                closingBalance = balance(running)
            )
        )
    } catch (_: ArithmeticException) {
        LedgerResult.Failure("REPORT_AMOUNT_OVERFLOW", "General ledger balance exceeds the supported amount range.")
    }
}
