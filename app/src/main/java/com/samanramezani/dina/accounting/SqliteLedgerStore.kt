package com.samanramezani.dina.accounting

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Durable local ledger store. Posted journal entries are immutable through this API.
 * Posting and reversal each run in a single SQLite transaction.
 */
class SqliteLedgerStore(context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION), LedgerStore, AccountCatalogStore, FiscalCalendarStore, BusinessPartnerStore {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE accounts (
            id TEXT PRIMARY KEY NOT NULL,
            code TEXT NOT NULL UNIQUE,
            name TEXT NOT NULL,
            type TEXT NOT NULL,
            parent_id TEXT NULL REFERENCES accounts(id),
            is_active INTEGER NOT NULL DEFAULT 1,
            is_control INTEGER NOT NULL DEFAULT 0
        )""".trimIndent())
        db.execSQL("""CREATE TABLE journal_entries (
            id TEXT PRIMARY KEY NOT NULL,
            number TEXT NOT NULL UNIQUE,
            effective_date INTEGER NOT NULL,
            description TEXT NOT NULL,
            status TEXT NOT NULL CHECK(status IN ('DRAFT','POSTED','REVERSED')),
            created_at INTEGER NOT NULL,
            posted_at INTEGER NULL,
            created_by TEXT NOT NULL,
            posted_by TEXT NULL,
            reverses_entry_id TEXT NULL UNIQUE REFERENCES journal_entries(id)
        )""".trimIndent())
        db.execSQL("""CREATE TABLE journal_lines (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            entry_id TEXT NOT NULL REFERENCES journal_entries(id) ON DELETE RESTRICT,
            line_no INTEGER NOT NULL,
            account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE RESTRICT,
            debit_amount INTEGER NOT NULL CHECK(debit_amount >= 0),
            credit_amount INTEGER NOT NULL CHECK(credit_amount >= 0),
            currency TEXT NOT NULL,
            money_unit TEXT NOT NULL CHECK(money_unit IN ('RIAL','TOMAN')),
            description TEXT NOT NULL,
            UNIQUE(entry_id, line_no),
            CHECK((debit_amount > 0 AND credit_amount = 0) OR (credit_amount > 0 AND debit_amount = 0))
        )""".trimIndent())
        db.execSQL("CREATE INDEX idx_journal_entries_date ON journal_entries(effective_date, status)")
        db.execSQL("CREATE INDEX idx_journal_lines_account ON journal_lines(account_id, entry_id)")
        createFiscalCalendarTables(db)
        createBusinessPartnerTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Additive migrations preserve existing accounting records.
        if (oldVersion < 2) createFiscalCalendarTables(db)
        if (oldVersion < 3) createBusinessPartnerTable(db)
        if (newVersion > 3) throw IllegalStateException("No migration path from database version $newVersion")
    }

    private fun createBusinessPartnerTable(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS business_partners (
            id TEXT PRIMARY KEY NOT NULL,
            code TEXT NOT NULL UNIQUE,
            name TEXT NOT NULL,
            kind TEXT NOT NULL CHECK(kind IN ('CUSTOMER','SUPPLIER','BOTH')),
            phone TEXT NOT NULL DEFAULT '',
            email TEXT NOT NULL DEFAULT '',
            national_id TEXT NOT NULL DEFAULT '',
            address TEXT NOT NULL DEFAULT '',
            notes TEXT NOT NULL DEFAULT '',
            is_active INTEGER NOT NULL DEFAULT 1
        )""".trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_business_partners_name ON business_partners(name COLLATE NOCASE)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_business_partners_phone ON business_partners(phone)")
    }

    private fun createFiscalCalendarTables(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS fiscal_years (
            id TEXT PRIMARY KEY NOT NULL,
            name TEXT NOT NULL,
            start_day INTEGER NOT NULL,
            end_day INTEGER NOT NULL,
            status TEXT NOT NULL CHECK(status IN ('OPEN','CLOSED')),
            CHECK(start_day <= end_day)
        )""".trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_fiscal_year_dates ON fiscal_years(start_day, end_day)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS accounting_periods (
            id TEXT PRIMARY KEY NOT NULL,
            fiscal_year_id TEXT NOT NULL REFERENCES fiscal_years(id) ON DELETE RESTRICT,
            name TEXT NOT NULL,
            start_day INTEGER NOT NULL,
            end_day INTEGER NOT NULL,
            status TEXT NOT NULL CHECK(status IN ('OPEN','CLOSED')),
            UNIQUE(fiscal_year_id, name),
            CHECK(start_day <= end_day)
        )""".trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_accounting_period_dates ON accounting_periods(start_day, end_day, status)")
    }

    override fun fiscalYears(): List<FiscalYear> {
        val result = mutableListOf<FiscalYear>()
        readableDatabase.query("fiscal_years", null, null, null, null, null, "start_day ASC").use { c ->
            while (c.moveToNext()) result += c.toFiscalYear()
        }
        return result
    }

    override fun findFiscalYear(id: String): FiscalYear? =
        readableDatabase.query("fiscal_years", null, "id=?", arrayOf(id), null, null, null)
            .use { if (it.moveToFirst()) it.toFiscalYear() else null }

    override fun saveFiscalYear(year: FiscalYear) {
        val values = ContentValues().apply {
            put("id", year.id); put("name", year.name); put("start_day", year.startEpochDay)
            put("end_day", year.endEpochDay); put("status", year.status.name)
        }
        val db = writableDatabase
        if (findFiscalYear(year.id) == null) db.insertOrThrow("fiscal_years", null, values)
        else check(db.update("fiscal_years", values, "id=?", arrayOf(year.id)) == 1)
    }

    override fun periods(fiscalYearId: String): List<AccountingPeriod> {
        val result = mutableListOf<AccountingPeriod>()
        readableDatabase.query("accounting_periods", null, "fiscal_year_id=?", arrayOf(fiscalYearId),
            null, null, "start_day ASC").use { c -> while (c.moveToNext()) result += c.toAccountingPeriod() }
        return result
    }

    override fun findPeriod(id: String): AccountingPeriod? =
        readableDatabase.query("accounting_periods", null, "id=?", arrayOf(id), null, null, null)
            .use { if (it.moveToFirst()) it.toAccountingPeriod() else null }

    override fun savePeriod(period: AccountingPeriod) {
        val values = ContentValues().apply {
            put("id", period.id); put("fiscal_year_id", period.fiscalYearId); put("name", period.name)
            put("start_day", period.startEpochDay); put("end_day", period.endEpochDay); put("status", period.status.name)
        }
        val db = writableDatabase
        if (findPeriod(period.id) == null) db.insertOrThrow("accounting_periods", null, values)
        else check(db.update("accounting_periods", values, "id=?", arrayOf(period.id)) == 1)
    }

    private fun Cursor.toFiscalYear() = FiscalYear(
        id = getString(getColumnIndexOrThrow("id")),
        name = getString(getColumnIndexOrThrow("name")),
        startEpochDay = getLong(getColumnIndexOrThrow("start_day")),
        endEpochDay = getLong(getColumnIndexOrThrow("end_day")),
        status = FiscalStatus.valueOf(getString(getColumnIndexOrThrow("status")))
    )

    private fun Cursor.toAccountingPeriod() = AccountingPeriod(
        id = getString(getColumnIndexOrThrow("id")),
        fiscalYearId = getString(getColumnIndexOrThrow("fiscal_year_id")),
        name = getString(getColumnIndexOrThrow("name")),
        startEpochDay = getLong(getColumnIndexOrThrow("start_day")),
        endEpochDay = getLong(getColumnIndexOrThrow("end_day")),
        status = FiscalStatus.valueOf(getString(getColumnIndexOrThrow("status")))
    )

    override fun findBusinessPartner(id: String): BusinessPartner? =
        readableDatabase.query("business_partners", null, "id=?", arrayOf(id), null, null, null)
            .use { if (it.moveToFirst()) it.toBusinessPartner() else null }

    override fun findBusinessPartnerByCode(code: String): BusinessPartner? =
        readableDatabase.query("business_partners", null, "code=?", arrayOf(code), null, null, null)
            .use { if (it.moveToFirst()) it.toBusinessPartner() else null }

    override fun businessPartners(): List<BusinessPartner> {
        val result = mutableListOf<BusinessPartner>()
        readableDatabase.query("business_partners", null, null, null, null, null, "name COLLATE NOCASE ASC")
            .use { cursor -> while (cursor.moveToNext()) result += cursor.toBusinessPartner() }
        return result
    }

    override fun saveBusinessPartner(partner: BusinessPartner) {
        val values = ContentValues().apply {
            put("id", partner.id); put("code", partner.code); put("name", partner.name)
            put("kind", partner.kind.name); put("phone", partner.phone); put("email", partner.email)
            put("national_id", partner.nationalId); put("address", partner.address)
            put("notes", partner.notes); put("is_active", if (partner.isActive) 1 else 0)
        }
        val db = writableDatabase
        if (findBusinessPartner(partner.id) == null) db.insertOrThrow("business_partners", null, values)
        else check(db.update("business_partners", values, "id=?", arrayOf(partner.id)) == 1)
    }

    private fun Cursor.toBusinessPartner() = BusinessPartner(
        id = getString(getColumnIndexOrThrow("id")),
        code = getString(getColumnIndexOrThrow("code")),
        name = getString(getColumnIndexOrThrow("name")),
        kind = BusinessPartnerKind.valueOf(getString(getColumnIndexOrThrow("kind"))),
        phone = getString(getColumnIndexOrThrow("phone")),
        email = getString(getColumnIndexOrThrow("email")),
        nationalId = getString(getColumnIndexOrThrow("national_id")),
        address = getString(getColumnIndexOrThrow("address")),
        notes = getString(getColumnIndexOrThrow("notes")),
        isActive = getInt(getColumnIndexOrThrow("is_active")) == 1
    )

    override fun saveAccount(account: Account) {
        val values = ContentValues().apply {
            put("id", account.id)
            put("code", account.code)
            put("name", account.name)
            put("type", account.type.name)
            put("parent_id", account.parentId)
            put("is_active", if (account.isActive) 1 else 0)
            put("is_control", if (account.isControlAccount) 1 else 0)
        }
        val db = writableDatabase
        if (findAccount(account.id) == null) {
            db.insertOrThrow("accounts", null, values)
        } else {
            val changed = db.update("accounts", values, "id=?", arrayOf(account.id))
            check(changed == 1) { "Account update did not affect exactly one row." }
        }
    }

    override fun findAccount(id: String): Account? =
        readableDatabase.query("accounts", null, "id=?", arrayOf(id), null, null, null)
            .use { if (it.moveToFirst()) it.toAccount() else null }

    override fun findAccountByCode(code: String): Account? =
        readableDatabase.query("accounts", null, "code=?", arrayOf(code), null, null, null)
            .use { if (it.moveToFirst()) it.toAccount() else null }

    override fun accounts(): List<Account> {
        val result = mutableListOf<Account>()
        readableDatabase.query("accounts", null, null, null, null, null, "code ASC")
            .use { cursor -> while (cursor.moveToNext()) result += cursor.toAccount() }
        return result
    }

    override fun findEntry(id: String): JournalEntry? =
        readableDatabase.query("journal_entries", null, "id=?", arrayOf(id), null, null, null)
            .use { if (it.moveToFirst()) it.toJournalEntry(readableDatabase) else null }

    override fun findEntryByNumber(number: String): JournalEntry? =
        readableDatabase.query("journal_entries", null, "number=?", arrayOf(number), null, null, null)
            .use { if (it.moveToFirst()) it.toJournalEntry(readableDatabase) else null }

    override fun saveDraft(entry: JournalEntry) {
        require(entry.status == JournalStatus.DRAFT)
        val db = writableDatabase
        db.beginTransaction()
        try {
            insertEntryHeader(db, entry)
            insertLines(db, entry)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun post(entry: JournalEntry) {
        require(entry.status == JournalStatus.POSTED)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("status", JournalStatus.POSTED.name)
                put("posted_at", entry.postedAtEpochMillis)
                put("posted_by", entry.postedBy)
            }
            val changed = db.update("journal_entries", values, "id=? AND status=?",
                arrayOf(entry.id, JournalStatus.DRAFT.name))
            check(changed == 1) { "Only an existing draft can be posted." }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun saveReversal(reversal: JournalEntry, originalReversed: JournalEntry) {
        require(reversal.status == JournalStatus.POSTED)
        require(originalReversed.status == JournalStatus.REVERSED)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply { put("status", JournalStatus.REVERSED.name) }
            val changed = db.update("journal_entries", values, "id=? AND status=?",
                arrayOf(originalReversed.id, JournalStatus.POSTED.name))
            check(changed == 1) { "Original entry is not in POSTED state." }
            insertEntryHeader(db, reversal)
            insertLines(db, reversal)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun entries(): List<JournalEntry> {
        val result = mutableListOf<JournalEntry>()
        readableDatabase.query("journal_entries", null, null, null, null, null, "effective_date DESC, number DESC")
            .use { cursor ->
                while (cursor.moveToNext()) result += cursor.toJournalEntry(readableDatabase)
            }
        return result
    }

    private fun insertEntryHeader(db: SQLiteDatabase, entry: JournalEntry) {
        val values = ContentValues().apply {
            put("id", entry.id)
            put("number", entry.number)
            put("effective_date", entry.effectiveDateEpochDay)
            put("description", entry.description)
            put("status", entry.status.name)
            put("created_at", entry.createdAtEpochMillis)
            put("posted_at", entry.postedAtEpochMillis)
            put("created_by", entry.createdBy)
            put("posted_by", entry.postedBy)
            put("reverses_entry_id", entry.reversesEntryId)
        }
        db.insertOrThrow("journal_entries", null, values)
    }

    private fun insertLines(db: SQLiteDatabase, entry: JournalEntry) {
        entry.lines.forEachIndexed { index, line ->
            val values = ContentValues().apply {
                put("entry_id", entry.id)
                put("line_no", index + 1)
                put("account_id", line.accountId)
                put("debit_amount", line.debit.amount)
                put("credit_amount", line.credit.amount)
                put("currency", line.debit.currency)
                put("money_unit", line.debit.unit.name)
                put("description", line.description)
            }
            db.insertOrThrow("journal_lines", null, values)
        }
    }

    private fun Cursor.toAccount() = Account(
        id = getString(getColumnIndexOrThrow("id")),
        code = getString(getColumnIndexOrThrow("code")),
        name = getString(getColumnIndexOrThrow("name")),
        type = AccountType.valueOf(getString(getColumnIndexOrThrow("type"))),
        parentId = getString(getColumnIndexOrThrow("parent_id")),
        isActive = getInt(getColumnIndexOrThrow("is_active")) == 1,
        isControlAccount = getInt(getColumnIndexOrThrow("is_control")) == 1
    )

    private fun Cursor.toJournalEntry(db: SQLiteDatabase): JournalEntry {
        val id = getString(getColumnIndexOrThrow("id"))
        val lines = mutableListOf<JournalLine>()
        db.query("journal_lines", null, "entry_id=?", arrayOf(id), null, null, "line_no ASC").use { lineCursor ->
            while (lineCursor.moveToNext()) {
                val currency = lineCursor.getString(lineCursor.getColumnIndexOrThrow("currency"))
                val unit = MoneyUnit.valueOf(lineCursor.getString(lineCursor.getColumnIndexOrThrow("money_unit")))
                lines += JournalLine(
                    accountId = lineCursor.getString(lineCursor.getColumnIndexOrThrow("account_id")),
                    debit = Money(lineCursor.getLong(lineCursor.getColumnIndexOrThrow("debit_amount")), currency, unit),
                    credit = Money(lineCursor.getLong(lineCursor.getColumnIndexOrThrow("credit_amount")), currency, unit),
                    description = lineCursor.getString(lineCursor.getColumnIndexOrThrow("description"))
                )
            }
        }
        val postedAtIndex = getColumnIndexOrThrow("posted_at")
        val postedByIndex = getColumnIndexOrThrow("posted_by")
        val reversalIndex = getColumnIndexOrThrow("reverses_entry_id")
        return JournalEntry(
            id = id,
            number = getString(getColumnIndexOrThrow("number")),
            effectiveDateEpochDay = getLong(getColumnIndexOrThrow("effective_date")),
            description = getString(getColumnIndexOrThrow("description")),
            status = JournalStatus.valueOf(getString(getColumnIndexOrThrow("status"))),
            lines = lines,
            createdAtEpochMillis = getLong(getColumnIndexOrThrow("created_at")),
            postedAtEpochMillis = if (isNull(postedAtIndex)) null else getLong(postedAtIndex),
            createdBy = getString(getColumnIndexOrThrow("created_by")),
            postedBy = if (isNull(postedByIndex)) null else getString(postedByIndex),
            reversesEntryId = if (isNull(reversalIndex)) null else getString(reversalIndex)
        )
    }

    companion object {
        private const val DATABASE_NAME = "dina_accounting.db"
        private const val DATABASE_VERSION = 3
    }
}
