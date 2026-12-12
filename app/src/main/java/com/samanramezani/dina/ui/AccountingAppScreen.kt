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

private enum class AccountingPage(val title: String) {
    HOME("داشبورد"), ACCOUNTS("حساب‌ها"), JOURNALS("اسناد"), REPORTS("گزارش‌ها"),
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
            listOf(AccountingPage.HOME, AccountingPage.ACCOUNTS, AccountingPage.JOURNALS).forEach {
                Button(onClick = { page = it }, modifier = Modifier.weight(1f)) { Text(it.title) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(AccountingPage.REPORTS, AccountingPage.PERIODS, AccountingPage.AI).forEach {
                Button(onClick = { page = it }, modifier = Modifier.weight(1f)) { Text(it.title) }
            }
        }
        Text(notice, color = MaterialTheme.colors.primary, style = MaterialTheme.typography.caption)
        Divider(Modifier.padding(vertical = 6.dp))
        when (page) {
            AccountingPage.HOME -> HomePage(accounts, entries, years, onNavigate = { page = it },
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
            AccountingPage.JOURNALS -> JournalsPage(accounts, entries,
                onCreate = { date, description, debit, credit, amount ->
                    val debitAccount = accounts.firstOrNull { it.code == debit }
                    val creditAccount = accounts.firstOrNull { it.code == credit }
                    if (debitAccount == null || creditAccount == null) {
                        notice = "کد حساب بدهکار یا بستانکار پیدا نشد."
                    } else {
                        notice = workspace.createJournalDraft(date, description, debitAccount.id, creditAccount.id, amount).message()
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
    accounts: List<Account>, entries: List<JournalEntry>, years: List<FiscalYear>,
    onNavigate: (AccountingPage) -> Unit, onSeed: () -> Unit
) {
    val drafts = entries.count { it.status == JournalStatus.DRAFT }
    val posted = entries.count { it.status == JournalStatus.POSTED || it.status == JournalStatus.REVERSED }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("نمای کلی", style = MaterialTheme.typography.h6)
        Text("تعداد حساب‌ها: ${accounts.size}")
        Text("اسناد پیش‌نویس: $drafts")
        Text("اسناد ثبت‌شده / برگشتی: $posted")
        Text("سال‌های مالی: ${years.size}")
        if (accounts.isEmpty()) {
            Text("برای شروع می‌توانید کدینگ پایه را ایجاد کنید یا حساب‌ها را دستی بسازید.")
            Button(onClick = onSeed) { Text("ایجاد کدینگ پایه") }
        }
        Button(onClick = { onNavigate(AccountingPage.ACCOUNTS) }) { Text("مدیریت کدینگ حساب‌ها") }
        Button(onClick = { onNavigate(AccountingPage.JOURNALS) }) { Text("ثبت سند حسابداری") }
        Button(onClick = { onNavigate(AccountingPage.AI) }) { Text("انجام عملیات با دستیار هوشمند") }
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
                ListItem(text = { Text("${a.code} — ${a.name}") },
                    secondaryText = { Text("${a.type} | ${if (a.isActive) "فعال" else "غیرفعال"}") })
                Divider()
            }
        }
    }
}

@Composable
private fun JournalsPage(
    accounts: List<Account>, entries: List<JournalEntry>,
    onCreate: (String, String, String, String, Long) -> Unit,
    onPost: (String) -> Unit, onReverse: (String, String) -> Unit
) {
    var date by remember { mutableStateOf(LocalDate.now().toString()) }
    var description by remember { mutableStateOf("") }
    var debit by remember { mutableStateOf("") }
    var credit by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var reversalDate by remember { mutableStateOf(LocalDate.now().toString()) }
    Column(Modifier.fillMaxSize()) {
        Text("ثبت سند دوطرفه", style = MaterialTheme.typography.h6)
        Text("تاریخ میلادی ISO (YYYY-MM-DD)؛ مبلغ به تومان")
        OutlinedTextField(date, { date = it }, Modifier.fillMaxWidth(), label = { Text("تاریخ سند") })
        OutlinedTextField(description, { description = it }, Modifier.fillMaxWidth(), label = { Text("شرح") })
        OutlinedTextField(debit, { debit = it }, Modifier.fillMaxWidth(), label = { Text("کد حساب بدهکار") })
        OutlinedTextField(credit, { credit = it }, Modifier.fillMaxWidth(), label = { Text("کد حساب بستانکار") })
        OutlinedTextField(amount, { amount = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("مبلغ (تومان)") })
        Button(onClick = {
            amount.toLongOrNull()?.let { onCreate(date, description, debit, credit, it) }
        }, enabled = description.isNotBlank() && debit.isNotBlank() && credit.isNotBlank() && (amount.toLongOrNull() ?: 0L) > 0L) {
            Text("ذخیره پیش‌نویس سند")
        }
        Divider(Modifier.padding(vertical = 6.dp))
        Text("اسناد ثبت‌شده و پیش‌نویس‌ها", style = MaterialTheme.typography.subtitle1)
        OutlinedTextField(reversalDate, { reversalDate = it }, Modifier.fillMaxWidth(), label = { Text("تاریخ برگشت سند") })
        LazyColumn(Modifier.weight(1f)) {
            items(entries, key = { it.id }) { entry ->
                Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    Text("${entry.number} | ${entry.description}")
                    Text("${entry.status} | تاریخ epoch: ${entry.effectiveDateEpochDay}", style = MaterialTheme.typography.caption)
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
