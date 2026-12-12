package com.samanramezani.dina.agent

import com.samanramezani.dina.accounting.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * Real AI tool gateway. It uses the same AccountingWorkspace instance and domain
 * services as the manual UI. High-impact actions are returned for human approval.
 */
class AccountingAgentTools(private val workspace: AccountingWorkspace) : AgentToolExecutor {
    private val legacyInvoiceTools = SimulatedAccountingTools()

    override fun currentInvoiceStatus(): String? = legacyInvoiceTools.currentInvoiceStatus()
    override fun currentInvoiceSnapshot(): JSONObject? = legacyInvoiceTools.currentInvoiceSnapshot()

    override fun execute(step: PlannedStep): ToolResult = try {
        when (step.tool) {
            "find_customer" -> findBusinessPartner(step.arguments, BusinessPartnerKind.CUSTOMER)
            "find_supplier" -> findBusinessPartner(step.arguments, BusinessPartnerKind.SUPPLIER)
            "list_business_partners" -> listBusinessPartners()
            "create_business_partner" -> createBusinessPartner(step.arguments)
            "set_business_partner_status" -> setBusinessPartnerStatus(step.arguments)
            "list_accounts" -> listAccounts()
            "list_journals" -> listJournals()
            "set_account_status" -> setAccountStatus(step.arguments)
            "create_account" -> createAccount(step.arguments)
            "create_journal_draft" -> createJournalDraft(step.arguments)
            "create_multi_line_journal_draft" -> createMultiLineJournalDraft(step.arguments)
            "post_journal" -> {
                val entryId = step.arguments.optString("entry_id")
                val entry = workspace.entries().firstOrNull { it.id == entryId }
                when {
                    entry == null -> ToolResult(false, "سند با شناسه درخواستی پیدا نشد.")
                    entry.status != JournalStatus.DRAFT ->
                        ToolResult(false, "فقط سند پیش‌نویس قابل ارسال برای تأیید ثبت قطعی است؛ وضعیت فعلی=${entry.status}.")
                    else -> ToolResult(
                        true,
                        "درخواست ثبت قطعی پذیرفته شد اما سند هنوز پیش‌نویس است؛ تأیید انسانی در صفحه اسناد لازم است.",
                        JSONObject().put("approval_required", true).put("entry_id", entry.id)
                            .put("journal_number", entry.number).put("status", "DRAFT")
                    )
                }
            }
            "trial_balance" -> trialBalance()
            "general_ledger" -> generalLedger(step.arguments)
            "create_fiscal_year" -> createFiscalYear(step.arguments)
            "create_period" -> createPeriod(step.arguments)
            "close_period", "reopen_period" -> periodApproval(step.tool, step.arguments)
            "close_fiscal_year", "reopen_fiscal_year" -> fiscalYearApproval(step.tool, step.arguments)
            "find_product", "calculate_total", "create_invoice", "confirm_invoice", "send_invoice" ->
                ToolResult(false, "ماژول کالا و فاکتور هنوز به دفترکل واقعی متصل نشده است؛ این ابزارها فقط در حالت آزمایشی مستقل قابل استفاده‌اند.")
            else -> ToolResult(false, "ابزار حسابداری ناشناخته است: ${step.tool}")
        }
    } catch (t: Throwable) {
        ToolResult(false, "خطای اجرای ابزار حسابداری: ${t.message ?: "unknown"}")
    }

    private fun findBusinessPartner(args: JSONObject, expected: BusinessPartnerKind): ToolResult {
        val name = args.optString("name").trim()
        if (name.isBlank()) return ToolResult(false, "نام طرف حساب الزامی است.")
        val partner = workspace.businessPartners().firstOrNull {
            it.name.equals(name, ignoreCase = true) && (it.kind == expected || it.kind == BusinessPartnerKind.BOTH)
        } ?: return ToolResult(false, "طرف حساب با نام دقیق «$name» پیدا نشد.")
        return ToolResult(true, "طرف حساب واقعی پیدا شد.",
            JSONObject().put("partner_id", partner.id).put("partner_code", partner.code)
                .put("name", partner.name).put("kind", partner.kind.name)
                .put("phone", partner.phone).put("active", partner.isActive))
    }

