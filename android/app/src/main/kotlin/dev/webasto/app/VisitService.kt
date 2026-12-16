package dev.webasto.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// Foreground service of type connectedDevice for one visit. PresenceService starts it from the background, which the
// CDM association allows. It stops itself when the visit ends.
class VisitService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val address = intent?.getStringExtra(EXTRA_ADDRESS)
        try {
            startForeground(NOTIFICATION_ID, notification(Texts.CONNECTING), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            AppLog.add(this, "FGS_DENIED ${e.javaClass.simpleName}: ${e.message}")
            running.set(false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (address == null) {
            running.set(false)
            stopSelf()
            return START_NOT_STICKY
        }
        thread(name = "visit") { visit(address) }
        return START_NOT_STICKY
    }

    private fun visit(address: String) {
        val dao = AppDb.get(this).log()
        val store = RoomStore(dao)
        val uplink = UplinkRunner(UplinkStore(SealedFile.forUplink(noBackupFilesDir)).load(), RoomUploadStore(dao), System::currentTimeMillis) { AppLog.add(this, it) }
        val notify = { text: String -> getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text)) }
        val runner = VisitRunner(
            store, System::currentTimeMillis,
            progress = notify,
            log = { AppLog.add(this, it) },
            uplink = { receiver, status -> notify(getString(R.string.settings_sending)); uplink.run(receiver, status) },
        )
        val key = KeyFile.forApp(noBackupFilesDir).load()
        val now = System.currentTimeMillis()
        try {
            if (key == null) {
                AppLog.add(this, "FAIL ${Texts.KEY_MISSING}")
                store.addVisit(Visit(address, now, null, null, false, Texts.KEY_MISSING))
            } else {
                val device = getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
                val link = GattLink(this, device, key, Deadline(VISIT_TIMEOUT_MS, SystemClock::elapsedRealtime)) { AppLog.add(this, it) }
                val v = runner.run(link, address)
                AppLog.add(this, "VISIT ok=${v.ok} ${v.message}")
            }
        } catch (e: Exception) {
            AppLog.add(this, "FAIL ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            key?.fill(0)
            running.set(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, App.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(Texts.NOTIFICATION_TITLE)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val EXTRA_ADDRESS = "address"
        const val VISIT_TIMEOUT_MS = 25_000L
        private const val NOTIFICATION_ID = 1

        // One visit at a time; taken by the starter, released when the service ends or fails to start.
        val running = AtomicBoolean(false)
    }
}
