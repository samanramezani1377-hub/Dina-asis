package com.samanramezani.dina.accounting

import org.junit.Assert.*
import org.junit.Test

class DoubleEntryLedgerTest {
    private class TestStore : LedgerStore {
        val accounts = mutableMapOf<String, Account>()
        val journal = linkedMapOf<String, JournalEntry>()
        override fun findAccount(id: String) = accounts[id]
        override fun findEntry(id: String) = journal[id]
        override fun findEntryByNumber(number: String) = journal.values.firstOrNull { it.number == number }
        override fun saveDraft(entry: JournalEntry) { journal[entry.id] = entry }
        override fun post(entry: JournalEntry) {
            check(journal[entry.id]?.status == JournalStatus.DRAFT)
            journal[entry.id] = entry
        }
        override fun saveReversal(reversal: JournalEntry) {
            check(journal[reversal.id] == null)
            check(journal.values.none { it.reversesEntryId == reversal.reversesEntryId })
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

    @Test fun balancedEntryCanBeDraftedAndPosted() {
        val (ledger, store) = fixture()
        assertTrue(ledger.createDraft("j1", "JV-1", 20000, "Opening capital", lines(), "owner") is LedgerResult.Success)
        val posted = ledger.post("j1", "owner")
        assertTrue(posted is LedgerResult.Success)
        assertEquals(JournalStatus.POSTED, store.findEntry("j1")?.status)
    }

    @Test fun unbalancedEntryIsRejected() {
        val (ledger, _) = fixture()
        val invalid = lines().toMutableList().also {
            it[1] = it[1].copy(credit = Money(99_999, unit = MoneyUnit.TOMAN))
        }
        val result = ledger.createDraft("j1", "JV-1", 20000, "Unbalanced", invalid, "owner")
        assertTrue(result is LedgerResult.Failure)
        assertEquals("UNBALANCED_ENTRY", (result as LedgerResult.Failure).code)
    }

    @Test fun singleSidedLineIsRejected() {
        val (ledger, _) = fixture()
        val invalid = listOf(
            JournalLine("cash", Money(10), Money(0)),
            JournalLine("capital", Money(0), Money(10))
        ).map { if (it.accountId == "cash") it.copy(debit = Money(10), credit = Money(10)) else it }
        val result = ledger.createDraft("j1", "JV-1", 20000, "Bad line", invalid, "owner")
        assertEquals("INVALID_JOURNAL_LINE", (result as LedgerResult.Failure).code)
    }

    @Test fun closedPeriodCannotBePosted() {
        val (ledger, _) = fixture(periodOpen = false)
        ledger.createDraft("j1", "JV-1", 20000, "Opening capital", lines(), "owner")
        val result = ledger.post("j1", "owner")
        assertEquals("PERIOD_CLOSED", (result as LedgerResult.Failure).code)
    }

    @Test fun postedEntryCanOnlyBeCorrectedByReversal() {
        val (ledger, store) = fixture()
        ledger.createDraft("j1", "JV-1", 20000, "Opening capital", lines(), "owner")
        assertTrue(ledger.post("j1", "owner") is LedgerResult.Success)
        val reversed = ledger.reverse("j1", "j2", "JV-2", "owner")
        assertTrue(reversed is LedgerResult.Success)
        assertEquals(100_000L, (reversed as LedgerResult.Success).value.lines.first().credit.amount)
        assertEquals(JournalStatus.POSTED, store.findEntry("j2")?.status)
        assertEquals("ALREADY_REVERSED", (ledger.reverse("j1", "j3", "JV-3", "owner") as LedgerResult.Failure).code)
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
            JournalLine("capital", Money(0), Money(Long.MAX_VALUE))
        )
        assertEquals("AMOUNT_OVERFLOW", (ledger.totals(overflow) as LedgerResult.Failure).code)
    }
}
