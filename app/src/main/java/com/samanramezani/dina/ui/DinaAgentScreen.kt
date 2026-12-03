package com.samanramezani.dina.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.samanramezani.dina.agent.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

@Composable
fun DinaAgentScreen(context: Context) {
    val logs = remember { AgentLogStore() }
    val engine = remember { DinaAgentEngine(logs) }
    val queue = remember { AgentTaskQueue(context, engine, logs).also { it.restore() } }
    val tasks by queue.tasks.collectAsState()
    val scope = rememberCoroutineScope()
    var request by remember { mutableStateOf("") }
    var modelPath by remember {
        mutableStateOf(context.getSharedPreferences("dina_agent_test", Context.MODE_PRIVATE)
            .getString("model_path", "").orEmpty())
    }
    var mmprojPath by remember {
        mutableStateOf(context.getSharedPreferences("dina_agent_test", Context.MODE_PRIVATE)
            .getString("mmproj_path", "").orEmpty())
    }
    var imagePath by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("مدل GGUF را انتخاب و بارگذاری کن.") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var showLogs by remember { mutableStateOf(false) }
    val selected = tasks.firstOrNull { it.id == selectedId } ?: tasks.lastOrNull()

    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            busy = true
            logs.info("انتخاب فایل مدل GGUF")
            scope.launch {
                try {
                    val file = withContext(Dispatchers.IO) { importGguf(context, uri, "models") }
                    modelPath = file.absolutePath
                    context.getSharedPreferences("dina_agent_test", Context.MODE_PRIVATE).edit().putString("model_path", modelPath).apply()
                    message = "مدل وارد شد: ${file.name}"
                    logs.info("ورود مدل کامل شد: ${file.name}")
                } catch (t: Throwable) { message = "خطای ورود مدل: ${t.message}"; logs.error("خطا در ورود مدل", t) }
                finally { busy = false }
            }
        }
    }
    val projectorPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            busy = true
            logs.info("انتخاب فایل vision projector / mmproj")
            scope.launch {
                try {
                    val file = withContext(Dispatchers.IO) { importGguf(context, uri, "projectors") }
                    mmprojPath = file.absolutePath
                    context.getSharedPreferences("dina_agent_test", Context.MODE_PRIVATE).edit().putString("mmproj_path", mmprojPath).apply()
                    message = "پروژکتور بینایی وارد شد: ${file.name}"
                    logs.info("ورود mmproj کامل شد: ${file.name}")
                } catch (t: Throwable) { message = "خطای ورود mmproj: ${t.message}"; logs.error("خطا در ورود mmproj", t) }
                finally { busy = false }
            }
        }
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            busy = true
            logs.info("انتخاب تصویر برای پیوست به درخواست")
            scope.launch {
                try {
                    val file = withContext(Dispatchers.IO) { importImage(context, uri, logs) }
                    imagePath = file.absolutePath
                    message = "تصویر آماده پیوست است: ${file.name}"
                    logs.info("تصویر آماده شد: ${file.name} | size=${file.length()} bytes")
                } catch (t: Throwable) { message = "خطای ورود تصویر: ${t.message}"; logs.error("خطا در ورود تصویر", t) }
                finally { busy = false }
            }
        }
    }

    if (showLogs) {
        AgentLogsScreen(logs = logs, onBack = { showLogs = false })
        return
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("Dina — دستیار عامل حسابداری", style = MaterialTheme.typography.h6)
                Text("نمونه آزمایشی آفلاین | llama.cpp | CPU | بدون اتصال واقعی")
            }
            Button(onClick = { showLogs = true }) { Text("لاگ اجرا") }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { modelPicker.launch(arrayOf("application/octet-stream", "*/*")) }, enabled = !busy) { Text("انتخاب مدل GGUF") }
            Button(onClick = { projectorPicker.launch(arrayOf("application/octet-stream", "*/*")) }, enabled = !busy) { Text("انتخاب mmproj") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val file = File(modelPath)
                if (!file.isFile) { message = "ابتدا مدل را انتخاب کن."; logs.warn("مدل موجود نیست"); return@Button }
                val projector = mmprojPath.takeIf { it.isNotBlank() }?.let(::File)
                if (projector != null && !projector.isFile) { message = "فایل mmproj پیدا نشد."; return@Button }
                busy = true
                scope.launch {
                    try {
                        engine.loadModel(file, 8192, projector)
                        message = if (projector != null) "مدل Vision بارگذاری شد — CPU / 8192 context" else "مدل متنی بارگذاری شد — CPU / 8192 context"
                    } catch (t: Throwable) { message = "خطای بارگذاری: ${t.message}"; logs.error("بارگذاری مدل ناموفق بود", t) }
                    finally { busy = false }
                }
            }, enabled = !busy && modelPath.isNotBlank()) { Text("بارگذاری CPU") }
        }
        Text(if (modelPath.isBlank()) "مدلی انتخاب نشده" else "Model: ${File(modelPath).name}")
        Text(if (mmprojPath.isBlank()) "Vision projector: انتخاب نشده" else "mmproj: ${File(mmprojPath).name}")
        Text(message)
        Divider(Modifier.padding(vertical = 8.dp))
        Text("درخواست جدید", style = MaterialTheme.typography.subtitle1)
        OutlinedTextField(request, { request = it }, Modifier.fillMaxWidth(), minLines = 2,
            label = { Text("پیام متنی؛ در صورت نیاز عکس هم پیوست کن") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            OutlinedButton(onClick = { imagePicker.launch(arrayOf("image/*")) }, enabled = !busy) { Text("پیوست عکس") }
            if (imagePath != null) {
                Text(File(imagePath!!).name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.caption)
                TextButton(onClick = { imagePath = null }) { Text("حذف عکس") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (request.isNotBlank()) {
                    if (imagePath != null && !engine.isVisionReady()) {
                        message = "برای پردازش عکس، مدل Vision را همراه mmproj بارگذاری کن."
                        logs.warn("درخواست تصویری ثبت نشد؛ مدل فعلی با mmproj بارگذاری نشده است")
                        return@Button
                    }
                    val task = queue.enqueue(request, imagePath)
                    selectedId = task.id
                    request = ""
                    imagePath = null
                    message = "درخواست به صف اضافه شد."
                }
            }, enabled = request.isNotBlank()) { Text("افزودن به صف") }
            Button(onClick = {
                if (!engine.isLoaded()) {
                    message = "ابتدا مدل را بارگذاری کن."
                    logs.warn("اجرای صف ممکن نیست؛ مدل بارگذاری نشده")
                    return@Button
                }
                busy = true
                scope.launch {
                    try { queue.runPending(); message = "پردازش صف تمام شد." }
                    catch (t: Throwable) { message = "خطای صف: ${t.message}"; logs.error("خطای خارج از انتظار هنگام اجرای صف", t) }
                    finally { busy = false }
                }
            }, enabled = !busy && tasks.any { it.status == TaskStatus.PENDING }) { Text("اجرای صف") }
        }
        Divider(Modifier.padding(vertical = 8.dp))
        Text("صف وظایف (${tasks.size})", style = MaterialTheme.typography.subtitle1)
        LazyColumn(Modifier.weight(1f)) {
            items(tasks, key = { it.id }) { task ->
                Surface(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable { selectedId = task.id },
                    color = if (task.id == selected?.id) MaterialTheme.colors.primary.copy(alpha = 0.1f)
                    else MaterialTheme.colors.surface, elevation = 1.dp
                ) {
                    Column(Modifier.padding(8.dp)) {
                        Text(task.request)
                        Text("وضعیت: ${task.status}${if (task.imagePath != null) " | دارای تصویر" else ""}", style = MaterialTheme.typography.caption)
                    }
                }
            }
        }
        Divider(Modifier.padding(vertical = 6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("گزارش کامل", style = MaterialTheme.typography.subtitle1)
            Button(
                onClick = {
                    copyToClipboard(context, "گزارش نتیجه Dina", selected?.report.orEmpty())
                    message = "گزارش در کلیپ‌بورد کپی شد."
                    logs.info("گزارش وظیفه انتخاب‌شده کپی شد")
                },
                enabled = !selected?.report.isNullOrBlank()
            ) { Text("کپی گزارش نتیجه") }
        }
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(selected?.report?.ifBlank { "هنوز گزارشی برای این کار ثبت نشده." } ?: "صف خالی است.")
        }
    }
}

