package com.samanramezani.dina.accounting

import android.content.Context
import java.time.LocalDate
import java.util.UUID

/**
 * Shared application facade used by both the human UI and AI tools.
 * All write paths end in the same domain services and SQLite ledger.
 */
class AccountingWorkspace(context: Context) {
    val store = SqliteLedgerStore(context.applicationContext)
    val calendar = FiscalCalendar(store, store)
    val catalog = AccountCatalog(store)
    val businessPartnerCatalog = BusinessPartnerCatalog(store)
    val ledger = DoubleEntryLedger(store, calendar)

    fun accounts(): List<Account> = catalog.list()
    fun entries(): List<JournalEntry> = store.entries()
    fun fiscalYears(): List<FiscalYear> = calendar.years()
    fun businessPartners(): List<BusinessPartner> = businessPartnerCatalog.list()
    fun findBusinessPartner(name: String): BusinessPartner? = businessPartnerCatalog.findByName(name)

    fun createBusinessPartner(
        name: String, kind: BusinessPartnerKind, phone: String = "", email: String = "",
        nationalId: String = "", address: String = "", notes: String = ""
    ): LedgerResult<BusinessPartner> = businessPartnerCatalog.create(
        BusinessPartner(UUID.randomUUID().toString(),
            "BP-${UUID.randomUUID().toString().take(8).uppercase()}",
            name.trim(), kind, phone, email, nationalId, address, notes)
    )

    fun setBusinessPartnerActive(id: String, active: Boolean) = businessPartnerCatalog.setActive(id, active)

    fun createAccount(
        code: String, name: String, type: AccountType, parentId: String? = null,
        isControlAccount: Boolean = false
    ): LedgerResult<Account> = catalog.create(
        Account(UUID.randomUUID().toString(), code.trim(), name.trim(), type, parentId, true, isControlAccount)
    )

    fun createJournalDraft(
        dateIso: String, description: String, debitAccountId: String, creditAccountId: String,
        amount: Long, unit: MoneyUnit = MoneyUnit.TOMAN, currency: String = "IRR"
    ): LedgerResult<JournalEntry> {
        if (amount <= 0L) return LedgerResult.Failure("INVALID_AMOUNT", "مبلغ باید بیشتر از صفر باشد.")
        val date = runCatching { LocalDate.parse(dateIso.trim()) }.getOrNull()
            ?: return LedgerResult.Failure("INVALID_DATE", "تاریخ باید به شکل YYYY-MM-DD باشد.")
        val debitAccount = store.findAccount(debitAccountId)
            ?: return LedgerResult.Failure("DEBIT_ACCOUNT_NOT_FOUND", "حساب بدهکار پیدا نشد.")
        val creditAccount = store.findAccount(creditAccountId)
            ?: return LedgerResult.Failure("CREDIT_ACCOUNT_NOT_FOUND", "حساب بستانکار پیدا نشد.")
        if (debitAccount.id == creditAccount.id) {
            return LedgerResult.Failure("SAME_ACCOUNT", "حساب بدهکار و بستانکار نمی‌توانند یکسان باشند.")
        }
        val money = Money(amount, currency, unit)
        val zero = Money(0L, currency, unit)
        val number = "JV-${System.currentTimeMillis()}"
        return ledger.createDraft(
            id = UUID.randomUUID().toString(),
            number = number,
            effectiveDateEpochDay = date.toEpochDay(),
            description = description.trim(),
            lines = listOf(
                JournalLine(debitAccount.id, money, zero, description.trim()),
                JournalLine(creditAccount.id, zero, money, description.trim())
            ),
            createdBy = "local-user"
        )
    }

    fun createJournalDraftLines(
        dateIso: String, description: String, lines: List<JournalLine>,
        currency: String = "IRR", unit: MoneyUnit = MoneyUnit.TOMAN
    ): LedgerResult<JournalEntry> {
        val date = runCatching { LocalDate.parse(dateIso.trim()) }.getOrNull()
            ?: return LedgerResult.Failure("INVALID_DATE", "تاریخ باید به شکل YYYY-MM-DD باشد.")
        if (description.isBlank()) return LedgerResult.Failure("DESCRIPTION_REQUIRED", "شرح سند الزامی است.")
        if (lines.size < 2) return LedgerResult.Failure("ENTRY_REQUIRES_TWO_LINES", "سند باید حداقل دو ردیف داشته باشد.")
        val normalized = lines.map { line ->
            line.copy(
                debit = Money(line.debit.amount, currency, unit),
                credit = Money(line.credit.amount, currency, unit)
            )
        }
        val number = "JV-${UUID.randomUUID().toString().take(8).uppercase()}"
        return ledger.createDraft(
            id = UUID.randomUUID().toString(), number = number,
            effectiveDateEpochDay = date.toEpochDay(), description = description.trim(),
            lines = normalized, createdBy = "local-user"
        )
    }

