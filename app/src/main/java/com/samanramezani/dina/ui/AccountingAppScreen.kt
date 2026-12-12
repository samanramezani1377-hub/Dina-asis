package com.samanramezani.dina.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.samanramezani.dina.accounting.*
import com.samanramezani.dina.agent.AccountingAgentTools
import com.samanramezani.dina.agent.AgentLogStore
import com.samanramezani.dina.agent.DinaAgentEngine
import java.time.LocalDate

private data class JournalLineDraftInput(
    val accountCode: String = "",
    val side: String = "DEBIT",
    val amount: String = ""
)

private enum class AccountingPage(val title: String) {
    HOME("داشبورد"), ACCOUNTS("حساب‌ها"), PARTNERS("طرف‌حساب‌ها"), JOURNALS("اسناد"), REPORTS("گزارش‌ها"),
    PERIODS("سال مالی"), AI("دستیار هوشمند")
}

@Composable
fun AccountingAppScreen(context: Context) {
    val workspace = remember { AccountingWorkspace(context) }
    val agentLogs = remember { AgentLogStore() }
    val agentEngine = remember { DinaAgentEngine(agentLogs, { AccountingAgentTools(workspace) }) }
    var page by remember { mutableStateOf(AccountingPage.HOME) }
    var revision by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf("اطلاعات حسابداری روی همین دستگاه ذخیره می‌شود.") }
    val accounts = remember(revision) { workspace.accounts() }
    val partners = remember(revision) { workspace.businessPartners() }
    val entries = remember(revision) { workspace.entries() }
    val years = remember(revision) { workspace.fiscalYears() }

    DisposableEffect(workspace) { onDispose { workspace.close() } }

    if (page == AccountingPage.AI) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { page = AccountingPage.HOME }) { Text("بازگشت به حسابداری") }
            DinaAgentScreen(context, logsOverride = agentLogs, engineOverride = agentEngine)
        }
        return
    }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text("دینا | نرم‌افزار حسابداری", style = MaterialTheme.typography.h5)
        Text("حسابداری دوطرفه • ذخیره‌سازی محلی SQLite", style = MaterialTheme.typography.caption)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(AccountingPage.HOME, AccountingPage.ACCOUNTS, AccountingPage.PARTNERS).forEach {
                Button(onClick = { page = it }, modifier = Modifier.weight(1f)) { Text(it.title) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(AccountingPage.JOURNALS, AccountingPage.REPORTS, AccountingPage.AI).forEach {
                Button(onClick = { page = it }, modifier = Modifier.weight(1f)) { Text(it.title) }
            }
        }
        Text(notice, color = MaterialTheme.colors.primary, style = MaterialTheme.typography.caption)
        Divider(Modifier.padding(vertical = 6.dp))
        when (page) {
            AccountingPage.HOME -> HomePage(accounts, partners, entries, years, onNavigate = { page = it },
                onSeed = {
                    val defaults = listOf(
                        Triple("1000", "صندوق", AccountType.ASSET),
                        Triple("1100", "بانک", AccountType.ASSET),
                        Triple("2000", "حساب‌های پرداختنی", AccountType.LIABILITY),
                        Triple("3000", "سرمایه", AccountType.EQUITY),
                        Triple("4000", "درآمد فروش", AccountType.REVENUE),
                        Triple("5000", "هزینه عمومی", AccountType.EXPENSE)
                    )
                    defaults.forEach { (code, name, type) -> workspace.createAccount(code, name, type) }
                    notice = "کدینگ پایه ایجاد شد؛ می‌توانید حساب‌ها را تغییر دهید یا حساب جدید اضافه کنید."
                    revision++
                })
            AccountingPage.ACCOUNTS -> AccountsPage(accounts, onCreate = { code, name, type ->
                val result = runCatching { workspace.createAccount(code, name, AccountType.valueOf(type)) }
                    .getOrElse { LedgerResult.Failure("INVALID_ACCOUNT_TYPE", "نوع حساب نامعتبر است.") }
                notice = result.message()
                if (result is LedgerResult.Success) revision++
            }, onActive = { id, active ->
                notice = workspace.setAccountActive(id, active).message()
                revision++
            })
            AccountingPage.PARTNERS -> BusinessPartnersPage(partners,
                onCreate = { name, kind, phone, email, address ->
                    val parsedKind = runCatching { BusinessPartnerKind.valueOf(kind) }.getOrNull()
                    notice = if (parsedKind == null) "نوع طرف حساب نامعتبر است." else
                        workspace.createBusinessPartner(name, parsedKind, phone, email, address = address).message()
                    revision++
                },
                onActive = { id, active ->
                    notice = workspace.setBusinessPartnerActive(id, active).message()
                    revision++
                })
            AccountingPage.JOURNALS -> JournalsPage(accounts, entries,
                onCreate = { date, description, rows ->
                    val lines = rows.mapNotNull { row ->
                        val account = accounts.firstOrNull { it.code == row.accountCode && it.isActive }
                        val amount = row.amount.toLongOrNull()
                        if (account == null || amount == null || amount <= 0L) null else {
                            val value = Money(amount, unit = MoneyUnit.TOMAN)
                            val zero = Money(0L, unit = MoneyUnit.TOMAN)
                            if (row.side == "DEBIT") JournalLine(account.id, value, zero, description)
                            else JournalLine(account.id, zero, value, description)
                        }
                    }
                    if (lines.size != rows.size) {
                        notice = "هر ردیف باید کد حساب فعال و مبلغ معتبر داشته باشد."
                    } else {
                        notice = workspace.createJournalDraftLines(date, description, lines).message()
                        revision++
                    }
                },
                onPost = { id -> notice = workspace.postDraft(id).message(); revision++ },
                onReverse = { id, date -> notice = workspace.reverseEntry(id, date).message(); revision++ })
            AccountingPage.REPORTS -> ReportsPage(accounts, workspace, revision, onRefresh = { revision++ })
            AccountingPage.PERIODS -> PeriodsPage(years, workspace, revision,
                onResult = { notice = it; revision++ })
            AccountingPage.AI -> Unit
        }
    }
}

