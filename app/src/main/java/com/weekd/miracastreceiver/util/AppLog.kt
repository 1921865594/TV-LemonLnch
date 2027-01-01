package com.weekd.miracastreceiver.util

import android.Manifest
import android.app.Application
import android.content.ContentUris
import android.content.ContentValues
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteConstraintException
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import java.io.File
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Global runtime logger.
 *
 * Public destination:
 *   Download/TV-LemonLnch/TV-LemonLnch.log
 *
 * Android 10+ uses MediaStore Downloads (no broad storage permission is requested).
 * Android 9 uses the public Downloads filesystem and the existing WRITE_EXTERNAL_STORAGE
 * runtime permission. Until that permission is granted, entries are buffered in app-private
 * storage and migrated to the public file as soon as permission becomes available.
 */
object AppLog {
    private const val TAG = "TV-LemonLnch"
    private const val LOG_DIR_NAME = "TV-LemonLnch"
    private const val LOG_FILE_NAME = "TV-LemonLnch.log"
    private val LOG_RELATIVE_PATH = "${Environment.DIRECTORY_DOWNLOADS}/$LOG_DIR_NAME/"
    private const val MAX_BATCH_LINES = 48
    private const val FLUSH_INTERVAL_SECONDS = 1L

    private const val PREFS_NAME = "launcher_settings"
    private const val PREF_LOGGING_ENABLED = "diagnostic_logging_enabled"
    private const val ACTION_LOGGING_STATE_CHANGED = "com.lemonlnch.action.RUNTIME_LOGGING_STATE_CHANGED"
    private const val EXTRA_LOGGING_ENABLED = "enabled"

