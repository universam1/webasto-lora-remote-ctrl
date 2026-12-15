package dev.webasto.app

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Logcat tag WEBASTO plus files/app.log, which survives a process death. The file is cut to the newest half at 64 KB.
object AppLog {
    private const val MAX_BYTES = 64 * 1024
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)

    @Synchronized
    fun add(context: Context, msg: String) {
        val line = "${fmt.format(Date())} pid=${Process.myPid()} $msg"
        Log.i("WEBASTO", line)
        runCatching {
            val f = File(context.filesDir, "app.log")
            if (f.length() > MAX_BYTES) f.writeText(f.readText().takeLast(MAX_BYTES / 2).substringAfter('\n'))
            f.appendText(line + "\n")
        }
    }
}