    private fun listBusinessPartners(): ToolResult {
        val rows = JSONArray()
        workspace.businessPartners().forEach { p ->
            rows.put(JSONObject().put("partner_id", p.id).put("code", p.code).put("name", p.name)
                .put("kind", p.kind.name).put("phone", p.phone).put("email", p.email).put("active", p.isActive))
        }
        return ToolResult(true, "فهرست طرف‌حساب‌های واقعی دریافت شد؛ تعداد=${rows.length()}.",
            JSONObject().put("business_partners", rows))
    }

    private fun createBusinessPartner(args: JSONObject): ToolResult {
        val kind = runCatching { BusinessPartnerKind.valueOf(args.optString("kind").uppercase()) }.getOrNull()
            ?: return ToolResult(false, "نوع طرف حساب باید CUSTOMER، SUPPLIER یا BOTH باشد.")
        return when (val result = workspace.createBusinessPartner(args.optString("name"), kind,
            args.optString("phone"), args.optString("email"), args.optString("national_id"),
            args.optString("address"), args.optString("notes"))) {
            is LedgerResult.Success -> ToolResult(true, "طرف حساب واقعی ایجاد شد: ${result.value.name}.",
                JSONObject().put("partner_id", result.value.id).put("code", result.value.code)
                    .put("name", result.value.name).put("kind", result.value.kind.name))
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }
    }

    private fun setBusinessPartnerStatus(args: JSONObject): ToolResult {
        val partner = workspace.businessPartners().firstOrNull { it.code == args.optString("partner_code") }
            ?: return ToolResult(false, "طرف حساب با کد درخواستی پیدا نشد.")
        val active = args.optString("active").toBooleanStrictOrNull()
            ?: return ToolResult(false, "پارامتر active باید true یا false باشد.")
        return when (val result = workspace.setBusinessPartnerActive(partner.id, active)) {
            is LedgerResult.Success -> ToolResult(true, "وضعیت طرف حساب تغییر کرد.",
                JSONObject().put("partner_code", partner.code).put("active", result.value.isActive))
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }
    }

    private fun listJournals(): ToolResult {
        val array = JSONArray()
        workspace.entries().forEach { entry ->
            array.put(JSONObject().put("entry_id", entry.id).put("number", entry.number)
                .put("date_epoch_day", entry.effectiveDateEpochDay).put("description", entry.description)
                .put("status", entry.status.name).put("line_count", entry.lines.size))
        }
        return ToolResult(true, "فهرست اسناد واقعی دریافت شد؛ تعداد=${array.length()}.",
            JSONObject().put("journal_entries", array))
    }

    private fun setAccountStatus(args: JSONObject): ToolResult {
        val account = workspace.accounts().firstOrNull { it.code == args.optString("account_code") }
            ?: return ToolResult(false, "حساب موردنظر پیدا نشد.")
        val activeText = args.optString("active").lowercase()
        if (activeText != "true" && activeText != "false") return ToolResult(false, "پارامتر active باید true یا false باشد.")
        return when (val result = workspace.setAccountActive(account.id, activeText == "true")) {
            is LedgerResult.Success -> ToolResult(true, "وضعیت حساب ${account.code} تغییر کرد.",
                JSONObject().put("account_code", account.code).put("active", result.value.isActive))
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }
    }

    private fun fiscalYearApproval(action: String, args: JSONObject): ToolResult {
        val year = workspace.fiscalYears().firstOrNull { it.name == args.optString("fiscal_year_name") }
            ?: return ToolResult(false, "سال مالی موردنظر پیدا نشد.")
        return ToolResult(true, "درخواست تغییر وضعیت سال مالی دریافت شد؛ برای اعمال نهایی آن را در صفحه سال مالی تأیید کنید.",
            JSONObject().put("approval_required", true).put("requested_action", action)
                .put("fiscal_year_id", year.id).put("fiscal_year_name", year.name)
                .put("current_status", year.status.name))
    }

