package dev.webasto.app

import android.bluetooth.BluetoothManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import webasto.protocol.deriveProvKey

// The provisioning connection of a setup: its own GattSession with Kp from the setup code (null: the light's key
// exchange), no reconnect, outside LinkOwner. Nothing is stored; the session and its scope end with close().
object ProvLink {
    private const val READY_TIMEOUT_MS = 20_000L

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun connect(app: Context, address: String, code: String?, log: (String) -> Unit = {}): ProvOutcome {
        val kp = code?.let { withContext(Dispatchers.Default) { deriveProvKey(it) } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val session: GattSession
        try {
            val device = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
            session = GattSession(address, GattLink(app, device, log), kp, scope, provisioning = true, keyExchange = code == null, log = log)
        } catch (e: Exception) {
            scope.cancel()
            return ProvOutcome.Failed(say(Msg.CONNECT_FAILED, e.message ?: e.javaClass.simpleName))
        } finally {
            kp?.fill(0)
        }
        suspend fun end() {
            runCatching { session.close().join() }
            scope.cancel()
        }
        session.start(retry = false)
        val s = withTimeoutOrNull(READY_TIMEOUT_MS) { session.state.first { it is ConnState.Ready || it is ConnState.Failed } }
        if (s !is ConnState.Ready) {
            end()
            return ProvOutcome.Failed(
                if (s is ConnState.Failed && s.reason == FailReason.WRONG_PASSPHRASE) say(if (code == null) Msg.PAIR_CLOSED else Msg.CODE_WRONG)
                else say(Msg.CONNECT_FAILED, (s as? ConnState.Failed)?.message ?: Texts.TIMEOUT),
            )
        }
        val role = session.info.value?.role ?: run {
            end()
            return ProvOutcome.Failed(say(Msg.CONNECT_FAILED, Texts.CONNECT_FAILED))
        }
        return ProvOutcome.Connected(session.frames(), role) { end() }
    }
}
