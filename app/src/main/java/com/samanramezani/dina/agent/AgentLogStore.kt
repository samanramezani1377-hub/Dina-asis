package com.samanramezani.dina.agent

import android.content.Context
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class LogLevel { INFO, WARN, ERROR }

data class AgentLogEntry(val id: Long, val timestamp: Long, val level: LogLevel, val message: String)

/** App-private durable logs; each event is fsynced before it is shown in the UI. */
class AgentLogStore(context: Context) {
    private val app = context.applicationContext
    private val directory = File(app.filesDir, "diagnostics").apply { mkdirs() }
    private val logFile = File(directory, "agent-log.jsonl")
    private val crashFile = File(directory, "last-java-crash.txt")
    private val nativeDirectory = File(app.noBackupFilesDir, "kv-prefix-cache")
    private val sequence = AtomicLong(0)
    private val lock = Any()
    private val mutable = MutableStateFlow(loadEntries())
    val entries: StateFlow<List<AgentLogEntry>> = mutable

    init {
        if (crashFile.isFile) warn("CRASH_RECOVERY: Java crash from previous run: " + crashFile.readLines().firstOrNull().orEmpty())
        info("DIAGNOSTICS_SESSION_STARTED pid=" + Process.myPid() + " log=" + logFile.absolutePath)
    }

    fun info(message: String) = add(LogLevel.INFO, message)
    fun warn(message: String) = add(LogLevel.WARN, message)
    fun error(message: String, throwable: Throwable? = null) =
        add(LogLevel.ERROR, if (throwable == null) message else message + ": " + (throwable.message ?: throwable.javaClass.simpleName))

    private fun loadEntries(): List<AgentLogEntry> {
        if (!logFile.isFile) return emptyList()
        return runCatching {
            logFile.useLines { lines ->
                lines.toList().takeLast(MAX_ENTRIES).mapNotNull { line ->
                    runCatching {
                        val o = JSONObject(line)
                        val id = o.getLong("id")
                        sequence.updateAndGet { old -> maxOf(old, id) }
                        AgentLogEntry(id, o.getLong("timestamp"), LogLevel.valueOf(o.getString("level")), o.getString("message"))
                    }.getOrNull()
                }.asReversed()
            }
        }.getOrDefault(emptyList())
    }

    private fun add(level: LogLevel, message: String) {
        synchronized(lock) {
            val entry = AgentLogEntry(sequence.incrementAndGet(), System.currentTimeMillis(), level, message)
            runCatching {
                if (logFile.exists() && logFile.length() > MAX_FILE_BYTES) {
                    val backup = File(directory, "agent-log.previous.jsonl")
                    if (backup.exists()) backup.delete()
                    logFile.renameTo(backup)
                }
                val record = JSONObject().put("id", entry.id).put("timestamp", entry.timestamp)
                    .put("level", entry.level.name).put("message", entry.message).toString() + "\n"
                FileOutputStream(logFile, true).use { stream ->
                    stream.write(record.toByteArray(Charsets.UTF_8))
                    stream.flush()
                    stream.fd.sync()
                }
            }
            mutable.value = listOf(entry) + mutable.value.take(MAX_ENTRIES - 1)
        }
    }

    /** Combined export: Kotlin log, native trace, last native checkpoint and Java crash. */
    fun copyText(): String {
        val javaLogs = mutable.value.asReversed().joinToString("\n") { entry ->
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(entry.timestamp))
            "[" + time + "] [" + entry.level + "] " + entry.message
        }
        val nativeTrace = File(nativeDirectory, "native-trace.log").takeIf { it.isFile }?.readText().orEmpty()
        val nativeMarker = File(nativeDirectory, "last-native-event.txt").takeIf { it.isFile }?.readText().orEmpty()
        val javaCrash = crashFile.takeIf { it.isFile }?.readText().orEmpty()
        return "===== DINA JAVA LOG =====\n" + javaLogs +
            "\n===== NATIVE TRACE =====\n" + nativeTrace.ifBlank { "(none)" } +
            "\n===== LAST NATIVE EVENT =====\n" + nativeMarker.ifBlank { "(none)" } +
            "\n===== LAST JAVA CRASH =====\n" + javaCrash.ifBlank { "(none)" } +
            "\n===== FILES =====\njava_log=" + logFile.absolutePath +
            "\nnative_trace=" + File(nativeDirectory, "native-trace.log").absolutePath +
            "\nnative_marker=" + File(nativeDirectory, "last-native-event.txt").absolutePath +
            "\njava_crash=" + crashFile.absolutePath
    }

    companion object {
        private const val MAX_ENTRIES = 2000
        private const val MAX_FILE_BYTES = 2L * 1024L * 1024L
        @Volatile private var crashHandlerInstalled = false

        /** Persist uncaught Java/Kotlin exceptions before Android handles process death. */
        fun installCrashHandler(context: Context) {
            synchronized(this) {
                if (crashHandlerInstalled) return
                val directory = File(context.applicationContext.filesDir, "diagnostics").apply { mkdirs() }
                val crashFile = File(directory, "last-java-crash.txt")
                val previous = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                    try {
                        FileOutputStream(crashFile, false).use { stream ->
                            val header = "JAVA_UNCAUGHT_EXCEPTION time=" + System.currentTimeMillis() +
                                " thread=" + thread.name + " pid=" + Process.myPid() + "\n"
                            stream.write(header.toByteArray(Charsets.UTF_8))
                            stream.write(android.util.Log.getStackTraceString(throwable).toByteArray(Charsets.UTF_8))
                            stream.flush()
                            stream.fd.sync()
                        }
                    } catch (_: Throwable) { }
                    try {
                        previous?.uncaughtException(thread, throwable)
                    } catch (_: Throwable) {
                        Process.killProcess(Process.myPid())
                        kotlin.system.exitProcess(10)
                    }
                }
                crashHandlerInstalled = true
            }
        }
    }
}
