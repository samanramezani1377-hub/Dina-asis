package com.samanramezani.dina.accounting

/**
 * Persistence contract. Implementations must make post() atomic and must reject
 * updates/deletes of posted entries at the storage boundary as well as here.
 */
interface LedgerStore {
    fun findAccount(id: String): Account?
    fun findEntry(id: String): JournalEntry?
    fun findEntryByNumber(number: String): JournalEntry?
    fun saveDraft(entry: JournalEntry)
    fun post(entry: JournalEntry)
    fun saveReversal(reversal: JournalEntry)
    fun entries(): List<JournalEntry>
}

fun interface PostingPeriodPolicy {
    fun isOpen(effectiveDateEpochDay: Long): Boolean
}

class DoubleEntryLedger(
    private val store: LedgerStore,
    private val periodPolicy: PostingPeriodPolicy,
    private val clock: () -> Long = System::currentTimeMillis
) {
    fun totals(lines: List<JournalLine>): LedgerResult<LedgerTotals> {
        if (lines.size < 2) return failure("ENTRY_REQUIRES_TWO_LINES", "A journal entry must contain at least two lines.")
        val first = lines.first()
        if (lines.any { it.debit.currency != first.debit.currency ||
                    it.credit.currency != first.credit.currency ||
                    it.debit.unit != first.debit.unit ||
                    it.credit.unit != first.credit.unit }) {
            return failure("MIXED_CURRENCY", "All journal lines must use the same currency and unit.")
        }
        var debit = 0L
        var credit = 0L
        try {
            for (line in lines) {
                validateLine(line)?.let { return LedgerResult.Failure(it.first, it.second) }
                debit = Math.addExact(debit, line.debit.amount)
                credit = Math.addExact(credit, line.credit.amount)
            }
        } catch (_: ArithmeticException) {
            return failure("AMOUNT_OVERFLOW", "Journal totals exceed the supported amount range.")
        }
        return LedgerResult.Success(
            LedgerTotals(
                Money(debit, first.debit.currency, first.debit.unit),
                Money(credit, first.credit.currency, first.credit.unit)
            )
        )
    }

    fun createDraft(
        id: String,
        number: String,
        effectiveDateEpochDay: Long,
        description: String,
        lines: List<JournalLine>,
        createdBy: String
    ): LedgerResult<JournalEntry> {
        if (id.isBlank() || number.isBlank() || createdBy.isBlank()) {
            return failure("MISSING_REQUIRED_FIELD", "Entry ID, number and creator are required.")
        }
        if (store.findEntry(id) != null || store.findEntryByNumber(number) != null) {
            return failure("DUPLICATE_ENTRY", "Journal entry ID or number already exists.")
        }
        val entry = JournalEntry(
            id = id,
            number = number,
            effectiveDateEpochDay = effectiveDateEpochDay,
            description = description.trim(),
            status = JournalStatus.DRAFT,
            lines = lines.toList(),
            createdAtEpochMillis = clock(),
            createdBy = createdBy
        )
        validateEntry(entry)?.let { return LedgerResult.Failure(it.first, it.second) }
        return try {
            store.saveDraft(entry)
            LedgerResult.Success(entry)
        } catch (t: Throwable) {
            failure("DRAFT_SAVE_FAILED", t.message ?: "Could not save journal draft.")
        }
    }

    fun post(entryId: String, approvedBy: String): LedgerResult<JournalEntry> {
        if (approvedBy.isBlank()) return failure("APPROVER_REQUIRED", "An authorized approver is required.")
        val draft = store.findEntry(entryId)
            ?: return failure("ENTRY_NOT_FOUND", "Journal entry was not found.")
        if (draft.status != JournalStatus.DRAFT) {
            return failure("ENTRY_NOT_DRAFT", "Only draft journal entries can be posted.")
        }
        validateEntry(draft)?.let { return LedgerResult.Failure(it.first, it.second) }
        if (!periodPolicy.isOpen(draft.effectiveDateEpochDay)) {
            return failure("PERIOD_CLOSED", "The fiscal period for this date is closed.")
        }
        val posted = draft.copy(
            status = JournalStatus.POSTED,
            postedAtEpochMillis = clock(),
            postedBy = approvedBy
        )
        return try {
            store.post(posted)
            LedgerResult.Success(posted)
        } catch (t: Throwable) {
            failure("POST_FAILED", t.message ?: "Posting failed.")
        }
    }

    fun reverse(entryId: String, reversalId: String, reversalNumber: String, approvedBy: String): LedgerResult<JournalEntry> {
        if (approvedBy.isBlank()) return failure("APPROVER_REQUIRED", "An authorized approver is required.")
        val original = store.findEntry(entryId)
            ?: return failure("ENTRY_NOT_FOUND", "Journal entry was not found.")
        if (original.status != JournalStatus.POSTED) {
            return failure("ENTRY_NOT_POSTED", "Only a posted entry can be reversed.")
        }
        if (store.entries().any { it.reversesEntryId == entryId }) {
            return failure("ALREADY_REVERSED", "This journal entry has already been reversed.")
        }
        if (store.findEntry(reversalId) != null || store.findEntryByNumber(reversalNumber) != null) {
            return failure("DUPLICATE_ENTRY", "Reversal ID or number already exists.")
        }
        if (!periodPolicy.isOpen(original.effectiveDateEpochDay)) {
            return failure("PERIOD_CLOSED", "The original fiscal period is closed; use an open-period reversal date.")
        }
        val reversedLines = original.lines.map { line ->
            line.copy(debit = line.credit, credit = line.debit, description = "Reversal: ${line.description}")
        }
        val reversal = JournalEntry(
            id = reversalId,
            number = reversalNumber,
            effectiveDateEpochDay = original.effectiveDateEpochDay,
            description = "Reversal of ${original.number}",
            status = JournalStatus.POSTED,
            lines = reversedLines,
            createdAtEpochMillis = clock(),
            postedAtEpochMillis = clock(),
            createdBy = approvedBy,
            postedBy = approvedBy,
            reversesEntryId = original.id
        )
        validateEntry(reversal)?.let { return LedgerResult.Failure(it.first, it.second) }
        return try {
            store.saveReversal(reversal)
            LedgerResult.Success(reversal)
        } catch (t: Throwable) {
            failure("REVERSAL_FAILED", t.message ?: "Reversal failed.")
        }
    }

    private fun validateEntry(entry: JournalEntry): Pair<String, String>? {
        if (entry.description.isBlank()) return "DESCRIPTION_REQUIRED" to "Journal description is required."
        val totals = totals(entry.lines)
        if (totals is LedgerResult.Failure) return totals.code to totals.message
        totals as LedgerResult.Success
        if (!totals.value.isBalanced) return "UNBALANCED_ENTRY" to "Total debits must equal total credits."
        for (line in entry.lines) {
            val account = store.findAccount(line.accountId)
                ?: return "ACCOUNT_NOT_FOUND" to "Account ${line.accountId} does not exist."
            if (!account.isActive) return "ACCOUNT_INACTIVE" to "Account ${account.code} is inactive."
        }
        return null
    }

    private fun validateLine(line: JournalLine): Pair<String, String>? {
        if (line.debit.amount < 0L || line.credit.amount < 0L) {
            return "NEGATIVE_AMOUNT" to "Debit and credit amounts cannot be negative."
        }
        val hasDebit = line.debit.amount > 0L
        val hasCredit = line.credit.amount > 0L
        if (hasDebit == hasCredit) {
            return "INVALID_JOURNAL_LINE" to "Each journal line must have exactly one positive side."
        }
        if (line.debit.currency != line.credit.currency || line.debit.unit != line.credit.unit) {
            return "MIXED_CURRENCY" to "Debit and credit on a line must use the same currency and unit."
        }
        return null
    }

    private fun <T> failure(code: String, message: String): LedgerResult<T> =
        LedgerResult.Failure(code, message)
}
