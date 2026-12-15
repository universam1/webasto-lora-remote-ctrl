package dev.spike.wake

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Logcat tag SPIKE plus files/spike.log, which survives a process death.
object SpikeLog {
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    @Synchronized
    fun add(context: Context, msg: String) {
        val line = "${fmt.format(Date())} pid=${Process.myPid()} $msg"
        Log.i("SPIKE", line)
        runCatching { File(context.filesDir, "spike.log").appendText(line + "\n") }
    }
}
