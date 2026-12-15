package dev.spike.wake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock

class LinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val t0 = intent?.getLongExtra("t0", 0L) ?: 0L
        @Suppress("DEPRECATION")
        val device = intent?.getParcelableExtra<BluetoothDevice>("device")
        val key = Store.key(this)
        try {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel("link", "Link", NotificationManager.IMPORTANCE_LOW))
            val n = Notification.Builder(this, "link")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Receiver link")
                .build()
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            SpikeLog.add(this, "FGS_DENIED startForeground ${e.javaClass.name}: ${e.message}")
            Link.gate.set(false)
            stopSelf()
            return START_NOT_STICKY
        }
        SpikeLog.add(this, "FGS_STARTED dt=${SystemClock.elapsedRealtime() - t0}")
        if (device == null || key == null) {
            SpikeLog.add(this, "FAIL service device or key missing")
            Link.gate.set(false)
            stopSelf()
            return START_NOT_STICKY
        }
        Link(applicationContext, device, key, t0) { stopSelf() }.start()
        return START_NOT_STICKY
    }
}