    private fun periodApproval(action: String, args: JSONObject): ToolResult {
        val year = workspace.fiscalYears().firstOrNull { it.name == args.optString("fiscal_year_name") }
            ?: return ToolResult(false, "سال مالی موردنظر پیدا نشد.")
        val period = workspace.calendar.periods(year.id).firstOrNull { it.name == args.optString("period_name") }
            ?: return ToolResult(false, "دوره موردنظر در سال مالی انتخاب‌شده پیدا نشد.")
        return ToolResult(true, "درخواست تغییر وضعیت دوره دریافت شد؛ برای اعمال نهایی آن را در صفحه سال مالی تأیید کنید.",
            JSONObject().put("approval_required", true).put("requested_action", action)
                .put("period_id", period.id).put("period_name", period.name)
                .put("current_status", period.status.name))
    }

    private fun listAccounts(): ToolResult {
        val array = JSONArray()
        workspace.accounts().forEach { a ->
            array.put(JSONObject().put("id", a.id).put("code", a.code).put("name", a.name)
                .put("type", a.type.name).put("parent_id", a.parentId ?: JSONObject.NULL)
                .put("active", a.isActive))
        }
        return ToolResult(true, "فهرست واقعی حساب‌ها دریافت شد؛ تعداد=${array.length()}.", JSONObject().put("accounts", array))
    }

    private fun createAccount(args: JSONObject): ToolResult {
        val type = runCatching { AccountType.valueOf(args.optString("type").uppercase()) }.getOrNull()
            ?: return ToolResult(false, "نوع حساب باید یکی از ASSET, LIABILITY, EQUITY, REVENUE, EXPENSE باشد.")
        val parentCode = args.optString("parent_code").takeIf { it.isNotBlank() }
        val parent = parentCode?.let { code -> workspace.accounts().firstOrNull { it.code == code } }
        if (parentCode != null && parent == null) return ToolResult(false, "حساب والد با کد $parentCode پیدا نشد.")
        return when (val result = workspace.createAccount(args.optString("code"), args.optString("name"), type, parent?.id)) {
            is LedgerResult.Success -> ToolResult(true, "حساب واقعی ایجاد شد: ${result.value.code} — ${result.value.name}.",
                JSONObject().put("account_id", result.value.id).put("code", result.value.code).put("type", result.value.type.name))
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }
    }

    private fun createJournalDraft(args: JSONObject): ToolResult {
        val accounts = workspace.accounts()
        val debit = accounts.firstOrNull { it.code == args.optString("debit_account_code") }
            ?: return ToolResult(false, "حساب بدهکار پیدا نشد.")
        val credit = accounts.firstOrNull { it.code == args.optString("credit_account_code") }
            ?: return ToolResult(false, "حساب بستانکار پیدا نشد.")
        val amount = args.optLong("amount_toman", 0L)
        return when (val result = workspace.createJournalDraft(args.optString("date_iso"),
            args.optString("description"), debit.id, credit.id, amount)) {
            is LedgerResult.Success -> ToolResult(true, "پیش‌نویس سند واقعی ایجاد شد؛ برای ثبت قطعی به تأیید کاربر نیاز دارد.",
                JSONObject().put("entry_id", result.value.id).put("number", result.value.number)
                    .put("status", result.value.status.name).put("amount_toman", amount))
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }
    }

    private fun createMultiLineJournalDraft(args: JSONObject): ToolResult {
        val rawLines = runCatching { JSONArray(args.optString("lines_json")) }.getOrNull()
            ?: return ToolResult(false, "lines_json باید یک آرایه JSON معتبر باشد.")
        if (rawLines.length() < 2) return ToolResult(false, "سند چندردیفه حداقل به دو ردیف نیاز دارد.")
        val accounts = workspace.accounts().associateBy { it.code }
        val lines = mutableListOf<JournalLine>()
        for (index in 0 until rawLines.length()) {
            val row = rawLines.optJSONObject(index)
                ?: return ToolResult(false, "ردیف ${index + 1} ساختار معتبری ندارد.")
            val accountCode = row.optString("account_code")
            val account = accounts[accountCode]
                ?: return ToolResult(false, "حساب با کد $accountCode پیدا نشد.")
            if (!account.isActive) return ToolResult(false, "حساب $accountCode غیرفعال است.")
            val amount = row.optLong("amount_toman", 0L)
            if (amount <= 0L) return ToolResult(false, "مبلغ ردیف ${index + 1} باید بیشتر از صفر باشد.")
            val side = row.optString("side").uppercase()
            val value = Money(amount, unit = MoneyUnit.TOMAN)
            val zero = Money(0L, unit = MoneyUnit.TOMAN)
            when (side) {
                "DEBIT" -> lines += JournalLine(account.id, value, zero, args.optString("description"))
                "CREDIT" -> lines += JournalLine(account.id, zero, value, args.optString("description"))
                else -> return ToolResult(false, "سمت ردیف ${index + 1} باید DEBIT یا CREDIT باشد.")
            }
        }
        return when (val result = workspace.createJournalDraftLines(
            args.optString("date_iso"), args.optString("description"), lines
        )) {
            is LedgerResult.Success -> {
                val totals = workspace.ledger.totals(lines)
                val total = (totals as? LedgerResult.Success)?.value
                ToolResult(true, "پیش‌نویس سند چندردیفه ایجاد شد؛ ثبت قطعی نیازمند تأیید کاربر است.",
                    JSONObject().put("entry_id", result.value.id).put("number", result.value.number)
                        .put("status", result.value.status.name).put("line_count", lines.size)
                        .put("total_debit_toman", total?.debit?.amount ?: 0L)
                        .put("total_credit_toman", total?.credit?.amount ?: 0L))
            }
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }
    }