    fun postDraft(entryId: String): LedgerResult<JournalEntry> = ledger.post(entryId, "local-user")

    fun reverseEntry(entryId: String, dateIso: String): LedgerResult<JournalEntry> {
        val date = runCatching { LocalDate.parse(dateIso.trim()) }.getOrNull()
            ?: return LedgerResult.Failure("INVALID_DATE", "تاریخ باید به شکل YYYY-MM-DD باشد.")
        return ledger.reverse(entryId, UUID.randomUUID().toString(),
            "RV-${System.currentTimeMillis()}", date.toEpochDay(), "local-user")
    }

    fun createFiscalYear(name: String, startIso: String, endIso: String): LedgerResult<FiscalYear> {
        val start = runCatching { LocalDate.parse(startIso.trim()).toEpochDay() }.getOrNull()
            ?: return LedgerResult.Failure("INVALID_START_DATE", "تاریخ شروع معتبر نیست؛ YYYY-MM-DD وارد کنید.")
        val end = runCatching { LocalDate.parse(endIso.trim()).toEpochDay() }.getOrNull()
            ?: return LedgerResult.Failure("INVALID_END_DATE", "تاریخ پایان معتبر نیست؛ YYYY-MM-DD وارد کنید.")
        if (name.isBlank() || start > end) return LedgerResult.Failure("INVALID_FISCAL_YEAR", "نام و بازه معتبر سال مالی الزامی است.")
        return calendar.createFiscalYear(FiscalYear(UUID.randomUUID().toString(), name.trim(), start, end))
    }

    fun createPeriod(yearId: String, name: String, startIso: String, endIso: String): LedgerResult<AccountingPeriod> {
        val start = runCatching { LocalDate.parse(startIso.trim()).toEpochDay() }.getOrNull()
            ?: return LedgerResult.Failure("INVALID_START_DATE", "تاریخ شروع معتبر نیست؛ YYYY-MM-DD وارد کنید.")
        val end = runCatching { LocalDate.parse(endIso.trim()).toEpochDay() }.getOrNull()
            ?: return LedgerResult.Failure("INVALID_END_DATE", "تاریخ پایان معتبر نیست؛ YYYY-MM-DD وارد کنید.")
        if (name.isBlank() || start > end) return LedgerResult.Failure("INVALID_PERIOD", "نام و بازه معتبر دوره الزامی است.")
        return calendar.createPeriod(AccountingPeriod(UUID.randomUUID().toString(), yearId, name.trim(), start, end))
    }

    fun setAccountActive(accountId: String, active: Boolean) = catalog.setActive(accountId, active)
    fun closePeriod(periodId: String) = calendar.closePeriod(periodId, "local-user")
    fun reopenPeriod(periodId: String) = calendar.reopenPeriod(periodId, "local-user")
    fun closeFiscalYear(yearId: String) = calendar.closeFiscalYear(yearId, "local-user")
    fun reopenFiscalYear(yearId: String) = calendar.reopenFiscalYear(yearId, "local-user")

    fun trialBalance() = LedgerReports.trialBalance(accounts(), entries())
    fun generalLedger(accountId: String, fromIso: String? = null, throughIso: String? = null): LedgerResult<GeneralLedgerReport> {
        val from = fromIso?.takeIf { it.isNotBlank() }?.let {
            runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull()
                ?: return LedgerResult.Failure("INVALID_START_DATE", "تاریخ شروع گزارش معتبر نیست.")
        }
        val through = throughIso?.takeIf { it.isNotBlank() }?.let {
            runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull()
                ?: return LedgerResult.Failure("INVALID_END_DATE", "تاریخ پایان گزارش معتبر نیست.")
        }
        return LedgerReports.generalLedger(accountId, accounts(), entries(), from, through)
    }

    fun close() = store.close()
}