@Composable
private fun HomePage(
    accounts: List<Account>, partners: List<BusinessPartner>, entries: List<JournalEntry>, years: List<FiscalYear>,
    onNavigate: (AccountingPage) -> Unit, onSeed: () -> Unit
) {
    val drafts = entries.count { it.status == JournalStatus.DRAFT }
    val posted = entries.count { it.status == JournalStatus.POSTED || it.status == JournalStatus.REVERSED }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("نمای کلی", style = MaterialTheme.typography.h6)
        Text("تعداد حساب‌ها: ${accounts.size}")
        Text("تعداد مشتریان و تأمین‌کنندگان: ${partners.size}")
        Text("اسناد پیش‌نویس: $drafts")
        Text("اسناد ثبت‌شده / برگشتی: $posted")
        Text("سال‌های مالی: ${years.size}")
        if (accounts.isEmpty()) {
            Text("برای شروع می‌توانید کدینگ پایه را ایجاد کنید یا حساب‌ها را دستی بسازید.")
            Button(onClick = onSeed) { Text("ایجاد کدینگ پایه") }
        }
        Button(onClick = { onNavigate(AccountingPage.ACCOUNTS) }) { Text("مدیریت کدینگ حساب‌ها") }
        Button(onClick = { onNavigate(AccountingPage.PARTNERS) }) { Text("مدیریت مشتریان و تأمین‌کنندگان") }
        Button(onClick = { onNavigate(AccountingPage.JOURNALS) }) { Text("ثبت سند حسابداری") }
        Button(onClick = { onNavigate(AccountingPage.AI) }) { Text("انجام عملیات با دستیار هوشمند") }
    }
}

