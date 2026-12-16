package dev.webasto.app

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import webasto.protocol.BulkMatrix
import webasto.protocol.BulkResult

internal fun Context.isDebuggable() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

private const val HEADER = "mtu  neg frame window p m   kB/s  rxMs flMs nak crc"

// One line of the result table; failed runs end with the reason.
internal fun bulkRow(r: BulkResult): String {
    val p = r.params
    val base = String.format(
        Locale.ROOT, "%3d %4d %5d %6d %s %d %6.1f %5d %4d %3d %s",
        p.mtu, r.mtu, r.frame, p.window, if (p.highPriority) "H" else "B", p.mode, r.kbps, r.rxMs, r.flashMs, r.naks, r.crc.name.lowercase(),
    )
    return r.failure?.let { "$base ${it.name.lowercase()}" } ?: base
}

// Debug builds only (reached from Über die App): runs the quick or the full matrix of the transfer test on the selected unit.
@Composable
internal fun BulkTestPage(c: SettingsController, onBack: () -> Unit) = SettingsDetail(stringResource(R.string.settings_bulk), onBack) {
    val ctx = LocalContext.current
    val runner = remember { BulkRunner.of(ctx) }
    val st by runner.state.collectAsState()
    val session by c.session.collectAsState()
    val ready = session.observe<ConnState>(ConnState.Disconnected()) { this.state } is ConnState.Ready
    val fullCount = remember { BulkMatrix.full().size }
    fun go(runs: List<webasto.protocol.BulkParams>) {
        val s = session
        runner.start(runs) { s?.takeIf { it.state.value is ConnState.Ready } }
    }
    WebastoCard {
        Text(
            when {
                st.running -> stringResource(R.string.bulk_running, st.results.size + 1, st.planned)
                st.message != null -> stringResource(R.string.bulk_no_session)
                else -> stringResource(R.string.bulk_idle)
            },
        )
        PrimaryButton(stringResource(R.string.bulk_quick, BulkMatrix.quick().size), Modifier.fillMaxWidth(), enabled = !st.running && ready) { go(BulkMatrix.quick()) }
        SecondaryButton(stringResource(R.string.bulk_full, fullCount), Modifier.fillMaxWidth(), enabled = !st.running && ready) { go(BulkMatrix.full()) }
        if (st.running) SecondaryButton(stringResource(R.string.bulk_stop), Modifier.fillMaxWidth()) { runner.stop() }
        MutedText(stringResource(R.string.bulk_hint))
    }
    if (st.results.isNotEmpty()) WebastoCard {
        CardTitle(stringResource(R.string.bulk_results))
        Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(HEADER, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            st.results.forEach { Text(bulkRow(it), fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
        }
    }
}
