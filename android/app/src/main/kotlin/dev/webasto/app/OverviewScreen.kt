package dev.webasto.app

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import webasto.protocol.Phase
import webasto.protocol.Role

// Übersicht: connection, the state of the heater with its two buttons, the values, the last command, and the status of
// the last visit. All live values come from the session of the associated unit (Links.of(context).session(address)).
@Composable
fun OverviewScreen(visit: VisitEntity?, fmt: TripFormat, state: LazyListState) = ScreenList(state) {
    item { OverviewContent(visit, fmt) }
}

@Composable
private fun OverviewContent(visit: VisitEntity?, trip: TripFormat) {
    val ctx = LocalContext.current
    val lf = remember(LocalConfiguration.current) { LiveFormat.of(ctx) }
    val live = rememberLive()
    val now = rememberNow()
    val line by CommandRunner.shared.line.collectAsState()
    val buffer by LiveTrend.buffer.collectAsState()
    val samples by buffer.samples.collectAsState()
    // The buffer starts empty with every session; the stored history (cache, receiver download) fills the window behind it.
    val sync = remember { HistorySync.of(ctx) }
    val histVersion by sync.version.collectAsState()
    LaunchedEffect(buffer, histVersion) {
        val from = System.currentTimeMillis() - TrendBuffer.WINDOW_MS - TrendBuffer.MARGIN_MS
        buffer.seed(withContext(Dispatchers.Default) { sync.samplesSince(from) })
    }
    var stopAsk by rememberSaveable { mutableStateOf(false) }

    val sample = live.status
    val s = sample?.status
    val sum = remember(s, lf) { if (s != null && sample != null) stateSummary(s, sample.receivedAtMs, lf) else null }
    val view = connView(live.conn, live.demo, live.noSession)
    val sender = live.info?.role == Role.SENDER
    val canCommand = live.connected && !live.busy && live.session != null
    val reason = when {
        !live.connected -> phrase(R.string.reason_not_connected)
        live.busy -> phrase(R.string.reason_busy)
        else -> null
    }
    val loading = (live.conn == ConnState.Connecting || live.conn == ConnState.Authenticating) && s == null
    val run = { label: Int, cmd: Cmd -> live.session?.let { CommandRunner.shared.run(it, phrase(label), cmd) }; Unit }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WebastoDims.gap)) {
        LiveStaleBanner(live, now, lf)
        AdaptiveColumns({
            ConnectionCard(live, view, s, onConnect = { connectLive(ctx, live) }, onDisconnect = { live.session?.stop() })
            HeroTile(
                sum, sum?.let(::heroSub), loading, sparkPoints(samples) { it.interior }, now, reason, canCommand, lf,
                onHeat = { run(R.string.btn_heat, Cmd.heat()) },
                onStop = { if (s != null && s.phase in Phase.HEATING..Phase.VENTILATING) stopAsk = true else run(R.string.btn_off, Cmd.stop()) },
            )
            if (s != null && sum?.kind == HeroKind.ERROR) ErrorBox(s, lf)
        }, {
            ValuesCard(s, sender, samples, s?.takeIf { it.lastCmdId != 0 }?.let { phrase(R.string.last_cmd_fmt, it.lastCmdId, resultText(it.lastCmdResult)) }, now, lf)
            CommandCard(
                line, live, now, lf, canCommand,
                onShare = {
                    if (s != null && sample != null) {
                        val text = shareText(s, sample.receivedAtMs, lf).text(ctx)
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_TITLE, ctx.getString(R.string.share_title))
                        ctx.startActivity(Intent.createChooser(send, null))
                    }
                },
                onQuery = { run(R.string.btn_query, Cmd.query()) },
            )
            StatusCard(visit, trip)
        })
    }
    if (stopAsk && s != null) {
        StopSheet(
            phaseText(s.phase),
            onOk = { stopAsk = false; run(R.string.btn_off, Cmd.stop()) },
            onCancel = { stopAsk = false },
        )
    }
}

// Letzter Besuch: time, odometer, ignition and the message of the visit.
@Composable
private fun StatusCard(visit: VisitEntity?, fmt: TripFormat) = WebastoCard(spacing = 4.dp) {
    CardTitle(stringResource(R.string.overview_status))
    if (visit == null) {
        Text(stringResource(R.string.overview_last_visit, stringResource(R.string.overview_no_visit)))
        return@WebastoCard
    }
    Text(stringResource(R.string.overview_last_visit, fmt.visitTime(visit.timeMs)))
    Text(visit.odometerKm?.let { stringResource(R.string.overview_odometer, fmt.number(it)) } ?: stringResource(R.string.overview_odometer_unknown))
    visit.ignitionOn?.let {
        Text(stringResource(R.string.overview_ignition, stringResource(if (it) R.string.overview_on else R.string.overview_off)))
    }
    Text(visit.message, color = if (visit.ok) MaterialTheme.colorScheme.onSurface else WebastoColors.current.err)
}
