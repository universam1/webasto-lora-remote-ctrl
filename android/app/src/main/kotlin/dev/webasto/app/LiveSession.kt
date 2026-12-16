package dev.webasto.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import webasto.protocol.Info

// What the live screens read from the session of the associated unit (or of the demo unit). The values are null or
// default while there is no session.
class Live(
    val session: DeviceSession?,
    val address: String?,
    val demo: Boolean,
    val conn: ConnState?,
    val info: Info?,
    val status: StatusSample?,
    val busy: Boolean,
    val noSession: NoSession,
) {
    val connected: Boolean get() = conn == ConnState.Ready
}

private val NO_CONN: StateFlow<ConnState?> = MutableStateFlow(null)
private val NO_INFO: StateFlow<Info?> = MutableStateFlow(null)
private val NO_STATUS: StateFlow<StatusSample?> = MutableStateFlow(null)
private val NO_BUSY: StateFlow<Boolean> = MutableStateFlow(false)

// Why there is no session: the screen can then say what is missing.
fun noSessionReason(ctx: Context, address: String?): NoSession = when {
    address == null -> NoSession.NO_DEVICE
    !KeyFile.forApp(ctx.noBackupFilesDir).exists() -> NoSession.NO_KEY
    ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED -> NoSession.NO_PERMISSION
    else -> NoSession.NONE
}

// The session follows LinkOwner.session(address): a new object after the link was closed and opened again.
@Composable
fun rememberLive(): Live {
    val ctx = LocalContext.current.applicationContext
    val owner = remember { Links.of(ctx) }
    val address = remember { Assoc.address(ctx) }
    val demo = remember { DemoStore.of(ctx).active() != null }
    val session by remember(address) { owner.session(address) }.collectAsState(owner.current(address))
    val s = session
    LaunchedEffect(s) { if (s != null) LiveTrend.attach(s) }
    val conn by remember(s) { s?.state ?: NO_CONN }.collectAsState()
    val info by remember(s) { s?.info ?: NO_INFO }.collectAsState()
    val status by remember(s) { s?.status ?: NO_STATUS }.collectAsState()
    val busy by remember(s) { s?.busy ?: NO_BUSY }.collectAsState()
    val why = remember(s) { if (s == null && !demo) noSessionReason(ctx, address) else NoSession.NONE }
    return Live(s, address, demo, conn, info, status, busy, why)
}

// Wall clock in ms, once a second. Read the value only where it is needed, so that not the whole screen redraws.
@Composable
fun rememberNow(): State<Long> = produceState(System.currentTimeMillis()) {
    while (true) {
        delay(1000)
        value = System.currentTimeMillis()
    }
}

// The screen takes (or takes again) the link: demo unit or the associated receiver.
fun connectLive(ctx: Context, live: Live) {
    val owner = Links.of(ctx)
    if (live.demo) { owner.connect(null); return }
    val s = live.session
    if (s != null) { s.start(true); owner.connect(live.address); return }
    if (noSessionReason(ctx, live.address) == NoSession.NONE) owner.connect(live.address)
}