@Composable
private fun BusinessPartnersPage(
    partners: List<BusinessPartner>,
    onCreate: (String, String, String, String, String) -> Unit,
    onActive: (String, Boolean) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("CUSTOMER") }
    var phone by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Text("ثبت مشتری یا تأمین‌کننده", style = MaterialTheme.typography.h6)
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("نام شخص یا شرکت") })
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("CUSTOMER" to "مشتری", "SUPPLIER" to "تأمین‌کننده", "BOTH" to "هر دو").forEach { (value, label) ->
                Button(onClick = { kind = value }, enabled = kind != value) { Text(label) }
            }
        }
        OutlinedTextField(phone, { phone = it }, Modifier.fillMaxWidth(), label = { Text("تلفن") })
        OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(), label = { Text("ایمیل") })
        OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), label = { Text("نشانی") })
        Button(onClick = {
            onCreate(name.trim(), kind, phone.trim(), email.trim(), address.trim())
            name = ""; phone = ""; email = ""; address = ""
        }, enabled = name.isNotBlank()) { Text("ذخیره طرف حساب") }
        Divider(Modifier.padding(vertical = 8.dp))
        Text("فهرست طرف‌حساب‌ها (${partners.size})", style = MaterialTheme.typography.subtitle1)
        LazyColumn(Modifier.weight(1f)) {
            items(partners, key = { it.id }) { partner ->
                Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    Text("${partner.name} • ${partner.code}", style = MaterialTheme.typography.subtitle1)
                    Text("${partner.kind} | ${if (partner.isActive) "فعال" else "غیرفعال"}",
                        style = MaterialTheme.typography.caption)
                    if (partner.phone.isNotBlank()) Text(partner.phone)
                    if (partner.email.isNotBlank()) Text(partner.email)
                    TextButton(onClick = { onActive(partner.id, !partner.isActive) }) {
                        Text(if (partner.isActive) "غیرفعال‌سازی" else "فعال‌سازی")
                    }
                    Divider()
                }
            }
        }
    }
}

@Composable
private fun AccountsPage(
    accounts: List<Account>, onCreate: (String, String, String) -> Unit,
    onActive: (String, Boolean) -> Unit
) {
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("ASSET") }
    Column(Modifier.fillMaxSize()) {
        Text("افزودن حساب", style = MaterialTheme.typography.h6)
        OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), label = { Text("کد حساب") })
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("نام حساب") })
        OutlinedTextField(type, { type = it.uppercase() }, Modifier.fillMaxWidth(),
            label = { Text("نوع: ASSET / LIABILITY / EQUITY / REVENUE / EXPENSE") })
        Button(onClick = { onCreate(code, name, type); code = ""; name = "" },
            enabled = code.isNotBlank() && name.isNotBlank()) { Text("ذخیره حساب") }
        Divider(Modifier.padding(vertical = 8.dp))
        Text("کدینگ حساب‌ها (${accounts.size})", style = MaterialTheme.typography.subtitle1)
        LazyColumn(Modifier.weight(1f)) {
            items(accounts, key = { it.id }) { a ->
                Column(Modifier.fillMaxWidth()) {
                    Text("${a.code} — ${a.name}", style = MaterialTheme.typography.subtitle1)
                    Text("${a.type} | ${if (a.isActive) "فعال" else "غیرفعال"}",
                        style = MaterialTheme.typography.caption)
                    TextButton(onClick = { onActive(a.id, !a.isActive) }) {
                        Text(if (a.isActive) "غیرفعال‌سازی حساب" else "فعال‌سازی حساب")
                    }
                    Divider()
                }
            }
        }
    }
}

