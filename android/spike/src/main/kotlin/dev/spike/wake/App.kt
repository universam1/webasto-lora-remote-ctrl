package dev.spike.wake

import android.app.Application
import android.os.Process
import android.os.SystemClock

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        SpikeLog.add(this, "PROC_START pid=${Process.myPid()} t=${SystemClock.elapsedRealtime()}")
    }
}
