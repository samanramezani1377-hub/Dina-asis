package com.samanramezani.dina.accounting

enum class FiscalStatus { OPEN, CLOSED }

data class FiscalYear(
    val id: String,
    val name: String,
    val startEpochDay: Long,
    val endEpochDay: Long,
    val status: FiscalStatus = FiscalStatus.OPEN
) {
    init {
        require(id.isNotBlank() && name.isNotBlank())
        require(startEpochDay <= endEpochDay)
    }
}

data class AccountingPeriod(
    val id: String,
    val fiscalYearId: String,
    val name: String,
    val startEpochDay: Long,
    val endEpochDay: Long,
    val status: FiscalStatus = FiscalStatus.OPEN
) {
    init {
        require(id.isNotBlank() && fiscalYearId.isNotBlank() && name.isNotBlank())
        require(startEpochDay <= endEpochDay)
    }
}

interface FiscalCalendarStore {
    fun fiscalYears(): List<FiscalYear>
    fun findFiscalYear(id: String): FiscalYear?
    fun saveFiscalYear(year: FiscalYear)
    fun periods(fiscalYearId: String): List<AccountingPeriod>
    fun findPeriod(id: String): AccountingPeriod?
    fun savePeriod(period: AccountingPeriod)
}

/**
 * Calendar rules are date-system neutral: dates are epoch days and the UI may
 * render them in Solar Hijri, Gregorian, or another calendar without changing storage.
 */
