package com.eddyizm.tempus.util

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.documentfile.provider.DocumentFile
import com.eddyizm.tempus.BuildConfig
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Standalone, process-scoped debug log recorder and SAF folder exporter.
 *
 * When enabled in Settings, spawns a PID-scoped `logcat` reader bounded to the current process
 * and writes redacted lines into a pair of rotating internal files (`current.log` + `previous.log`,
 * capped at 4 MiB total). Only runs in the main app process so secondary processes (such as
 * `:error_activity`) never contend for the same log files.
 *
 * Kept standalone to minimize upstream merge surface.
 */
object DebugLogRecorder {
    private const val TAG = "DebugLogRecorder"
    private const val LOG_DIR_NAME = "debug_logs"
    private const val CURRENT_LOG_NAME = "current.log"
    private const val PREVIOUS_LOG_NAME = "previous.log"
    private const val MAX_FILE_BYTES = 2L * 1024L * 1024L // 2 MiB per file, 4 MiB total cap

    // Sensitive query params / headers / URL credentials.
    // Note: Subsonic low-security plaintext passwords may contain spaces or '&' when unencoded,
    // so any URL containing query auth params has its entire query string replaced conservatively
    // (never extracting arbitrary params from an untrusted query string).
    private val URL_WITH_QUERY_REGEX = Regex("""(https?://)([^/\s]*@)?([^\s?]+)\?([^\r\n]*)""", RegexOption.IGNORE_CASE)
    private val ANY_QUERY_STRING_REGEX = Regex("""\?([^\r\n]*)""")
    private val SENSITIVE_QUERY_MARKER_REGEX = Regex("""(^|[?&])(u|p|t|s|user|username|password|token|salt|api_?key|auth)=""", RegexOption.IGNORE_CASE)
    private val URL_CREDENTIALS_REGEX = Regex("""(https?://)([^/\s@]+)@""", RegexOption.IGNORE_CASE)
    // Matches sensitive HTTP headers even after `logcat -v threadtime` prefixes (e.g. "12-23 ... D OkHttp: Authorization: Bearer ...").
    private val SENSITIVE_HEADER_REGEX = Regex(
        """((?:^|:\s+|\s+)(?:Authorization|Proxy-Authorization|Cookie|Set-Cookie|X-Api-Key|X-Auth-Token)\s*:\s*).*$""",
        RegexOption.IGNORE_CASE
    )
    // Matches standalone credential key/value pairs; redact through end-of-line conservatively
    // for password/passwd/authorization/cookie/user/username because unencoded values may contain spaces.
    private val SENSITIVE_SECRET_TO_EOL_REGEX = Regex(
        """(\b(?:password|passwd|authorization|cookie|username|user)\s*[=:]\s*).*$""",
        RegexOption.IGNORE_CASE
    )
    private val SENSITIVE_KV_REGEX = Regex(
        """(\b(?:token|salt|api_?key)\s*[=:]\s*)[^\s,;]+""",
        RegexOption.IGNORE_CASE
    )

    private val lifecycleLock = Any()
    private val writeLock = Any()
    private val sessionGeneration = AtomicInteger(0)
    private val exportExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TempusDebugLogExport").apply { isDaemon = true }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var activeProcess: java.lang.Process? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var recording = false

    @JvmStatic
    fun startIfEnabled(context: Context) {
        if (!Preferences.isDebugLoggingEnabled()) return
        start(context)
    }

    @JvmStatic
    fun start(context: Context) {
        val appContext = context.applicationContext
        if (!isMainProcess(appContext)) {
            return
        }

        synchronized(lifecycleLock) {
            if (recording) return
            val gen = sessionGeneration.incrementAndGet()
            val dir = logDir(appContext)
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "Unable to create debug log directory: ${dir.absolutePath}")
                return
            }

            val startTimeStamp = formatLogcatStartTime(Date())
            val header = buildSessionHeader(appContext)
            synchronized(writeLock) {
                appendLineLocked(dir, header, MAX_FILE_BYTES)
            }

            val process = try {
                // Capture only this process's logs starting from now (never replaying pre-opt-in logs).
                ProcessBuilder(
                    "logcat",
                    "-v", "threadtime",
                    "--pid=${Process.myPid()}",
                    "-T", startTimeStamp
                )
                    .redirectErrorStream(true)
                    .start()
            } catch (e: IOException) {
                Log.w(TAG, "Failed to start logcat subprocess", e)
                synchronized(writeLock) {
                    appendLineLocked(dir, "[DebugLogRecorder] Failed to start logcat: ${e.message}", MAX_FILE_BYTES)
                }
                return
            }

            activeProcess = process
            recording = true

