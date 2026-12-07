package com.example.workflowocr.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import com.example.workflowocr.BuildConfig
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device sanitized production diagnostics logger and Share Sheet exporter.
 * Never persists PII, OCR text, employee names, URLs, or raw exception messages.
 */
object DiagLog {
    private const val DIR_NAME = "diagnostics"
    private const val EXPORT_DIR_NAME = "export"
    private const val CURRENT_LOG_NAME = "diag_current.log"
    private const val PREV_LOG_NAME = "diag_prev.log"
    private const val LAST_CRASH_NAME = "last_crash.txt"
    private const val MAX_LOG_BYTES = 256 * 1024L

    @Volatile
    private var appContext: Context? = null
    private val initialized = AtomicBoolean(false)
    private val ioLock = Any()
    private val writerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DiagLogWriter").apply { isDaemon = true }
    }
    private val tsFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
        .withZone(ZoneId.systemDefault())
    private val fileTsFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
        .withZone(ZoneId.systemDefault())

    data class DiagSummary(val totalBytes: Long, val hasCrashReport: Boolean)

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        appContext = context.applicationContext

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashSync(thread.name, throwable)
            } catch (_: Throwable) {
            }
            previousHandler?.uncaughtException(thread, throwable)
        }

        log(
            "I",
            "DiagLog",
            "App session started (v${BuildConfig.VERSION_NAME}, code=${BuildConfig.VERSION_CODE}, ${BuildConfig.FLAVOR}/${BuildConfig.BUILD_TYPE}, build=${BuildConfig.BUILD_ID})"
        )
    }

    fun log(level: String, tag: String, safeMessage: String) {
        val ctx = appContext ?: return
        val ts = tsFormatter.format(Instant.now())
        val cleanMsg = safeMessage.replace('\n', ' ').replace('\r', ' ')
        try {
            writerExecutor.execute {
                try {
                    synchronized(ioLock) {
                        val dir = diagDir(ctx).apply { mkdirs() }
                        val currentFile = File(dir, CURRENT_LOG_NAME)
                        if (currentFile.exists() && currentFile.length() >= MAX_LOG_BYTES) {
                            val prevFile = File(dir, PREV_LOG_NAME)
                            if (prevFile.exists()) {
                                prevFile.delete()
                            }
                            if (!currentFile.renameTo(prevFile)) {
                                currentFile.delete()
                            }
                        }
                        currentFile.appendText("$ts $level/$tag: $cleanMsg\n", Charsets.UTF_8)
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun writeCrashSync(threadName: String, throwable: Throwable) {
        val ctx = appContext ?: return
        val report = buildString {
            appendLine("Timestamp: ${tsFormatter.format(Instant.now())}")
            appendLine("Build: ${BuildConfig.BUILD_ID} (v${BuildConfig.VERSION_NAME}, code=${BuildConfig.VERSION_CODE}, ${BuildConfig.FLAVOR}/${BuildConfig.BUILD_TYPE})")
            appendLine("Thread: $threadName")
            var cur: Throwable? = throwable
            var depth = 0
            val visited = HashSet<Throwable>()
            while (cur != null && depth < 5 && visited.add(cur)) {
                val prefix = if (depth == 0) "Exception: " else "Caused by: "
                appendLine("$prefix${cur::class.java.name}")
                val frames = cur.stackTrace
                val frameLimit = minOf(frames.size, 60)
                for (i in 0 until frameLimit) {
                    appendLine("    at ${frames[i]}")
                }
                if (frames.size > 60) {
                    appendLine("    ... ${frames.size - 60} more")
                }
                cur = cur.cause
                depth++
            }
        }
        synchronized(ioLock) {
            val dir = diagDir(ctx).apply { mkdirs() }
            File(dir, LAST_CRASH_NAME).writeText(report, Charsets.UTF_8)
        }
        if (Thread.currentThread().name != "DiagLogWriter") {
            flushWriter(1L)
        }
    }

    fun getSummary(context: Context): DiagSummary {
        val ctx = context.applicationContext
        synchronized(ioLock) {
            val dir = diagDir(ctx)
            val currentFile = File(dir, CURRENT_LOG_NAME)
            val prevFile = File(dir, PREV_LOG_NAME)
            val crashFile = File(dir, LAST_CRASH_NAME)
            val totalBytes = listOf(currentFile, prevFile, crashFile)
                .filter { it.exists() }
                .sumOf { it.length() }
            val hasCrashReport = crashFile.exists() && crashFile.length() > 0L
            return DiagSummary(totalBytes = totalBytes, hasCrashReport = hasCrashReport)
        }
    }

    fun clear(context: Context) {
        val ctx = context.applicationContext
        flushWriter(1L)
        synchronized(ioLock) {
            val dir = diagDir(ctx)
            File(dir, CURRENT_LOG_NAME).delete()
            File(dir, PREV_LOG_NAME).delete()
            File(dir, LAST_CRASH_NAME).delete()
            val exportDir = File(dir, EXPORT_DIR_NAME)
            if (exportDir.exists()) {
                exportDir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    fun buildExportFile(context: Context): File {
        val ctx = context.applicationContext
        flushWriter(2L)
        synchronized(ioLock) {
            val dir = diagDir(ctx).apply { mkdirs() }
            val exportDir = File(dir, EXPORT_DIR_NAME).apply { mkdirs() }
            exportDir.listFiles()?.forEach { it.delete() }

            val now = Instant.now()
            val fileTs = fileTsFormatter.format(now)
            val exportFile = File(exportDir, "shiftsync_diagnostics_$fileTs.txt")

            val report = buildString {
                appendDeviceAndAppInfo(now)
                appendLine()
                appendRecentProcessExits(ctx)
                appendLine()
                appendLastUncaughtCrash(dir)
                val prevFile = File(dir, PREV_LOG_NAME)
                if (prevFile.exists() && prevFile.length() > 0L) {
                    appendLine()
                    appendLine("=== PREVIOUS LOG ===")
                    append(prevFile.readText(Charsets.UTF_8))
                    if (!endsWith("\n")) appendLine()
                }
                appendLine()
                appendLine("=== CURRENT LOG ===")
                val currentFile = File(dir, CURRENT_LOG_NAME)
                if (currentFile.exists() && currentFile.length() > 0L) {
                    append(currentFile.readText(Charsets.UTF_8))
                    if (!endsWith("\n")) appendLine()
                } else {
                    appendLine("(empty)")
                }
            }

            exportFile.writeText(report, Charsets.UTF_8)
            return exportFile
        }
    }

    fun createShareIntent(context: Context, chooserTitle: String): Intent {
        val exportFile = buildExportFile(context)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", exportFile)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "ShiftSync Diagnostics")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri("ShiftSync Diagnostics", uri)
        }
        return Intent.createChooser(sendIntent, chooserTitle)
    }

    private fun diagDir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun flushWriter(timeoutSeconds: Long) {
        try {
            writerExecutor.submit {}.get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        }
    }

    private fun StringBuilder.appendDeviceAndAppInfo(now: Instant) {
        val runtime = Runtime.getRuntime()
        val mb = 1024L * 1024L
        val totalMb = runtime.totalMemory() / mb
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / mb
        val maxMb = runtime.maxMemory() / mb

        appendLine("=== DEVICE & APP INFO ===")
        appendLine("Version: ${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE})")
        appendLine("Variant: ${BuildConfig.FLAVOR}/${BuildConfig.BUILD_TYPE}")
        appendLine("Build: ${BuildConfig.BUILD_ID}")
        appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        appendLine("Memory (MB): used=$usedMb, total=$totalMb, max=$maxMb")
        appendLine("Exported: ${tsFormatter.format(now)}")
    }

    private fun StringBuilder.appendRecentProcessExits(context: Context) {
        appendLine("=== RECENT PROCESS EXITS (API 30+) ===")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            appendLine("(not supported below API 30)")
            return
        }
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val exits = am?.getHistoricalProcessExitReasons(context.packageName, 0, 5).orEmpty()
            if (exits.isEmpty()) {
                appendLine("(none)")
                return
            }
            exits.forEach { info ->
                val ts = tsFormatter.format(Instant.ofEpochMilli(info.timestamp))
                val reason = exitReasonName(info.reason)
                val desc = info.description
                    ?.replace('\n', ' ')
                    ?.replace('\r', ' ')
                    ?.take(120)
                    ?.let { " desc=\"$it\"" }
                    .orEmpty()
                appendLine(
                    "$ts reason=$reason status=${info.status} importance=${info.importance} pss=${info.pss}KB rss=${info.rss}KB$desc"
                )
            }
        } catch (_: Throwable) {
            appendLine("(unavailable)")
        }
    }

    private fun StringBuilder.appendLastUncaughtCrash(dir: File) {
        appendLine("=== LAST UNCAUGHT CRASH ===")
        val crashFile = File(dir, LAST_CRASH_NAME)
        if (crashFile.exists() && crashFile.length() > 0L) {
            append(crashFile.readText(Charsets.UTF_8))
            if (!endsWith("\n")) appendLine()
        } else {
            appendLine("(none)")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                reason == ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                reason == ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                reason == ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
            else -> "REASON_$reason"
        }
    }
}
