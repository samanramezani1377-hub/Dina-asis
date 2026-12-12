package com.samanramezani.dina.accounting

import org.junit.Assert.*
import org.junit.Test

class DoubleEntryLedgerTest {
    private class TestStore : LedgerStore, AccountCatalogStore, FiscalCalendarStore {
        val accounts = mutableMapOf<String, Account>()
        val journal = linkedMapOf<String, JournalEntry>()
        val years = linkedMapOf<String, FiscalYear>()
        val accountingPeriods = linkedMapOf<String, AccountingPeriod>()
        override fun fiscalYears() = years.values.toList()
        override fun findFiscalYear(id: String) = years[id]
        override fun saveFiscalYear(year: FiscalYear) { years[year.id] = year }
        override fun periods(fiscalYearId: String) = accountingPeriods.values.filter { it.fiscalYearId == fiscalYearId }
        override fun findPeriod(id: String) = accountingPeriods[id]
        override fun savePeriod(period: AccountingPeriod) { accountingPeriods[period.id] = period }
        override fun findAccount(id: String) = accounts[id]
        override fun findAccountByCode(code: String) = accounts.values.firstOrNull { it.code == code }
        override fun accounts() = accounts.values.toList()
        override fun saveAccount(account: Account) { accounts[account.id] = account }
        override fun findEntry(id: String) = journal[id]
        override fun findEntryByNumber(number: String) = journal.values.firstOrNull { it.number == number }
        override fun saveDraft(entry: JournalEntry) { journal[entry.id] = entry }
        override fun post(entry: JournalEntry) {
            check(journal[entry.id]?.status == JournalStatus.DRAFT)
            journal[entry.id] = entry
        }
        override fun saveReversal(reversal: JournalEntry, originalReversed: JournalEntry) {
            check(journal[originalReversed.id]?.status == JournalStatus.POSTED)
            check(journal[reversal.id] == null)
            check(journal.values.none { it.reversesEntryId == originalReversed.id })
            journal[originalReversed.id] = originalReversed
            journal[reversal.id] = reversal
        }
        override fun entries() = journal.values.toList()
    }

    private fun fixture(periodOpen: Boolean = true): Pair<DoubleEntryLedger, TestStore> {
        val store = TestStore()
        store.accounts["cash"] = Account("cash", "1000", "Cash", AccountType.ASSET)
        store.accounts["capital"] = Account("capital", "3000", "Capital", AccountType.EQUITY)
        return DoubleEntryLedger(store, PostingPeriodPolicy { periodOpen }, { 1234L }) to store
    }

    private fun lines(amount: Long = 100_000L) = listOf(
        JournalLine("cash", Money(amount, unit = MoneyUnit.TOMAN), Money(0, unit = MoneyUnit.TOMAN)),
        JournalLine("capital", Money(0, unit = MoneyUnit.TOMAN), Money(amount, unit = MoneyUnit.TOMAN))
    )

    private fun postedLedger(): Pair<DoubleEntryLedger, TestStore> {
        val (ledger, store) = fixture()
        assertTrue(ledger.createDraft("j1", "JV-1", 20000, "Opening capital", lines(), "owner") is LedgerResult.Success)
        assertTrue(ledger.post("j1", "owner") is LedgerResult.Success)
        return ledger to store
    }

    @Test fun balancedEntryCanBeDraftedAndPosted() {
        val (ledger, store) = fixture()
        assertTrue(ledger.createDraft("j1", "JV-1", 20000, "Opening capital", lines(), "owner") is LedgerResult.Success)
        assertTrue(ledger.post("j1", "owner") is LedgerResult.Success)
        assertEquals(JournalStatus.POSTED, store.findEntry("j1")?.status)
    }

    @Test fun unbalancedEntryIsRejected() {
        val (ledger, _) = fixture()
        val invalid = lines().toMutableList().also { it[1] = it[1].copy(credit = Money(99_999, unit = MoneyUnit.TOMAN)) }
        val result = ledger.createDraft("j1", "JV-1", 20000, "Unbalanced", invalid, "owner")
        assertEquals("UNBALANCED_ENTRY", (result as LedgerResult.Failure).code)
    }

    @Test fun singleSidedLineIsRejected() {
        val (ledger, _) = fixture()
        val invalid = lines().map { if (it.accountId == "cash") it.copy(debit = Money(10, unit = MoneyUnit.TOMAN), credit = Money(10, unit = MoneyUnit.TOMAN)) else it }
        assertEquals("INVALID_JOURNAL_LINE", (ledger.createDraft("j1", "JV-1", 20000, "Bad line", invalid, "owner") as LedgerResult.Failure).code)
    }

    @Test fun closedPeriodCannotBePosted() {
        val (ledger, _) = fixture(periodOpen = false)
        ledger.createDraft("j1", "JV-1", 20000, "Opening capital", lines(), "owner")
        assertEquals("PERIOD_CLOSED", (ledger.post("j1", "owner") as LedgerResult.Failure).code)
    }