@Composable
private fun AgentLogsScreen(logs: AgentLogStore, onBack: () -> Unit) {
    val entries by logs.entries.collectAsState()
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(entries.firstOrNull()?.id) {
        if (entries.isNotEmpty()) listState.animateScrollToItem(0)
    }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("لاگ زنده اجرا", style = MaterialTheme.typography.h6)
            TextButton(onClick = onBack) { Text("بازگشت") }
        }
        Text("جدیدترین رویداد در ابتدای فهرست نمایش داده می‌شود.", style = MaterialTheme.typography.caption)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                copyToClipboard(context, "Dina execution logs", logs.copyText())
                copied = true
            }, enabled = entries.isNotEmpty()) { Text("کپی همه لاگ‌ها") }
            TextButton(onClick = { copied = false }) { Text("تعداد: ${entries.size}") }
        }
        if (copied) Text("لاگ‌ها کپی شدند.", color = MaterialTheme.colors.primary)
        Divider(Modifier.padding(vertical = 6.dp))
        if (entries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                Text("هنوز لاگی ثبت نشده است.")
            }
        } else {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                items(entries, key = { it.id }) { entry ->
                    val time = remember(entry.timestamp) {
                        SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date(entry.timestamp))
                    }
                    val color = when (entry.level) {
                        LogLevel.ERROR -> MaterialTheme.colors.error
                        LogLevel.WARN -> MaterialTheme.colors.secondary
                        LogLevel.INFO -> MaterialTheme.colors.onSurface
                    }
                    Surface(Modifier.fillMaxWidth(), elevation = 1.dp) {
                        Column(Modifier.padding(8.dp)) {
                            Text("$time  [${entry.level}]", color = color, style = MaterialTheme.typography.caption)
                            Text(entry.message, color = color, style = MaterialTheme.typography.body2)
                        }
                    }
                }
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, value: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
}