class FiscalCalendar(
    private val store: FiscalCalendarStore,
    private val ledgerStore: LedgerStore
) : PostingPeriodPolicy {

    fun years(): List<FiscalYear> = store.fiscalYears().sortedBy { it.startEpochDay }

    fun periods(fiscalYearId: String): List<AccountingPeriod> =
        store.periods(fiscalYearId).sortedBy { it.startEpochDay }

    fun createFiscalYear(year: FiscalYear): LedgerResult<FiscalYear> {
        if (year.id.isBlank() || year.name.isBlank() || year.startEpochDay > year.endEpochDay) {
            return failure("INVALID_FISCAL_YEAR", "Fiscal year identity, name and date range are required.")
        }
        if (store.findFiscalYear(year.id) != null) return failure("DUPLICATE_FISCAL_YEAR", "Fiscal year ID already exists.")
        if (store.fiscalYears().any { overlaps(year.startEpochDay, year.endEpochDay, it.startEpochDay, it.endEpochDay) }) {
            return failure("OVERLAPPING_FISCAL_YEAR", "Fiscal years must not overlap.")
        }
        return persist { store.saveFiscalYear(year) }.let {
            if (it == null) LedgerResult.Success(year) else LedgerResult.Failure("FISCAL_YEAR_SAVE_FAILED", it)
        }
    }

    fun createPeriod(period: AccountingPeriod): LedgerResult<AccountingPeriod> {
        val year = store.findFiscalYear(period.fiscalYearId)
            ?: return failure("FISCAL_YEAR_NOT_FOUND", "The selected fiscal year does not exist.")
        if (year.status != FiscalStatus.OPEN) return failure("FISCAL_YEAR_CLOSED", "Cannot add a period to a closed fiscal year.")
        if (period.startEpochDay < year.startEpochDay || period.endEpochDay > year.endEpochDay ||
            period.startEpochDay > period.endEpochDay) {
            return failure("PERIOD_OUTSIDE_FISCAL_YEAR", "Accounting period must be entirely inside its fiscal year.")
        }
        if (store.findPeriod(period.id) != null) return failure("DUPLICATE_PERIOD", "Accounting period ID already exists.")
        val existing = store.periods(period.fiscalYearId)
        if (existing.any { it.name.equals(period.name, ignoreCase = true) }) {
            return failure("DUPLICATE_PERIOD_NAME", "Period name already exists in this fiscal year.")
        }
        if (existing.any { overlaps(period.startEpochDay, period.endEpochDay, it.startEpochDay, it.endEpochDay) }) {
            return failure("OVERLAPPING_PERIOD", "Accounting periods in one fiscal year must not overlap.")
        }
        return persist { store.savePeriod(period) }.let {
            if (it == null) LedgerResult.Success(period) else LedgerResult.Failure("PERIOD_SAVE_FAILED", it)
        }
    }

    fun closePeriod(periodId: String, actor: String): LedgerResult<AccountingPeriod> {
        if (actor.isBlank()) return failure("ACTOR_REQUIRED", "A user identity is required to close a period.")
        val period = store.findPeriod(periodId)
            ?: return failure("PERIOD_NOT_FOUND", "Accounting period was not found.")
        if (period.status == FiscalStatus.CLOSED) return failure("PERIOD_ALREADY_CLOSED", "Accounting period is already closed.")
        if (ledgerStore.entries().any {
                it.status == JournalStatus.DRAFT &&
                    it.effectiveDateEpochDay in period.startEpochDay..period.endEpochDay
            }) {
            return failure("DRAFT_ENTRIES_EXIST", "Resolve or move draft journal entries before closing this period.")
        }
        val closed = period.copy(status = FiscalStatus.CLOSED)
        return persist { store.savePeriod(closed) }.let {
            if (it == null) LedgerResult.Success(closed) else LedgerResult.Failure("PERIOD_CLOSE_FAILED", it)
        }
    }

    fun reopenPeriod(periodId: String, actor: String): LedgerResult<AccountingPeriod> {
        if (actor.isBlank()) return failure("ACTOR_REQUIRED", "A user identity is required to reopen a period.")
        val period = store.findPeriod(periodId)
            ?: return failure("PERIOD_NOT_FOUND", "Accounting period was not found.")
        val year = store.findFiscalYear(period.fiscalYearId)
            ?: return failure("FISCAL_YEAR_NOT_FOUND", "The parent fiscal year does not exist.")
        if (year.status != FiscalStatus.OPEN) return failure("FISCAL_YEAR_CLOSED", "Reopen the fiscal year before reopening its period.")
        if (period.status == FiscalStatus.OPEN) return failure("PERIOD_ALREADY_OPEN", "Accounting period is already open.")
        val reopened = period.copy(status = FiscalStatus.OPEN)
        return persist { store.savePeriod(reopened) }.let {
            if (it == null) LedgerResult.Success(reopened) else LedgerResult.Failure("PERIOD_REOPEN_FAILED", it)
        }
    }

    fun closeFiscalYear(yearId: String, actor: String): LedgerResult<FiscalYear> {
        if (actor.isBlank()) return failure("ACTOR_REQUIRED", "A user identity is required to close a fiscal year.")
        val year = store.findFiscalYear(yearId)
            ?: return failure("FISCAL_YEAR_NOT_FOUND", "Fiscal year was not found.")
        if (year.status == FiscalStatus.CLOSED) return failure("FISCAL_YEAR_ALREADY_CLOSED", "Fiscal year is already closed.")
        if (store.periods(yearId).any { it.status != FiscalStatus.CLOSED }) {
            return failure("OPEN_PERIODS_EXIST", "Close every accounting period before closing the fiscal year.")
        }
        if (ledgerStore.entries().any {
                it.status == JournalStatus.DRAFT &&
                    it.effectiveDateEpochDay in year.startEpochDay..year.endEpochDay
            }) {
            return failure("DRAFT_ENTRIES_EXIST", "Resolve draft journal entries before closing the fiscal year.")
        }
        val closed = year.copy(status = FiscalStatus.CLOSED)
        return persist { store.saveFiscalYear(closed) }.let {
            if (it == null) LedgerResult.Success(closed) else LedgerResult.Failure("FISCAL_YEAR_CLOSE_FAILED", it)
        }
    }

    fun reopenFiscalYear(yearId: String, actor: String): LedgerResult<FiscalYear> {
        if (actor.isBlank()) return failure("ACTOR_REQUIRED", "A user identity is required to reopen a fiscal year.")
        val year = store.findFiscalYear(yearId)
            ?: return failure("FISCAL_YEAR_NOT_FOUND", "Fiscal year was not found.")
        if (year.status == FiscalStatus.OPEN) return failure("FISCAL_YEAR_ALREADY_OPEN", "Fiscal year is already open.")
        val reopened = year.copy(status = FiscalStatus.OPEN)
        return persist { store.saveFiscalYear(reopened) }.let {
            if (it == null) LedgerResult.Success(reopened) else LedgerResult.Failure("FISCAL_YEAR_REOPEN_FAILED", it)
        }
    }

    override fun isOpen(effectiveDateEpochDay: Long): Boolean {
        val year = store.fiscalYears().singleOrNull {
            effectiveDateEpochDay in it.startEpochDay..it.endEpochDay
        } ?: return false
        if (year.status != FiscalStatus.OPEN) return false
        return store.periods(year.id).any {
            it.status == FiscalStatus.OPEN &&
                effectiveDateEpochDay in it.startEpochDay..it.endEpochDay
        }
    }

    private fun overlaps(aStart: Long, aEnd: Long, bStart: Long, bEnd: Long): Boolean =
        aStart <= bEnd && bStart <= aEnd

    private inline fun persist(block: () -> Unit): String? = try {
        block()
        null
    } catch (t: Throwable) {
        t.message ?: "Storage operation failed."
    }

    private fun <T> failure(code: String, message: String): LedgerResult<T> =
        LedgerResult.Failure(code, message)
}