            val thread = Thread({
                readLoop(gen, dir, process)
            }, "TempusDebugLogReader-$gen").apply {
                isDaemon = true
            }
            readerThread = thread
            thread.start()
            Log.i(TAG, "Debug log recording started (pid=${Process.myPid()}, since=$startTimeStamp)")
        }
    }

    @JvmStatic
    fun stop() {
        val procToStop: java.lang.Process?
        val threadToStop: Thread?
        synchronized(lifecycleLock) {
            if (!recording && activeProcess == null) return
            synchronized(writeLock) {
                sessionGeneration.incrementAndGet()
            }
            recording = false
            procToStop = activeProcess
            threadToStop = readerThread
            activeProcess = null
            readerThread = null
        }

        runCatching { procToStop?.destroy() }
        threadToStop?.interrupt()
        Log.i(TAG, "Debug log recording stopped")
    }
    @JvmStatic
    fun isRecording(): Boolean = recording

    @JvmStatic
    fun totalLogBytes(context: Context): Long {
        val dir = logDir(context.applicationContext)
        synchronized(writeLock) {
            val prev = File(dir, PREVIOUS_LOG_NAME)
            val curr = File(dir, CURRENT_LOG_NAME)
            return (if (prev.exists()) prev.length() else 0L) + (if (curr.exists()) curr.length() else 0L)
        }
    }

    @JvmStatic
    fun hasLogs(context: Context): Boolean = totalLogBytes(context) > 0L

    data class ExportResult(
        val success: Boolean,
        val fileName: String? = null,
        val errorMessage: String? = null,
    )

    /**
     * Exports recorded logs asynchronously into the SAF folder represented by [treeUri].
     * Always invokes [onComplete] on the main thread. Never retains an Activity/Fragment.
     */
    @JvmStatic
    fun exportToFolderAsync(
        context: Context,
        treeUri: Uri,
        onComplete: (ExportResult) -> Unit,
    ) {
        val appContext = context.applicationContext
        exportExecutor.execute {
            val result = exportToFolderSync(appContext, treeUri)
            mainHandler.post { onComplete(result) }
        }
    }

    internal fun exportToFolderSync(appContext: Context, treeUri: Uri): ExportResult {
        var targetDoc: DocumentFile? = null
        return try {
            val dir = logDir(appContext)
            val snapshotBytes = snapshotLogs(dir)
            if (snapshotBytes.isEmpty()) {
                return ExportResult(success = false, errorMessage = "No recorded logs yet")
            }

            val folder = DocumentFile.fromTreeUri(appContext, treeUri)
                ?: return ExportResult(success = false, errorMessage = "Invalid destination folder")
            if (!folder.canWrite()) {
                return ExportResult(success = false, errorMessage = "Selected folder is not writable")
            }

            val fileName = buildExportFileName(Date())
            targetDoc = folder.createFile("text/plain", fileName)
                ?: return ExportResult(success = false, errorMessage = "Failed to create log file")

            val outStream = appContext.contentResolver.openOutputStream(targetDoc.uri)
                ?: throw IOException("ContentResolver returned null OutputStream")
            BufferedOutputStream(outStream).use { out ->
                out.write(snapshotBytes)
                out.flush()
            }
            ExportResult(success = true, fileName = targetDoc.name ?: fileName)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to export debug logs to SAF folder", e)
            runCatching { targetDoc?.delete() }
            ExportResult(success = false, errorMessage = e.message ?: "Export failed")
        }
    }

    private fun readLoop(gen: Int, dir: File, process: java.lang.Process) {
        try {
            BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (sessionGeneration.get() == gen && !Thread.currentThread().isInterrupted) {
                    val line = reader.readLine() ?: break
                    val sanitized = redactSensitiveLine(line)
                    synchronized(writeLock) {
                        if (sessionGeneration.get() != gen) break
                        appendLineLocked(dir, sanitized, MAX_FILE_BYTES)
                    }
                }
            }
        } catch (e: Exception) {
            if (sessionGeneration.get() == gen) {
                Log.w(TAG, "Debug log reader loop ended with error: ${e.message}")
            }
        } finally {
            runCatching { process.destroy() }
            synchronized(lifecycleLock) {
                if (sessionGeneration.get() == gen) {
                    recording = false
                    if (activeProcess === process) {
                        activeProcess = null
                    }
                    if (readerThread === Thread.currentThread()) {
                        readerThread = null
                    }
                }
            }
        }
    }

    private fun snapshotLogs(dir: File): ByteArray {
        synchronized(writeLock) {
            return readOrderedLogsLocked(dir)
        }
    }

    @VisibleForTesting
    internal fun appendLineLocked(dir: File, line: String, maxFileBytes: Long) {
        if (!dir.exists() && !dir.mkdirs()) return
        val current = File(dir, CURRENT_LOG_NAME)
        val encoded = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        if (current.exists() && current.length() + encoded.size > maxFileBytes) {
            val previous = File(dir, PREVIOUS_LOG_NAME)
            if (previous.exists()) {
                previous.delete()
            }
            if (!current.renameTo(previous)) {
                // Fallback if rename fails: truncate current so disk usage stays bounded.
                runCatching { FileOutputStream(current, false).close() }
            }
        }
        try {
            FileOutputStream(current, true).use { out ->
                out.write(encoded)
            }
        } catch (_: IOException) {
            // Avoid recursive Log calls from inside the log writer.
        }
    }

    @VisibleForTesting
    internal fun readOrderedLogsLocked(dir: File): ByteArray {
        val prev = File(dir, PREVIOUS_LOG_NAME)
        val curr = File(dir, CURRENT_LOG_NAME)
        val total = (if (prev.exists()) prev.length() else 0L) + (if (curr.exists()) curr.length() else 0L)
        if (total <= 0L) return ByteArray(0)

        val out = java.io.ByteArrayOutputStream(total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        if (prev.exists()) {
            FileInputStream(prev).use { it.copyTo(out) }
        }
        if (curr.exists()) {
            FileInputStream(curr).use { it.copyTo(out) }
        }
        return out.toByteArray()
    }

    @VisibleForTesting
    internal fun redactSensitiveLine(line: String): String {
        if (line.isEmpty()) return line

        var result = line

        // 1. Redact sensitive HTTP header values (including after logcat threadtime prefixes).
        // Do NOT return early so URLs or credentials earlier on the same line are still redacted.
        if (SENSITIVE_HEADER_REGEX.containsMatchIn(result)) {
            result = SENSITIVE_HEADER_REGEX.replace(result, "$1[REDACTED]")
        }

        // 2. For any HTTP(S) URL or relative path with a query string carrying auth parameters
        // (including unencoded plaintext passwords that may contain spaces or '&'), drop the entire
        // query string conservatively without attempting to parse parameters out of it.
        if (result.contains("http://", ignoreCase = true) || result.contains("https://", ignoreCase = true)) {
            result = URL_WITH_QUERY_REGEX.replace(result) { match ->
                val scheme = match.groupValues[1]
                val hostAndPath = match.groupValues[3]
                val query = match.groupValues[4]
                if (SENSITIVE_QUERY_MARKER_REGEX.containsMatchIn(query)) {
                    "$scheme$hostAndPath?[REDACTED]"
                } else {
                    // Strip userinfo credentials if present on non-auth query URLs.
                    "$scheme$hostAndPath?$query"
                }
            }
            // Strip user:pass@ from URLs without query strings.
            result = URL_CREDENTIALS_REGEX.replace(result, "$1[REDACTED]@")
        }
        if (result.contains('?')) {
            result = ANY_QUERY_STRING_REGEX.replace(result) { match ->
                val query = match.groupValues[1]
                if (SENSITIVE_QUERY_MARKER_REGEX.containsMatchIn(query)) {
                    "?[REDACTED]"
                } else {
                    match.value
                }
            }
        }

        // 3. Redact any remaining standalone key=value / key:value secrets.
        result = SENSITIVE_SECRET_TO_EOL_REGEX.replace(result, "$1[REDACTED]")
        result = SENSITIVE_KV_REGEX.replace(result, "$1[REDACTED]")
        return result
    }

    private fun buildSessionHeader(context: Context): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
        return buildString {
            append("=== tampus debug log session start: ").append(ts).append(" ===\n")
            append("app=").append(BuildConfig.VERSION_NAME)
                .append(" (").append(BuildConfig.VERSION_CODE).append(", ").append(BuildConfig.FLAVOR).append(")")
                .append(" pid=").append(Process.myPid())
                .append(" sdk=").append(Build.VERSION.SDK_INT)
                .append(" device=").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                .append('\n')
            append("prefs: autoPlayOnStart=").append(Preferences.isAutoPlayOnStartEnabled())
                .append(" streamingCacheMb=").append(Preferences.getStreamingCacheSize())
                .append(" wifiOnly=").append(Preferences.isWifiOnly())
                .append(" hasLocalAddr=").append(!Preferences.getLocalAddress().isNullOrEmpty())
                .append(" usingLocal=").append(Preferences.isInUseServerAddressLocal())
                .append(" pingTimeoutSec=").append(Preferences.getNetworkPingTimeout())
        }
    }

    private fun logDir(context: Context): File = File(context.filesDir, LOG_DIR_NAME)

    private fun formatLogcatStartTime(date: Date): String {
        return SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(date)
    }

    private fun buildExportFileName(date: Date): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(date)
        return "tampus-debug-$stamp.log"
    }

    private fun isMainProcess(context: Context): Boolean {
        val processName = currentProcessName(context) ?: return false
        return processName == context.packageName
    }

    private fun currentProcessName(context: Context): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return Application.getProcessName()
        }
        val pid = Process.myPid()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val fromAm = am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
        if (!fromAm.isNullOrEmpty()) return fromAm
        return runCatching {
            File("/proc/self/cmdline").readText(StandardCharsets.UTF_8).trimEnd('\u0000').ifEmpty { null }
        }.getOrNull()
    }
}