@Composable
private fun JournalsPage(
    accounts: List<Account>, entries: List<JournalEntry>,
    onCreate: (String, String, List<JournalLineDraftInput>) -> Unit,
    onPost: (String) -> Unit, onReverse: (String, String) -> Unit
) {
    var date by remember { mutableStateOf(LocalDate.now().toString()) }
    var description by remember { mutableStateOf("") }
    var reversalDate by remember { mutableStateOf(LocalDate.now().toString()) }
    val lines = remember { mutableStateListOf(JournalLineDraftInput(), JournalLineDraftInput(side = "CREDIT")) }
    val debitTotal = lines.filter { it.side == "DEBIT" }.fold(0L) { total, line ->
        runCatching { Math.addExact(total, line.amount.toLongOrNull() ?: 0L) }.getOrDefault(Long.MAX_VALUE)
    }
    val creditTotal = lines.filter { it.side == "CREDIT" }.fold(0L) { total, line ->
        runCatching { Math.addExact(total, line.amount.toLongOrNull() ?: 0L) }.getOrDefault(Long.MAX_VALUE)
    }
    val rowsValid = lines.size >= 2 && lines.all { row ->
        row.accountCode.isNotBlank() && accounts.any { it.code == row.accountCode && it.isActive } &&
            (row.amount.toLongOrNull() ?: 0L) > 0L
    }
    Column(Modifier.fillMaxSize()) {
        Text("ثبت سند چندردیفه", style = MaterialTheme.typography.h6)
        Text("تاریخ میلادی ISO (YYYY-MM-DD)؛ همه مبالغ به تومان")
        OutlinedTextField(date, { date = it }, Modifier.fillMaxWidth(), label = { Text("تاریخ سند") })
        OutlinedTextField(description, { description = it }, Modifier.fillMaxWidth(), label = { Text("شرح سند") })
        Text("ردیف‌های سند (${lines.size})", style = MaterialTheme.typography.subtitle1)
        LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 300.dp)) {
            items(lines.size) { index ->
                val row = lines[index]
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text("ردیف ${index + 1}")
                    OutlinedTextField(row.accountCode, { value -> lines[index] = row.copy(accountCode = value) },
                        Modifier.fillMaxWidth(), label = { Text("کد حساب فعال") })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            lines[index] = row.copy(side = if (row.side == "DEBIT") "CREDIT" else "DEBIT")
                        }) { Text(if (row.side == "DEBIT") "بدهکار" else "بستانکار") }
                        OutlinedTextField(row.amount, { value -> lines[index] = row.copy(amount = value.filter(Char::isDigit)) },
                            Modifier.weight(1f), label = { Text("مبلغ تومان") })
                        if (lines.size > 2) TextButton(onClick = { lines.removeAt(index) }) { Text("حذف") }
                    }
                }
                Divider()
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { lines.add(JournalLineDraftInput()) }) { Text("افزودن ردیف بدهکار") }
            OutlinedButton(onClick = { lines.add(JournalLineDraftInput(side = "CREDIT")) }) { Text("افزودن ردیف بستانکار") }
        }
        Text("جمع بدهکار: $debitTotal تومان")
        Text("جمع بستانکار: $creditTotal تومان")
        Text("اختلاف: ${kotlin.math.abs(debitTotal - creditTotal)} تومان",
            color = if (debitTotal == creditTotal && debitTotal > 0L) MaterialTheme.colors.primary else MaterialTheme.colors.error)
        Button(onClick = {
            onCreate(date, description, lines.toList())
            lines.clear()
            lines.add(JournalLineDraftInput())
            lines.add(JournalLineDraftInput(side = "CREDIT"))
        }, enabled = description.isNotBlank() && rowsValid && debitTotal > 0L && debitTotal == creditTotal) {
            Text("ذخیره پیش‌نویس سند متوازن")
        }
        Divider(Modifier.padding(vertical = 6.dp))
        Text("اسناد و وضعیت آن‌ها", style = MaterialTheme.typography.subtitle1)
        OutlinedTextField(reversalDate, { reversalDate = it }, Modifier.fillMaxWidth(), label = { Text("تاریخ برگشت سند") })
        LazyColumn(Modifier.weight(1f)) {
            items(entries, key = { it.id }) { entry ->
                Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    Text("${entry.number} | ${entry.description}")
                    Text("${entry.status} | تعداد ردیف: ${entry.lines.size} | تاریخ epoch: ${entry.effectiveDateEpochDay}",
                        style = MaterialTheme.typography.caption)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (entry.status == JournalStatus.DRAFT) Button(onClick = { onPost(entry.id) }) { Text("ثبت قطعی") }
                        if (entry.status == JournalStatus.POSTED) OutlinedButton(onClick = { onReverse(entry.id, reversalDate) }) { Text("برگشت سند") }
                    }
                    Divider()
                }
            }
        }
    }
}