    private fun trialBalance(): ToolResult = when (val result = workspace.trialBalance()) {
        is LedgerResult.Success -> {
            val rows = JSONArray()
            result.value.rows.forEach { row ->
                rows.put(JSONObject().put("account_code", row.account.code).put("account_name", row.account.name)
                    .put("debit", row.debitBalance.amount).put("credit", row.creditBalance.amount)
                    .put("unit", row.unit.name).put("currency", row.currency))
            }
            ToolResult(true, "تراز آزمایشی واقعی تهیه شد؛ متوازن=${result.value.isBalanced}.",
                JSONObject().put("rows", rows).put("total_debits", result.value.totalDebits.amount)
                    .put("total_credits", result.value.totalCredits.amount).put("balanced", result.value.isBalanced))
        }
        is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
    }

    private fun generalLedger(args: JSONObject): ToolResult {
        val account = workspace.accounts().firstOrNull { it.code == args.optString("account_code") }
            ?: return ToolResult(false, "حساب موردنظر پیدا نشد.")
        return when (val result = workspace.generalLedger(account.id,
            args.optString("from_date_iso").takeIf { it.isNotBlank() },
            args.optString("through_date_iso").takeIf { it.isNotBlank() })) {
            is LedgerResult.Success -> {
                val rows = JSONArray()
                result.value.rows.forEach { row ->
                    rows.put(JSONObject().put("journal_number", row.journalNumber)
                        .put("date_epoch_day", row.dateEpochDay).put("description", row.description)
                        .put("debit", row.debit.amount).put("credit", row.credit.amount)
                        .put("running_balance", row.runningBalance.amount.amount)
                        .put("balance_side", row.runningBalance.side.name))
                }
                ToolResult(true, "دفتر کل واقعی حساب ${account.code} دریافت شد.",
                    JSONObject().put("account_code", account.code).put("opening_balance", result.value.openingBalance.amount.amount)
                        .put("rows", rows).put("closing_balance", result.value.closingBalance.amount.amount)
                        .put("closing_side", result.value.closingBalance.side.name))
            }
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }
    }

    private fun createFiscalYear(args: JSONObject): ToolResult =
        when (val result = workspace.createFiscalYear(args.optString("name"),
            args.optString("start_date_iso"), args.optString("end_date_iso"))) {
            is LedgerResult.Success -> ToolResult(true, "سال مالی ایجاد شد.",
                JSONObject().put("fiscal_year_id", result.value.id).put("name", result.value.name))
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }

    private fun createPeriod(args: JSONObject): ToolResult {
        val year = workspace.fiscalYears().firstOrNull { it.name == args.optString("fiscal_year_name") }
            ?: return ToolResult(false, "سال مالی موردنظر پیدا نشد.")
        return when (val result = workspace.createPeriod(year.id, args.optString("name"),
            args.optString("start_date_iso"), args.optString("end_date_iso"))) {
            is LedgerResult.Success -> ToolResult(true, "دوره حسابداری ایجاد شد.",
                JSONObject().put("period_id", result.value.id).put("name", result.value.name))
            is LedgerResult.Failure -> ToolResult(false, "${result.code}: ${result.message}")
        }
    }
}
