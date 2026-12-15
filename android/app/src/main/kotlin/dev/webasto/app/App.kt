package dev.webasto.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.SystemClock
import webasto.logbook.VisitPolicy

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, Texts.NOTIFICATION_TITLE, NotificationManager.IMPORTANCE_LOW))
        AppLog.add(this, "PROC_START")
    }

    companion object {
        const val CHANNEL = "visit"

        private val policy = VisitPolicy()

        // True for the first sighting of a visit. Presence events come on binder threads; the clock is monotonic.
        @Synchronized
        fun newVisit(): Boolean = policy.onSighting(SystemClock.elapsedRealtime())
    }
}