@Composable
private fun ReportsPage(accounts: List<Account>, workspace: AccountingWorkspace, revision: Int, onRefresh: () -> Unit) {
    var accountCode by remember { mutableStateOf("") }
    var fromDate by remember { mutableStateOf("") }
    var throughDate by remember { mutableStateOf("") }
    var output by remember(revision) { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Text("تراز آزمایشی", style = MaterialTheme.typography.h6)
        Button(onClick = {
            output = when (val r = workspace.trialBalance()) {
                is LedgerResult.Success -> buildString {
                    append("جمع بدهکار: ${r.value.totalDebits.amount} ${r.value.totalDebits.unit}\n")
                    append("جمع بستانکار: ${r.value.totalCredits.amount} ${r.value.totalCredits.unit}\n")
                    append("وضعیت تراز: ${if (r.value.isBalanced) "متوازن" else "نامتوازن"}\n")
                    r.value.rows.forEach { append("${it.account.code} ${it.account.name}: بدهکار ${it.debitBalance.amount} / بستانکار ${it.creditBalance.amount}\n") }
                }
                is LedgerResult.Failure -> "${r.code}: ${r.message}"
            }
        }) { Text("تهیه تراز آزمایشی") }
        Divider(Modifier.padding(vertical = 6.dp))
        Text("دفتر کل", style = MaterialTheme.typography.h6)
        OutlinedTextField(accountCode, { accountCode = it }, Modifier.fillMaxWidth(), label = { Text("کد حساب") })
        OutlinedTextField(fromDate, { fromDate = it }, Modifier.fillMaxWidth(), label = { Text("از تاریخ (اختیاری YYYY-MM-DD)") })
        OutlinedTextField(throughDate, { throughDate = it }, Modifier.fillMaxWidth(), label = { Text("تا تاریخ (اختیاری YYYY-MM-DD)") })
        Button(onClick = {
            val account = accounts.firstOrNull { it.code == accountCode }
            output = if (account == null) "کد حساب پیدا نشد." else when (val r = workspace.generalLedger(account.id, fromDate, throughDate)) {
                is LedgerResult.Success -> buildString {
                    append("مانده افتتاحیه: ${r.value.openingBalance.amount.amount} ${r.value.openingBalance.side}\n")
                    r.value.rows.forEach { append("${it.journalNumber} | ${it.description} | بدهکار ${it.debit.amount} | بستانکار ${it.credit.amount} | مانده ${it.runningBalance.amount.amount} ${it.runningBalance.side}\n") }
                    append("مانده نهایی: ${r.value.closingBalance.amount.amount} ${r.value.closingBalance.side}")
                }
                is LedgerResult.Failure -> "${r.code}: ${r.message}"
            }
        }, enabled = accountCode.isNotBlank()) { Text("نمایش دفتر کل") }
        TextButton(onClick = onRefresh) { Text("به‌روزرسانی داده‌ها") }
        Divider(Modifier.padding(vertical = 6.dp))
        LazyColumn(Modifier.weight(1f)) { item { Text(output) } }
    }
}

