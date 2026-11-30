package com.manw.autosender

import android.app.Application
import android.content.Context
import android.os.Process
import java.io.PrintWriter
import java.io.StringWriter
import kotlin.system.exitProcess

/**
 * Keeps a small local crash report and the last screen-sharing lifecycle stage.
 * This diagnostic store intentionally contains no bot tokens, chat IDs, or screen content.
 */
object CrashDiagnostics {
    private const val FILE = "manw_crash_diagnostics"
    private const val KEY_STAGE = "last_stage"
    private const val KEY_CRASH = "last_crash"

    fun recordStage(context: Context, stage: String) {
        try {
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString(KEY_STAGE, "${System.currentTimeMillis()} — $stage")
                .commit()
        } catch (_: Throwable) { }
    }

    fun recordCrash(context: Context, thread: Thread, error: Throwable) {
        try {
            val trace = StringWriter()
            error.printStackTrace(PrintWriter(trace))
            val report = buildString {
                append("وقت الانهيار: ").append(System.currentTimeMillis()).append('\n')
                append("المسار: ").append(thread.name).append('\n')
                append("الخطأ: ").append(error.javaClass.name).append(": ")
                    .append(error.message ?: "بدون رسالة").append("\n\n")
                append(trace.toString().take(24000))
            }
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString(KEY_CRASH, report)
                .commit()
        } catch (_: Throwable) { }
    }

    fun stage(context: Context): String =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_STAGE, "لا توجد مرحلة مسجلة").orEmpty()

    fun crash(context: Context): String =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_CRASH, "").orEmpty()
}

class MANWApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            CrashDiagnostics.recordCrash(this, thread, error)
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }
}
