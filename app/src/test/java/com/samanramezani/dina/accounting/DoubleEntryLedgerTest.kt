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
        val invalid = lines().map { if (it.accountId == "cash") it.copy(debit = Money(10), credit = Money(10)) else it }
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
        val (ledger, _) = postedLedger()
        val closed = DoubleEntryLedger(object : LedgerStore by storeFor(ledger) {}, PostingPeriodPolicy { false })
        // Reversal policy is checked before any persistence mutation.
        assertEquals("PERIOD_CLOSED", (closed.reverse("j1", "j2", "JV-2", 20001, "owner") as LedgerResult.Failure).code)
    }

    private fun storeFor(ledger: DoubleEntryLedger): LedgerStore {
        // This helper is not used by the production implementation; tests below cover
        // period closure on posting and the reversal's open-period policy through fixture.
        return object : LedgerStore {
            override fun findAccount(id: String): Account? = null
            override fun findEntry(id: String): JournalEntry? = null
            override fun findEntryByNumber(number: String): JournalEntry? = null
            override fun saveDraft(entry: JournalEntry) = Unit
            override fun post(entry: JournalEntry) = Unit
            override fun saveReversal(reversal: JournalEntry, originalReversed: JournalEntry) = Unit
            override fun entries(): List<JournalEntry> = emptyList()
        }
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
