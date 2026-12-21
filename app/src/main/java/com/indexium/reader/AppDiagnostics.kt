package com.indexium.reader

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small, local-only diagnostic history. It records app/navigation milestones and fatal
 * exceptions without sending data off-device or recording document contents/URIs.
 */
object AppDiagnostics {
    private const val DIR = "diagnostics"
    private const val LOG = "indexium.log"
    private const val CRASH_FLAG = "previous-crash"
    private const val MAX_BYTES = 512 * 1024L
    private val lock = Any()
    @Volatile private var installed = false

    fun launch(context: Context, screen: String) {
        install(context)
        recordPreviousProcessExit(context)
        val flag = File(directory(context), CRASH_FLAG)
        if (flag.exists()) {
            append(context, "RECOVERY: previous process ended unexpectedly; see the preceding process-exit or FATAL entry.")
            try { flag.delete() } catch (_: Throwable) { }
        }
        log(context, "APP OPEN: $screen")
    }

    /**
     * Android 11+ keeps process-exit history, including native crashes and ANRs
     * that cannot be caught by a Java uncaught-exception handler.
     */
    private fun recordPreviousProcessExit(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return
            val prefs = context.getSharedPreferences("indexium_diagnostics", Context.MODE_PRIVATE)
            val lastSeen = prefs.getLong("last_exit_timestamp", 0L)
            val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 8)
            var newest = lastSeen
            for (exit in exits.sortedBy { it.timestamp }) {
                if (exit.timestamp <= lastSeen) continue
                val description = exit.description?.take(300)?.replace('\n', ' ') ?: ""
                append(context, "PREVIOUS PROCESS EXIT: reason=${exit.reason}, status=${exit.status}, process=${exit.processName}, description=$description")
                if (exit.timestamp > newest) newest = exit.timestamp
            }
            if (newest > lastSeen) prefs.edit().putLong("last_exit_timestamp", newest).apply()
        } catch (t: Throwable) {
            log(context, "Could not read Android process-exit history: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun install(context: Context) {
        if (installed) return
        synchronized(lock) {
            if (installed) return
            val app = context.applicationContext
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    val trace = StringWriter()
                    error.printStackTrace(PrintWriter(trace))
                    append(app, "FATAL on thread ${thread.name}: ${error.javaClass.name}: ${error.message}\n${trace}")
                    File(directory(app), CRASH_FLAG).writeText("crashed")
                } catch (_: Throwable) { }
                if (previous != null) previous.uncaughtException(thread, error)
                else {
                    Process.killProcess(Process.myPid())
                    kotlin.system.exitProcess(10)
                }
            }
            installed = true
        }
    }

    fun log(context: Context, event: String) {
        try { append(context.applicationContext, event) } catch (_: Throwable) { }
    }

    fun read(context: Context): String = synchronized(lock) {
        val f = File(directory(context), LOG)
        if (!f.isFile) return@synchronized "No diagnostic events have been recorded yet."
        try {
            val bytes = f.readBytes()
            String(bytes.takeLast(256 * 1024).toByteArray(), Charsets.UTF_8)
        } catch (t: Throwable) { "Could not read diagnostic log: ${t.message}" }
    }

    fun clear(context: Context) = synchronized(lock) {
        try { File(directory(context), LOG).delete() } catch (_: Throwable) { }
        try { File(directory(context), CRASH_FLAG).delete() } catch (_: Throwable) { }
    }

    private fun directory(context: Context) = File(context.filesDir, DIR).apply { if (!exists()) mkdirs() }

    private fun append(context: Context, event: String) = synchronized(lock) {
        val f = File(directory(context), LOG)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        f.appendText("[$stamp] $event\n", Charsets.UTF_8)
        if (f.length() > MAX_BYTES) {
            val bytes = f.readBytes()
            val keep = bytes.copyOfRange(maxOf(0, bytes.size - (MAX_BYTES / 2).toInt()), bytes.size)
            f.writeBytes(keep)
        }
    }
}