    @Test fun reversalIsPostedInOpenPeriodAndMarksOriginalReversed() {
        val (ledger, store) = postedLedger()
        val reversed = ledger.reverse("j1", "j2", "JV-2", 20001, "owner")
        assertTrue(reversed is LedgerResult.Success)
        assertEquals(100_000L, (reversed as LedgerResult.Success).value.lines.first().credit.amount)
        assertEquals(JournalStatus.REVERSED, store.findEntry("j1")?.status)
        assertEquals(JournalStatus.POSTED, store.findEntry("j2")?.status)
        assertEquals("ALREADY_REVERSED", (ledger.reverse("j1", "j3", "JV-3", 20002, "owner") as LedgerResult.Failure).code)
    }

    @Test fun reversalCannotUseClosedPeriod() {
        val (_, store) = postedLedger()
        val closedLedger = DoubleEntryLedger(store, PostingPeriodPolicy { false }, { 1234L })
        assertEquals("PERIOD_CLOSED",
            (closedLedger.reverse("j1", "j2", "JV-2", 20001, "owner") as LedgerResult.Failure).code)
        assertEquals(JournalStatus.POSTED, store.findEntry("j1")?.status)
    }

    @Test fun mixedCurrencyAndOverflowAreRejected() {
        val (ledger, _) = fixture()
        val mixed = listOf(
            JournalLine("cash", Money(10, "IRR"), Money(0, "IRR")),
            JournalLine("capital", Money(0, "USD"), Money(10, "USD"))
        )
        assertEquals("MIXED_CURRENCY", (ledger.totals(mixed) as LedgerResult.Failure).code)
        val overflow = listOf(
            JournalLine("cash", Money(Long.MAX_VALUE), Money(0)),
            JournalLine("cash", Money(1), Money(0)),
            JournalLine("capital", Money(0), Money(Long.MAX_VALUE))
        )
        assertEquals("AMOUNT_OVERFLOW", (ledger.totals(overflow) as LedgerResult.Failure).code)
    }

    @Test fun generalLedgerCalculatesOpeningAndRunningBalancesWithinDateRange() {
        val (ledger, store) = fixture()
        ledger.createDraft("j1", "JV-1", 20000, "Opening capital", lines(100_000), "owner")
        ledger.post("j1", "owner")
        ledger.createDraft("j2", "JV-2", 20001, "Additional capital", lines(50_000), "owner")
        ledger.post("j2", "owner")
        val reportResult = LedgerReports.generalLedger(
            "cash", store.accounts.values.toList(), store.entries(), 20001, 20001
        )
        assertTrue(reportResult is LedgerResult.Success)
        val report = (reportResult as LedgerResult.Success).value
        assertEquals(100_000L, report.openingBalance.amount.amount)
        assertEquals(AccountSide.DEBIT, report.openingBalance.side)
        assertEquals(1, report.rows.size)
        assertEquals(150_000L, report.rows.single().runningBalance.amount.amount)
        assertEquals(150_000L, report.closingBalance.amount.amount)
    }

    @Test fun generalLedgerUsesCreditNormalSideForLiabilityAccounts() {
        val (ledger, store) = fixture()
        store.saveAccount(Account("loan", "2000", "Loan", AccountType.LIABILITY))
        val liabilityLines = listOf(
            JournalLine("cash", Money(75, unit = MoneyUnit.TOMAN), Money(0, unit = MoneyUnit.TOMAN)),
            JournalLine("loan", Money(0, unit = MoneyUnit.TOMAN), Money(75, unit = MoneyUnit.TOMAN))
        )
        ledger.createDraft("loan-journal", "JV-L", 20000, "Loan received", liabilityLines, "owner")
        ledger.post("loan-journal", "owner")
        val result = LedgerReports.generalLedger("loan", store.accounts.values.toList(), store.entries())
        assertTrue(result is LedgerResult.Success)
        val report = (result as LedgerResult.Success).value
        assertEquals(AccountSide.CREDIT, report.closingBalance.side)
        assertEquals(75L, report.closingBalance.amount.amount)
    }

    @Test fun generalLedgerExcludesDraftAndIncludesReversalMovement() {
        val (ledger, store) = postedLedger()
        ledger.createDraft("draft", "JV-D", 20002, "Draft only", lines(20_000), "owner")
        val report = LedgerReports.generalLedger("cash", store.accounts.values.toList(), store.entries())
        assertTrue(report is LedgerResult.Success)
        assertEquals(100_000L, (report as LedgerResult.Success).value.closingBalance.amount.amount)
        assertTrue(ledger.reverse("j1", "j2", "JV-2", 20001, "owner") is LedgerResult.Success)
        val after = LedgerReports.generalLedger("cash", store.accounts.values.toList(), store.entries())
        assertTrue(after is LedgerResult.Success)
        assertEquals(0L, (after as LedgerResult.Success).value.closingBalance.amount.amount)
    }

