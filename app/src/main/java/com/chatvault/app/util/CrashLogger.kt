package com.chatvault.app.util

import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local-only crash and diagnostic logger.
 * Writes uncaught exceptions and caught service/media errors to `filesDir/logs/crash_log.txt`
 * so the user can export/share them without Android Studio.
 */
object CrashLogger {

    private const val LOG_DIR = "logs"
    private const val LOG_FILE = "crash_log.txt"
    private const val MAX_LOG_BYTES = 200_000L

    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                log(appContext, "UNCAUGHT", "Thread: ${thread.name}", throwable)
            } catch (_: Throwable) {
                // Never mask the original crash
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun getLogFile(context: Context): File {
        val dir = File(context.filesDir, LOG_DIR)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, LOG_FILE)
    }

    fun hasLogs(context: Context): Boolean {
        val file = getLogFile(context)
        return file.exists() && file.length() > 0L
    }

    @Synchronized
    fun log(context: Context, tag: String, message: String, throwable: Throwable? = null) {
        try {
            val file = getLogFile(context)
            // Simple size cap: keep the tail if file grows past MAX_LOG_BYTES
            if (file.exists() && file.length() > MAX_LOG_BYTES) {
                val content = file.readText()
                val keepFrom = (content.length / 2).coerceAtLeast(0)
                file.writeText("--- truncated ---\n" + content.substring(keepFrom))
            }

            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val header = "[$ts] [$tag] (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL})\n"
            val body = StringBuilder()
                .append(header)
                .append(message)
                .append('\n')

            if (throwable != null) {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                body.append(sw.toString()).append('\n')
            }
            body.append("----------------------------------------\n")

            file.appendText(body.toString())
        } catch (_: Throwable) {
            // Best-effort logging
        }
    }

    fun shareCrashLog(context: Context) {
        val file = getLogFile(context)
        if (!file.exists() || file.length() == 0L) {
            Toast.makeText(context, "No crash logs recorded yet.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "ChatVault crash log")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                Intent.createChooser(intent, "Export crash log").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (t: Throwable) {
            Toast.makeText(context, "Failed to share log: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }
}
