package dev.poc.presence

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Appends a line to files/presence.log and logcat (tag POC). The pid shows whether the process was restarted. */
object PocLog {
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    @Synchronized
    fun add(context: Context, msg: String) {
        val line = "${fmt.format(Date())} pid=${Process.myPid()} $msg"
        Log.i("POC", line)
        runCatching { File(context.filesDir, "presence.log").appendText(line + "\n") }
    }

    fun tail(context: Context, lines: Int = 60): String =
        runCatching { File(context.filesDir, "presence.log").readLines().takeLast(lines).joinToString("\n") }
            .getOrDefault("")
}