    @Test fun fiscalCalendarRejectsOverlappingYearsAndPeriodsOutsideYear() {
        val (ledger, store) = fixture()
        val calendar = FiscalCalendar(store, store)
        assertTrue(calendar.createFiscalYear(FiscalYear("fy", "FY 2026", 100, 199)) is LedgerResult.Success)
        assertEquals("OVERLAPPING_FISCAL_YEAR",
            (calendar.createFiscalYear(FiscalYear("fy2", "FY 2027", 199, 300)) as LedgerResult.Failure).code)
        assertEquals("PERIOD_OUTSIDE_FISCAL_YEAR",
            (calendar.createPeriod(AccountingPeriod("p0", "fy", "Outside", 99, 120)) as LedgerResult.Failure).code)
        assertTrue(calendar.createPeriod(AccountingPeriod("p1", "fy", "P1", 100, 149)) is LedgerResult.Success)
        assertEquals("OVERLAPPING_PERIOD",
            (calendar.createPeriod(AccountingPeriod("p2", "fy", "P2", 149, 180)) as LedgerResult.Failure).code)
    }

    @Test fun fiscalCalendarControlsPostingBoundariesAndClosedPeriods() {
        val (_, store) = fixture()
        val calendar = FiscalCalendar(store, store)
        assertTrue(calendar.createFiscalYear(FiscalYear("fy", "FY", 100, 199)) is LedgerResult.Success)
        assertTrue(calendar.createPeriod(AccountingPeriod("p1", "fy", "First", 100, 149)) is LedgerResult.Success)
        assertTrue(calendar.createPeriod(AccountingPeriod("p2", "fy", "Second", 150, 199)) is LedgerResult.Success)
        assertTrue(calendar.isOpen(100))
        assertTrue(calendar.isOpen(149))
        assertFalse(calendar.isOpen(99))
        assertFalse(calendar.isOpen(150 + 50))
        assertTrue(calendar.closePeriod("p1", "owner") is LedgerResult.Success)
        assertFalse(calendar.isOpen(100))
        assertTrue(calendar.isOpen(150))
        assertEquals("PERIOD_ALREADY_CLOSED", (calendar.closePeriod("p1", "owner") as LedgerResult.Failure).code)
        assertTrue(calendar.reopenPeriod("p1", "owner") is LedgerResult.Success)
        assertTrue(calendar.isOpen(100))
    }

    @Test fun periodCannotCloseWhileDraftEntriesRemainAndYearRequiresClosedPeriods() {
        val (ledger, store) = fixture()
        val calendar = FiscalCalendar(store, store)
        assertTrue(calendar.createFiscalYear(FiscalYear("fy", "FY", 20000, 20099)) is LedgerResult.Success)
        assertTrue(calendar.createPeriod(AccountingPeriod("p1", "fy", "P1", 20000, 20049)) is LedgerResult.Success)
        assertTrue(calendar.createPeriod(AccountingPeriod("p2", "fy", "P2", 20050, 20099)) is LedgerResult.Success)
        assertTrue(ledger.createDraft("draft", "D-1", 20010, "Unposted", lines(), "owner") is LedgerResult.Success)
        assertEquals("DRAFT_ENTRIES_EXIST", (calendar.closePeriod("p1", "owner") as LedgerResult.Failure).code)
        assertEquals("OPEN_PERIODS_EXIST", (calendar.closeFiscalYear("fy", "owner") as LedgerResult.Failure).code)
        assertTrue(ledger.post("draft", "owner") is LedgerResult.Success)
        assertTrue(calendar.closePeriod("p1", "owner") is LedgerResult.Success)
        assertTrue(calendar.closePeriod("p2", "owner") is LedgerResult.Success)
        assertTrue(calendar.closeFiscalYear("fy", "owner") is LedgerResult.Success)
        assertFalse(calendar.isOpen(20010))
        assertEquals("FISCAL_YEAR_CLOSED", (calendar.reopenPeriod("p1", "owner") as LedgerResult.Failure).code)
        assertTrue(calendar.reopenFiscalYear("fy", "owner") is LedgerResult.Success)
        assertTrue(calendar.reopenPeriod("p1", "owner") is LedgerResult.Success)
    }

    @Test fun trialBalanceExcludesDraftEntries() {
        val (ledger, store) = fixture()
        ledger.createDraft("draft", "JV-DRAFT", 20000, "Unposted opening", lines(), "owner")
        val result = LedgerReports.trialBalance(store.accounts.values.toList(), store.entries())
        assertTrue(result is LedgerResult.Success)
        val report = (result as LedgerResult.Success).value
        assertTrue(report.rows.isEmpty())
        assertEquals(0L, report.totalDebits.amount)
        assertEquals(0L, report.totalCredits.amount)
        assertTrue(report.isBalanced)
    }