    private val initialized = AtomicBoolean(false)
    private val handlerInstalled = AtomicBoolean(false)
    @Volatile private var flushFuture: ScheduledFuture<*>? = null
    private val stateLock = Any()
    private val logcatLock = Any()
    @Volatile private var recordingEnabled = false
    @Volatile private var stateReceiverRegistered = false
    @Volatile private var logcatCaptureStarted = false
    private var logcatGeneration = 0L
    @Volatile private var logcatProcess: Process? = null
    @Volatile private var logcatReaderThread: Thread? = null
    private val pendingLock = Any()
    private val pendingLines = ArrayDeque<String>()
    private val flushExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "tvlemonch-log-writer").apply { isDaemon = true }
        }
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var cachedMediaUri: Uri? = null
    @Volatile private var mediaStoreRetryAfterMs: Long = 0L
    @Volatile private var cachedPublicFile: File? = null
    @Volatile private var startupClearWaitingForPermission = false

    /**
     * Call from Application.onCreate. Logging is opt-in and defaults to OFF.
     * When disabled this method deliberately creates no file and starts no writer thread.
     */
    @JvmStatic
    fun initialize(context: Context, clearOldLogsOnStartup: Boolean) {
        val app = context.applicationContext
        appContext = app
        if (initialized.compareAndSet(false, true)) registerStateReceiver(app)

        val enabled = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_LOGGING_ENABLED, false)
        if (enabled) {
            startRecording(app, "process attached=${processName()}")
        } else {
            // Cancel legacy alarms left by earlier builds; OFF must stay fully quiet.
            LogCleanupScheduler.cancel(app)
        }
    }

    /** User-facing switch. OFF means no app-owned log entries are queued or written. */
    @JvmStatic
    fun setRecordingEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        appContext = app
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_LOGGING_ENABLED, enabled).apply()

        if (enabled) {
            startRecording(app, "runtime logging enabled by user")
        } else {
            stopRecording("runtime logging disabled by user")
        }

        runCatching {
            app.sendBroadcast(
                Intent(ACTION_LOGGING_STATE_CHANGED)
                    .setPackage(app.packageName)
                    .putExtra(EXTRA_LOGGING_ENABLED, enabled)
            )
        }
    }

    @JvmStatic
    fun isRecordingEnabled(context: Context? = appContext): Boolean {
        // After initialization, the process-local flag is authoritative and is updated
        // by the same-package broadcast. This avoids stale SharedPreferences caches in
        // the :castplus_nearby / :logcleanup processes.
        if (initialized.get()) return recordingEnabled
        if (context == null) return false
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_LOGGING_ENABLED, false)
    }

    private fun registerStateReceiver(context: Context) {
        if (stateReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent?) {
                if (intent?.action != ACTION_LOGGING_STATE_CHANGED) return
                val enabled = intent.getBooleanExtra(EXTRA_LOGGING_ENABLED, false)
                if (enabled) startRecording(receiverContext.applicationContext, "logging enabled in another process")
                else stopRecording("logging disabled in another process")
            }
        }
        runCatching {
            val filter = IntentFilter(ACTION_LOGGING_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
            stateReceiverRegistered = true
        }.onFailure {
            Log.e(TAG, "Unable to register runtime-log state receiver", it)
        }
    }

    private fun startRecording(context: Context, reason: String) {
        appContext = context.applicationContext
        synchronized(stateLock) {
            if (recordingEnabled) return
            recordingEnabled = true
        }
        installUncaughtExceptionHandler()
        runCatching {
            flushExecutor.execute {
                runCatching {
                    if (recordingEnabled) {
                        appendDirect(listOf(buildLine("I", "===== LOGGING STARTED: $reason; destination=${getPublicLogDescription()} =====")))
                        flushPendingInternal()
                    }
                }.onFailure { Log.e(TAG, "Unable to start runtime log writer", it) }
            }
            synchronized(stateLock) {
                if (recordingEnabled && (flushFuture == null || flushFuture?.isCancelled == true || flushFuture?.isDone == true)) {
                    flushFuture = flushExecutor.scheduleWithFixedDelay(
                        { runCatching { flushPendingInternal() }.onFailure { if (recordingEnabled) Log.e(TAG, "Periodic log flush failed", it) } },
                        FLUSH_INTERVAL_SECONDS,
                        FLUSH_INTERVAL_SECONDS,
                        TimeUnit.SECONDS
                    )
                }
            }
        }.onFailure {
            recordingEnabled = false
            Log.e(TAG, "Unable to start runtime logging", it)
        }
        if (recordingEnabled) {
            startLogcatCapture()
            i("Runtime logging active: %s", getPublicLogDescription())
            LogCleanupScheduler.scheduleNext(context.applicationContext)
        }
    }

    private fun stopRecording(reason: String) {
        if (!recordingEnabled) return
        i("%s", reason)
        val periodicFlush = synchronized(stateLock) {
            recordingEnabled = false
            flushFuture.also { flushFuture = null }
        }
        periodicFlush?.cancel(false)
        stopLogcatCapture()
        // Flush the final disable marker after closing the write gate.
        runCatching { flushBlocking(2_500L) }
        appContext?.let { LogCleanupScheduler.cancel(it) }
    }

    /** Receives Timber records from all protocol modules through the same opt-in gate. */
    @JvmStatic
    fun logTimber(priority: Int, tag: String?, message: String, error: Throwable?) {
        if (!recordingEnabled) return
        val level = when (priority) {
            Log.VERBOSE -> "V"
            Log.DEBUG -> "D"
            Log.WARN -> "W"
            Log.ERROR, Log.ASSERT -> "E"
            else -> "I"
        }
        val complete = if (tag.isNullOrBlank()) message else "[$tag] $message"
        write(level, error, complete, emptyArray())
    }

    /**
     * Capture Android/vendor SDK and native log lines emitted by this app process.
     * Project protocol logs still use Timber/AppLog directly; this supplements them
     * with MediaCodec, framework and vendor-library diagnostics where logcat permits
     * an app to read its own PID. Older Android releases continue using AppLog only.
     */
    private fun startLogcatCapture() {
        if (Build.VERSION.SDK_INT < 24) return
        synchronized(logcatLock) {
            if (logcatCaptureStarted) return
            logcatCaptureStarted = true
            val generation = ++logcatGeneration
            val thread = Thread({
                val currentThread = Thread.currentThread()
                var process: Process? = null
                try {
                    if (!recordingEnabled || generation != synchronized(logcatLock) { logcatGeneration }) return@Thread
                    process = ProcessBuilder(
                        "logcat", "-v", "threadtime", "--pid=${android.os.Process.myPid()}", "-T", "1"
                    ).redirectErrorStream(true).start()
                    synchronized(logcatLock) {
                        if (!recordingEnabled || generation != logcatGeneration) {
                            process.destroyForcibly()
                            return@Thread
                        }
                        logcatProcess = process
                    }
                    BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                        while (recordingEnabled) {
                            val line = reader.readLine() ?: break
                            if (line.matches(LOGCAT_LINE_REGEX) && !line.contains("TV-LemonLnch :")) {
                                enqueueCapturedLogcatLine(line)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // logcat may be absent or restricted by a vendor ROM. The app-owned
                    // Timber/AppLog stream remains available and must not fail startup.
                } finally {
                    runCatching { process?.destroy() }
                    synchronized(logcatLock) {
                        if (generation == logcatGeneration) {
                            if (logcatProcess === process) logcatProcess = null
                            // Only the active generation may clear the reader state.
                            if (logcatReaderThread === currentThread) {
                                logcatCaptureStarted = false
                                logcatReaderThread = null
                            }
                        }
                    }
                }
            }, "tvlemonch-logcat-reader").apply { isDaemon = true }
            logcatReaderThread = thread
            thread.start()
        }
    }

    private fun stopLogcatCapture() {
        synchronized(logcatLock) {
            val reader = logcatReaderThread
            logcatGeneration++
            logcatCaptureStarted = false
            logcatReaderThread = null
            runCatching { logcatProcess?.destroyForcibly() }
            logcatProcess = null
            reader?.interrupt()
        }
    }

    private fun enqueueCapturedLogcatLine(message: String) {
        synchronized(stateLock) {
            if (!recordingEnabled) return
            val line = buildLine("A", "ANDROID_LOGCAT $message")
            synchronized(pendingLock) {
                pendingLines.addLast(line)
                if (pendingLines.size >= MAX_BATCH_LINES) {
                    runCatching { flushExecutor.execute { flushPendingInternal() } }
                }
            }
        }
    }

    private val LOGCAT_LINE_REGEX = Regex("""^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}\s+.*""")

    @JvmStatic fun v(message: String, vararg args: Any?) = write("V", null, message, args)
    @JvmStatic fun v(error: Throwable, message: String, vararg args: Any?) = write("V", error, message, args)
    @JvmStatic fun d(message: String, vararg args: Any?) = write("D", null, message, args)
    @JvmStatic fun d(error: Throwable, message: String, vararg args: Any?) = write("D", error, message, args)
    @JvmStatic fun i(message: String, vararg args: Any?) = write("I", null, message, args)
    @JvmStatic fun i(error: Throwable, message: String, vararg args: Any?) = write("I", error, message, args)
    @JvmStatic fun w(message: String, vararg args: Any?) = write("W", null, message, args)
    @JvmStatic fun w(error: Throwable, message: String, vararg args: Any?) = write("W", error, message, args)
    @JvmStatic fun e(message: String, vararg args: Any?) = write("E", null, message, args)
    @JvmStatic fun e(error: Throwable, message: String, vararg args: Any?) = write("E", error, message, args)

    private fun write(level: String, error: Throwable?, message: String, args: Array<out Any?>) {
        synchronized(stateLock) {
            if (!recordingEnabled) return
            val formattedMessage = formatMessage(message, args)
            val line = buildLine(level, if (error == null) formattedMessage else {
                "$formattedMessage\n${Log.getStackTraceString(error)}"
            })
            synchronized(pendingLock) {
                pendingLines.addLast(line)
                if (pendingLines.size >= MAX_BATCH_LINES) {
                    runCatching { flushExecutor.execute { flushPendingInternal() } }
                }
            }
        }
    }

    private fun formatMessage(message: String, args: Array<out Any?>): String {
        if (args.isEmpty()) return message
        return try {
            String.format(Locale.US, message, *args)
        } catch (error: Exception) {
            "$message | args=${args.joinToString()} | formatError=${error.message}"
        }
    }

    private fun buildLine(level: String, message: String): String {
        val timestamp = synchronized(dateFormatLock) { dateFormat.format(Date()) }
        val process = processName()
        val thread = Thread.currentThread().name
        return "$timestamp $level pid=${android.os.Process.myPid()} process=$process thread=$thread $message"
    }

    private val dateFormatLock = Any()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private fun processName(): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Application.getProcessName()
            else appContext?.packageName ?: "unknown"
        } catch (_: Exception) {
            appContext?.packageName ?: "unknown"
        }
    }

    /** Delete the previous session file and start a fresh five-hour log segment. */
    @JvmStatic
    fun clearOldLogs(context: Context, reason: String) {
        if (!recordingEnabled) return
        appContext = context.applicationContext
        val executor = flushExecutor
        executor.execute {
            if (!recordingEnabled) return@execute
            try {
                flushPendingInternal()
                clearStoredLogFiles(context.applicationContext)
                if (recordingEnabled) {
                    appendDirect(listOf(buildLine("I", "Old log deleted; reason=$reason; process=${processName()}")))
                }
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to clear old runtime log", error)
                appendPrivateFallback(listOf(buildLine("E", "Unable to clear old runtime log: ${error.stackTraceToString()}")))
            }
        }
    }

    /** Re-evaluate the Android 9 public-storage permission and migrate fallback logs. */
    @JvmStatic
    fun onExternalStoragePermissionChanged(context: Context) {
        if (!recordingEnabled) return
        appContext = context.applicationContext
        val granted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        i("Public log storage permission changed: granted=$granted")
        if (!granted) return

        flushExecutor.execute {
            if (!recordingEnabled) return@execute
            try {
                if (startupClearWaitingForPermission) {
                    deleteLegacyPublicFileIfPossible(context.applicationContext)
                    startupClearWaitingForPermission = false
                }
                migratePrivateFallback(context.applicationContext)
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to migrate runtime log to public Downloads", error)
                appendPrivateFallback(listOf(buildLine("E", "Log migration failed: ${error.stackTraceToString()}")))
            }
        }
    }

    /** Log the permissions declared by the app plus Android special-access states. */
    @JvmStatic
    fun logPermissionSnapshot(context: Context, stage: String) {
        if (!recordingEnabled) return
        try {
            val packageInfo = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_PERMISSIONS
            )
            val requested = packageInfo.requestedPermissions.orEmpty().distinct().sorted()
            i("PERMISSION SNAPSHOT BEGIN stage=$stage sdk=${Build.VERSION.SDK_INT} target=${context.applicationInfo.targetSdkVersion} count=${requested.size}")
            requested.forEach { permission ->
                val state = try {
                    if (permission == android.Manifest.permission.REQUEST_INSTALL_PACKAGES) {
                        // This is app-op gated on Android 8+, not a runtime permission.
                        // Its authoritative state is logged separately with canRequestPackageInstalls().
                        "SPECIAL_ACCESS_CHECKED_SEPARATELY"
                    } else if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) "GRANTED" else "DENIED"
                } catch (error: Exception) {
                    "UNKNOWN(${error.javaClass.simpleName})"
                }
                i("PERMISSION stage=$stage name=$permission state=$state")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val canInstallPackages = runCatching {
                    context.packageManager.canRequestPackageInstalls()
                }.getOrDefault(false)
                i("SPECIAL_PERMISSION stage=$stage name=REQUEST_INSTALL_PACKAGES canRequestPackageInstalls=$canInstallPackages")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                i("SPECIAL_PERMISSION stage=$stage name=SYSTEM_ALERT_WINDOW state=${Settings.canDrawOverlays(context)}")
                i("SPECIAL_PERMISSION stage=$stage name=WRITE_SETTINGS state=${Settings.System.canWrite(context)}")
                val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                i("SPECIAL_PERMISSION stage=$stage name=IGNORE_BATTERY_OPTIMIZATIONS state=${power?.isIgnoringBatteryOptimizations(context.packageName) ?: false}")
            }
            i("SPECIAL_PERMISSION stage=$stage name=POST_NOTIFICATIONS state=${NotificationManagerCompat.from(context).areNotificationsEnabled()}")
            i("DEVICE_FEATURE stage=$stage name=wifi_direct available=${context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)}")
            i("PERMISSION SNAPSHOT END stage=$stage")
        } catch (error: Throwable) {
            e(error, "Failed to collect permission snapshot at $stage")
        }
    }

    /** Wait briefly for queued messages; used when a scheduled receiver is about to finish. */
    @JvmStatic
    fun flushBlocking(timeoutMs: Long = 2_500L): Boolean {
        return try {
            val latch = CountDownLatch(1)
            flushExecutor.execute {
                try { flushPendingInternal() } finally { latch.countDown() }
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            Log.e(TAG, "Blocking log flush failed", error)
            false
        }
    }

    @JvmStatic
    fun getPublicLogDescription(): String = "${Environment.DIRECTORY_DOWNLOADS}/$LOG_DIR_NAME/$LOG_FILE_NAME"

    private fun flushPendingInternal() {
        val batch = ArrayList<String>()
        synchronized(pendingLock) {
            while (pendingLines.isNotEmpty()) batch.add(pendingLines.removeFirst())
        }
        if (batch.isNotEmpty()) appendDirect(batch)
    }

    private fun appendDirect(lines: List<String>) {
        val context = appContext ?: return
        val content = (lines.joinToString(separator = "\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        try {
            withSharedLogLock(context) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (System.currentTimeMillis() < mediaStoreRetryAfterMs) {
                        appendPrivateFallbackBytesUnlocked(context, content)
                        return@withSharedLogLock
                    }
                    val uri = getOrCreateMediaStoreUri(context)
                    val stream = context.contentResolver.openOutputStream(uri, "wa")
                        ?: throw IllegalStateException("MediaStore returned a null log output stream")
                    stream.use { output ->
                        migratePrivateFallbackIntoStream(context, output)
                        output.write(content)
                        output.flush()
                    }
                } else if (hasLegacyWritePermission(context)) {
                    val file = getLegacyPublicFile()
                    if (startupClearWaitingForPermission) {
                        file.delete()
                        startupClearWaitingForPermission = false
                    }
                    FileOutputStream(file, true).use { output ->
                        migratePrivateFallbackIntoStream(context, output)
                        output.write(content)
                        output.flush()
                    }
                } else {
                    startupClearWaitingForPermission = true
                    appendPrivateFallbackBytesUnlocked(context, content)
                }
            }
        } catch (error: Throwable) {
            // The main process may have deleted/re-created the MediaStore row while a
            // secondary process was alive. Drop stale cached targets and re-resolve on
            // the next flush instead of pinning the process to a dead content URI.
            cachedMediaUri = null
            cachedPublicFile = null
            Log.e(TAG, "Public Downloads log write failed; using private fallback", error)
            appendPrivateFallbackBytes(context, content)
        }
    }

    private fun getOrCreateMediaStoreUri(context: Context): Uri {
        cachedMediaUri?.let { return it }
        val now = System.currentTimeMillis()
        if (now < mediaStoreRetryAfterMs) {
            throw IllegalStateException("MediaStore log destination is temporarily unavailable; using private fallback")
        }
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        fun findExisting(selectionValue: String, args: Array<String>): Uri? {
            return context.contentResolver.query(
                collection,
                projection,
                selectionValue,
                args,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                    ContentUris.withAppendedId(collection, id)
                } else null
            }
        }

        // First use the exact destination. Some OEM MediaProviders normalize or
        // rewrite RELATIVE_PATH; a name-only lookup is used as a safe duplicate-row
        // recovery before attempting another INSERT with the same files._data value.
        findExisting(selection, arrayOf(LOG_FILE_NAME, LOG_RELATIVE_PATH))?.let {
            cachedMediaUri = it
            return it
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, LOG_FILE_NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, LOG_RELATIVE_PATH)
        }
        try {
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Unable to create runtime log in public Downloads")
            cachedMediaUri = uri
            mediaStoreRetryAfterMs = 0L
            return uri
        } catch (collision: SQLiteConstraintException) {
            // Another process or an OEM provider may have created the row between
            // the query and insert, or may expose it under a normalized relative path.
            val existing = findExisting("${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(LOG_FILE_NAME))
            if (existing != null) {
                cachedMediaUri = existing
                mediaStoreRetryAfterMs = 0L
                Log.w(TAG, "Recovered existing MediaStore log row after UNIQUE path collision")
                return existing
            }
            // Avoid retrying a guaranteed UNIQUE failure every one-second flush. The
            // private fallback remains writable and a fresh MediaStore query is retried later.
            mediaStoreRetryAfterMs = System.currentTimeMillis() + 120_000L
            throw collision
        }
    }

    private fun clearStoredLogFiles(context: Context) {
        withSharedLogLock(context) {
            cachedMediaUri = null
            mediaStoreRetryAfterMs = 0L
            cachedPublicFile = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
                context.contentResolver.delete(collection, selection, arrayOf(LOG_FILE_NAME, LOG_RELATIVE_PATH))
                deletePrivateFallback(context)
            } else if (hasLegacyWritePermission(context)) {
                getLegacyPublicFile().delete()
                deletePrivateFallback(context)
            } else {
                startupClearWaitingForPermission = true
                deletePrivateFallback(context)
            }
        }
    }

    private fun deleteLegacyPublicFileIfPossible(context: Context) {
        withSharedLogLock(context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && hasLegacyWritePermission(context)) {
                getLegacyPublicFile().delete()
                cachedPublicFile = null
            }
        }
    }

    private fun hasLegacyWritePermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    private fun getLegacyPublicFile(): File {
        cachedPublicFile?.let { return it }
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val directory = File(downloads, LOG_DIR_NAME)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Unable to create public Downloads directory: ${directory.absolutePath}")
        }
        return File(directory, LOG_FILE_NAME).also { cachedPublicFile = it }
    }

    private fun privateFallbackFile(context: Context): File {
        return File(File(context.filesDir, "runtime_logs"), LOG_FILE_NAME)
    }

    private fun appendPrivateFallback(lines: List<String>) {
        val context = appContext ?: return
        appendPrivateFallbackBytes(context, (lines.joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8))
    }

    private fun appendPrivateFallbackBytes(context: Context, content: ByteArray) {
        try {
            withSharedLogLock(context) {
                appendPrivateFallbackBytesUnlocked(context, content)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Private fallback log write failed", error)
        }
    }

    private fun appendPrivateFallbackBytesUnlocked(context: Context, content: ByteArray) {
        val file = privateFallbackFile(context)
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { it.write(content); it.flush() }
    }

    /** Cross-process lock: the launcher, Huawei helper process and cleanup process share one log. */
    private fun <T> withSharedLogLock(context: Context, action: () -> T): T {
        val directory = File(context.filesDir, "runtime_logs")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Unable to create private logger lock directory")
        }
        val lockFile = File(directory, ".writer.lock")
        return RandomAccessFile(lockFile, "rw").use { randomAccessFile ->
            val lock = randomAccessFile.channel.lock()
            try {
                action()
            } finally {
                lock.release()
            }
        }
    }

    private fun migratePrivateFallbackIntoStream(context: Context, output: OutputStream) {
        val fallback = privateFallbackFile(context)
        if (!fallback.isFile || fallback.length() == 0L) return
        FileInputStream(fallback).use { input -> input.copyTo(output) }
        fallback.delete()
    }

    private fun migratePrivateFallback(context: Context) {
        val byteCount = withSharedLogLock(context) {
            val fallback = privateFallbackFile(context)
            if (!fallback.isFile || fallback.length() == 0L) return@withSharedLogLock 0L
            val size = fallback.length()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val uri = getOrCreateMediaStoreUri(context)
                context.contentResolver.openOutputStream(uri, "wa")?.use { output ->
                    FileInputStream(fallback).use { input -> input.copyTo(output) }
                    output.flush()
                } ?: throw IllegalStateException("Unable to append fallback log to MediaStore")
            } else {
                FileOutputStream(getLegacyPublicFile(), true).use { output ->
                    FileInputStream(fallback).use { input -> input.copyTo(output) }
                    output.flush()
                }
            }
            fallback.delete()
            size
        }
        if (byteCount > 0L) appendDirect(listOf(buildLine("I", "Migrated $byteCount bytes of pending logs to public Downloads")))
    }

    private fun deletePrivateFallback(context: Context) {
        runCatching { privateFallbackFile(context).delete() }
    }

    private fun installUncaughtExceptionHandler() {
        if (!handlerInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                e(error, "UNCAUGHT EXCEPTION on thread=${thread.name}")
                flushBlocking(2_000L)
            } catch (loggerError: Throwable) {
                Log.e(TAG, "Unable to persist uncaught exception", loggerError)
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Log.e(TAG, "Uncaught exception without a previous default handler", error)
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }
}
