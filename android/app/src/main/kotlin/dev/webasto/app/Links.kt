package dev.webasto.app

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob

// Demo mode: the screens get a FakeSession instead of the unit. Kept in the "ui" preferences (not part of the backup).
class DemoStore(private val prefs: SharedPreferences) {
    val enabled: Boolean get() = prefs.getBoolean(KEY, false)
    val scenario: DemoScenario get() = DemoScenario.of(prefs.getString(KEY_SCENARIO, null))

    fun active(): DemoScenario? = if (enabled) scenario else null

    fun set(enabled: Boolean, scenario: DemoScenario) {
        prefs.edit().putBoolean(KEY, enabled).putString(KEY_SCENARIO, scenario.key).apply()
    }

    companion object {
        const val KEY = "demo"
        const val KEY_SCENARIO = "demoScenario"
        fun of(ctx: Context) = DemoStore(ctx.getSharedPreferences("ui", Context.MODE_PRIVATE))
    }
}

// The one LinkOwner of the process. All sessions run on one serial dispatcher.
object Links {
    @Volatile private var owner: LinkOwner? = null

    fun of(ctx: Context): LinkOwner = owner ?: synchronized(this) { owner ?: create(ctx.applicationContext).also { owner = it } }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun create(app: Context): LinkOwner {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val demo = DemoStore.of(app)
        val log = { text: String -> AppLog.add(app, text) }
        return LinkOwner(
            scope,
            real = { address ->
                val key = KeyFile.forApp(app.noBackupFilesDir).load()
                if (key == null) null else try {
                    val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter ?: throw LinkException(Texts.BLUETOOTH_UNAVAILABLE)
                    val device = try {
                        adapter.getRemoteDevice(address)
                    } catch (e: IllegalArgumentException) {
                        throw LinkException(Texts.ADDRESS_INVALID)
                    }
                    GattSession(address, GattLink(app, device, log), key, scope, log = log)
                } finally {
                    key.fill(0)
                }
            },
            demo = demo::active,
            fake = { FakeSession(scope, it) },
            log = log,
        )
    }
}
