package com.jingjeryen.booxnoter

import android.app.Application
import android.os.Build
import android.util.Log
import com.jingjeryen.booxnoter.pen.Onyx
import com.jingjeryen.booxnoter.storage.Storage
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        installCrashLogger()
        Onyx.init(this)
        // A recording cut short by a crash: rebuild it or clear it away (none can be running yet).
        io.execute { runCatching { com.jingjeryen.booxnoter.record.RecordingRecovery.run() } }
    }

    /** Writes uncaught exceptions to Documents/BooxNoter/logs so they reach Drive (no adb needed). */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                val sw = StringWriter()
                PrintWriter(sw).use { pw ->
                    pw.println("app=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                    pw.println("device=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT}")
                    pw.println("thread=${thread.name}")
                    e.printStackTrace(pw)
                }
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val dir = if (Storage.hasAccess()) Storage.logsDir() else File(filesDir, "logs").apply { mkdirs() }
                File(dir, "crash-$stamp.txt").writeText(sw.toString())
            }.onFailure { Log.e(TAG, "crash log failed", it) }
            previous?.uncaughtException(thread, e)
        }
    }

    companion object {
        const val TAG = "BooxNoter"

        /** All disk work runs here, in order, off the UI thread. */
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "io").apply { priority = Thread.NORM_PRIORITY - 1 } }
    }
}