@Composable
private fun PeriodsPage(
    years: List<FiscalYear>, workspace: AccountingWorkspace, revision: Int, onResult: (String) -> Unit
) {
    var yearName by remember { mutableStateOf("") }
    var yearStart by remember { mutableStateOf("") }
    var yearEnd by remember { mutableStateOf("") }
    var selectedYearName by remember(revision) { mutableStateOf(years.firstOrNull()?.name.orEmpty()) }
    var periodName by remember { mutableStateOf("") }
    var periodStart by remember { mutableStateOf("") }
    var periodEnd by remember { mutableStateOf("") }
    val selectedYear = years.firstOrNull { it.name == selectedYearName }
    val periods = selectedYear?.let { workspace.calendar.periods(it.id) }.orEmpty()
    Column(Modifier.fillMaxSize()) {
        Text("ایجاد سال مالی", style = MaterialTheme.typography.h6)
        OutlinedTextField(yearName, { yearName = it }, Modifier.fillMaxWidth(), label = { Text("نام سال مالی") })
        OutlinedTextField(yearStart, { yearStart = it }, Modifier.fillMaxWidth(), label = { Text("شروع YYYY-MM-DD") })
        OutlinedTextField(yearEnd, { yearEnd = it }, Modifier.fillMaxWidth(), label = { Text("پایان YYYY-MM-DD") })
        Button(onClick = { onResult(workspace.createFiscalYear(yearName, yearStart, yearEnd).message()); yearName = "" },
            enabled = yearName.isNotBlank() && yearStart.isNotBlank() && yearEnd.isNotBlank()) { Text("ذخیره سال مالی") }
        Divider(Modifier.padding(vertical = 6.dp))
        Text("دوره‌های حسابداری", style = MaterialTheme.typography.h6)
        if (years.isNotEmpty()) {
            var expanded by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { expanded = true }) { Text(selectedYearName.ifBlank { "انتخاب سال مالی" }) }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    years.forEach { year -> DropdownMenuItem(onClick = { selectedYearName = year.name; expanded = false }) { Text(year.name) } }
                }
            }
        }
        selectedYear?.let { year ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (year.status == FiscalStatus.OPEN) {
                    OutlinedButton(onClick = { onResult(workspace.closeFiscalYear(year.id).message()) }) { Text("بستن سال مالی") }
                } else {
                    OutlinedButton(onClick = { onResult(workspace.reopenFiscalYear(year.id).message()) }) { Text("بازگشایی سال مالی") }
                }
            }
        }
        OutlinedTextField(periodName, { periodName = it }, Modifier.fillMaxWidth(), label = { Text("نام دوره") })
        OutlinedTextField(periodStart, { periodStart = it }, Modifier.fillMaxWidth(), label = { Text("شروع دوره YYYY-MM-DD") })
        OutlinedTextField(periodEnd, { periodEnd = it }, Modifier.fillMaxWidth(), label = { Text("پایان دوره YYYY-MM-DD") })
        Button(onClick = {
            selectedYear?.let { onResult(workspace.createPeriod(it.id, periodName, periodStart, periodEnd).message()) }
            periodName = ""
        }, enabled = selectedYear != null && periodName.isNotBlank() && periodStart.isNotBlank() && periodEnd.isNotBlank()) {
            Text("ایجاد دوره")
        }
        Divider(Modifier.padding(vertical = 6.dp))
        LazyColumn(Modifier.weight(1f)) {
            items(periods, key = { it.id }) { period ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(period.name)
                        Text("${period.status} | ${period.startEpochDay} تا ${period.endEpochDay}", style = MaterialTheme.typography.caption)
                    }
                    if (period.status == FiscalStatus.OPEN) {
                        TextButton(onClick = { onResult(workspace.closePeriod(period.id).message()) }) { Text("بستن") }
                    } else {
                        TextButton(onClick = { onResult(workspace.reopenPeriod(period.id).message()) }) { Text("بازگشایی") }
                    }
                }
                Divider()
            }
        }
    }
}

private fun <T> LedgerResult<T>.message(): String = when (this) {
    is LedgerResult.Success -> "عملیات با موفقیت انجام شد."
    is LedgerResult.Failure -> "${code}: ${message}"
}