    @Test fun trialBalanceIncludesPostedAndReversalAndBalancesToZero() {
        val (ledger, store) = postedLedger()
        val before = LedgerReports.trialBalance(store.accounts.values.toList(), store.entries())
        assertTrue(before is LedgerResult.Success)
        val beforeReport = (before as LedgerResult.Success).value
        assertEquals(100_000L, beforeReport.totalDebits.amount)
        assertEquals(100_000L, beforeReport.totalCredits.amount)
        assertEquals(2, beforeReport.rows.size)

        assertTrue(ledger.reverse("j1", "j2", "JV-2", 20001, "owner") is LedgerResult.Success)
        val after = LedgerReports.trialBalance(store.accounts.values.toList(), store.entries())
        assertTrue(after is LedgerResult.Success)
        val afterReport = (after as LedgerResult.Success).value
        assertTrue(afterReport.rows.isEmpty())
        assertEquals(0L, afterReport.totalDebits.amount)
        assertEquals(0L, afterReport.totalCredits.amount)
        assertTrue(afterReport.isBalanced)
    }

    @Test fun trialBalanceRejectsMissingAccountsAndMixedCurrency() {
        val (_, store) = postedLedger()
        val missingAccountEntry = store.entries().single().copy(
            lines = listOf(store.entries().single().lines.first().copy(accountId = "missing"))
        )
        assertEquals(
            "ACCOUNT_NOT_FOUND",
            (LedgerReports.trialBalance(store.accounts.values.toList(), listOf(missingAccountEntry)) as LedgerResult.Failure).code
        )
        val mixedEntry = store.entries().single().copy(
            lines = store.entries().single().lines.mapIndexed { index, line ->
                if (index == 1) line.copy(
                    debit = Money(0, "USD", MoneyUnit.TOMAN),
                    credit = Money(100_000, "USD", MoneyUnit.TOMAN)
                ) else line
            }
        )
        assertEquals(
            "MULTIPLE_REPORT_CURRENCIES",
            (LedgerReports.trialBalance(store.accounts.values.toList(), listOf(mixedEntry)) as LedgerResult.Failure).code
        )
    }

    @Test fun trialBalanceRejectsMultipleCurrenciesEvenWhenEachNetsToZero() {
        val (_, store) = postedLedger()
        val base = store.entries().single()
        val reversedIrr = base.copy(
            id = "irr-reversal", number = "JV-IRR-R", status = JournalStatus.POSTED,
            lines = base.lines.map { it.copy(debit = it.credit, credit = it.debit) }
        )
        val usd = base.copy(
            id = "usd", number = "JV-USD",
            lines = base.lines.map { line ->
                line.copy(
                    debit = Money(line.debit.amount, "USD", MoneyUnit.RIAL),
                    credit = Money(line.credit.amount, "USD", MoneyUnit.RIAL)
                )
            }
        )
        val reversedUsd = usd.copy(
            id = "usd-reversal", number = "JV-USD-R", status = JournalStatus.POSTED,
            lines = usd.lines.map { it.copy(debit = it.credit, credit = it.debit) }
        )
        val result = LedgerReports.trialBalance(
            store.accounts.values.toList(),
            listOf(base, reversedIrr, usd, reversedUsd)
        )
        assertEquals("MULTIPLE_REPORT_CURRENCIES", (result as LedgerResult.Failure).code)
    }



    @Test fun balancedMultiLineJournalCanBeDraftedAndPosted() {
        val (ledger, store) = fixture()
        store.accounts["expense"] = Account("expense", "5000", "Expense", AccountType.EXPENSE)
        store.accounts["payable"] = Account("payable", "2000", "Payable", AccountType.LIABILITY)
        val amount = 40_000L
        val zero = Money(0L, unit = MoneyUnit.TOMAN)
        val journalLines = listOf(
            JournalLine("cash", Money(amount, unit = MoneyUnit.TOMAN), zero),
            JournalLine("expense", Money(amount, unit = MoneyUnit.TOMAN), zero),
            JournalLine("capital", zero, Money(30_000L, unit = MoneyUnit.TOMAN)),
            JournalLine("payable", zero, Money(50_000L, unit = MoneyUnit.TOMAN))
        )
        assertTrue(ledger.createDraft("multi", "JV-MULTI", 20000, "Multi-line test", journalLines, "owner") is LedgerResult.Success)
        assertTrue(ledger.post("multi", "owner") is LedgerResult.Success)
        assertEquals(4, store.findEntry("multi")?.lines?.size)
        assertEquals(JournalStatus.POSTED, store.findEntry("multi")?.status)
    }
}