private fun displayName(context: Context, uri: Uri): String {
    val cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    cursor?.use { if (it.moveToFirst()) return it.getString(0) ?: "upload.bin" }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "upload.bin"
}

private fun importGguf(context: Context, uri: Uri, folder: String): File {
    val root = File(context.filesDir, folder).apply { mkdirs() }
    val dir = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
    val original = displayName(context, uri).replace(Regex("[^A-Za-z0-9._-]"), "_")
    val target = File(dir, original)
    val temp = File(dir, target.name + ".part")
    context.contentResolver.openInputStream(uri).use { input ->
        requireNotNull(input) { "فایل قابل خواندن نیست." }
        temp.outputStream().use { output -> input.copyTo(output, 1024 * 1024) }
    }
    require(temp.length() > 1024 * 1024) { "فایل خیلی کوچک است." }
    temp.inputStream().use { stream ->
        val magic = ByteArray(4)
        require(stream.read(magic) == 4 && magic.decodeToString() == "GGUF") { "فایل GGUF معتبر نیست." }
    }
    check(temp.renameTo(target)) { "انتقال فایل ناموفق بود." }
    return target
}

private fun importImage(context: Context, uri: Uri, logs: AgentLogStore): File {
    val type = context.contentResolver.getType(uri).orEmpty()
    require(type.startsWith("image/")) { "فایل انتخاب‌شده تصویر نیست." }
    val dir = File(context.filesDir, "images").apply { mkdirs() }
    val original = displayName(context, uri).replace(Regex("[^A-Za-z0-9._-]"), "_")
    val temp = File(dir, "${UUID.randomUUID()}_${original}.part")
    context.contentResolver.openInputStream(uri).use { input ->
        requireNotNull(input) { "تصویر قابل خواندن نیست." }
        temp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
    }
    require(temp.length() > 0) { "فایل تصویر خالی است." }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(temp.absolutePath, bounds)
    val originalWidth = bounds.outWidth
    val originalHeight = bounds.outHeight
    require(originalWidth > 0 && originalHeight > 0) { "فرمت تصویر در Android قابل decode نیست." }

    // Decode at the highest practical resolution near the 1920px target.
    // The old loop rounded inSampleSize up to the next power of two and could
    // turn a 4032px photo into ~1008px. This loop only downsamples when the
    // next power-of-two step still leaves at least the target resolution.
    val maxOriginalDimension = maxOf(originalWidth, originalHeight)
    val maxDimension = 1920
    var sample = 1
    while (maxOriginalDimension / (sample * 2) >= maxDimension) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val decoded = BitmapFactory.decodeFile(temp.absolutePath, options)
        ?: run { temp.delete(); error("Decode تصویر ناموفق بود.") }

    val scale = minOf(1f, maxDimension.toFloat() / maxOf(decoded.width, decoded.height))
    val outputWidth = (decoded.width * scale).toInt().coerceAtLeast(1)
    val outputHeight = (decoded.height * scale).toInt().coerceAtLeast(1)
    val processed = if (outputWidth != decoded.width || outputHeight != decoded.height) {
        Bitmap.createScaledBitmap(decoded, outputWidth, outputHeight, true)
    } else decoded

    val losslessPng = type.equals("image/png", ignoreCase = true)
    val target = File(dir, "${UUID.randomUUID()}.${if (losslessPng) "png" else "jpg"}")
    try {
        FileOutputStream(target).use { output ->
            val format = if (losslessPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (losslessPng) 100 else 95
            check(processed.compress(format, quality, output)) { "تبدیل تصویر ناموفق بود." }
            output.flush()
        }
        check(target.isFile && target.length() > 0) { "فایل تصویر خروجی معتبر نیست." }
        logs.info("IMAGE_IMPORT_OK mime=$type original=${originalWidth}x${originalHeight} decoded=${decoded.width}x${decoded.height} final=${processed.width}x${processed.height} sample=$sample format=${if (losslessPng) "PNG" else "JPEG"} quality=${if (losslessPng) "lossless" else "95"} sourceBytes=${temp.length()} outputBytes=${target.length()}")
    } finally {
        if (processed !== decoded) processed.recycle()
        decoded.recycle()
        temp.delete()
    }
    return target
}
