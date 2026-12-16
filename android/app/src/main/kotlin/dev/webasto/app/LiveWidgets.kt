package dev.webasto.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import webasto.protocol.isStale

// Pieces that the overview and the climate tab share.

// A number that runs to its new value in 450 ms (setNum of pwa/app.js). null stays null.
@Composable
fun animatedNumber(target: Double?): Double? {
    val anim = remember { Animatable(0f) }
    var seen by remember { mutableStateOf(false) }
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect
        if (!seen) { anim.snapTo(target.toFloat()); seen = true } else anim.animateTo(target.toFloat(), tween(450))
    }
    return if (target == null) null else if (!seen) target else anim.value.toDouble()
}

// .banner.warn: the data is older than 30 s while the link is up. It stays on every tab until fresh data arrives.
@Composable
fun LiveStaleBanner(live: Live, now: State<Long>, fmt: LiveFormat) {
    val st = live.status ?: return
    val age = now.value - st.receivedAtMs
    if (!live.connected || !isStale(age)) return
    val c = WebastoColors.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.fillMaxWidth().background(c.warnBg, shape).border(1.dp, c.warn, shape).padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics { liveRegionPolite() },
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(OverviewIcons.Warn, null, Modifier.size(22.dp), tint = c.warn)
        Text(phrase(R.string.stale_banner, fmt.ago(age)).text(), color = c.warn, style = MaterialTheme.typography.bodyLarge)
    }
}

private fun androidx.compose.ui.semantics.SemanticsPropertyReceiver.liveRegionPolite() {
    liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
}

// .chip.conn: the dot and the state.
@Composable
fun ConnChip(view: ConnView) {
    val c = WebastoColors.current
    val dot = when (view.kind) {
        ChipKind.OK -> c.ok
        ChipKind.BUSY -> c.warn
        ChipKind.ERR -> c.err
        ChipKind.OFF -> c.muted
    }
    val shape = RoundedCornerShape(999.dp)
    Row(
        Modifier.heightIn(min = 32.dp).background(c.card, shape).border(1.dp, c.border, shape).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).background(dot, CircleShape))
        Text(view.text.text(), color = c.text, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Normal, fontSize = 13.6.sp), maxLines = 1)
    }
}

// .cmdline: gray before the first command, green or red after it.
@Composable
fun LiveCmdLine(line: CmdLine) {
    val c = WebastoColors.current
    val color = when (line.kind) {
        LineKind.OK -> c.ok
        LineKind.ERR -> c.err
        LineKind.IDLE -> c.muted
        LineKind.RUNNING -> c.text
    }
    Text(
        line.text.text(), color = color, modifier = Modifier.fillMaxWidth().heightIn(min = 22.dp).semantics { liveRegionPolite() },
        fontWeight = if (line.kind == LineKind.IDLE) FontWeight.Normal else FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge,
    )
}

// <details>: a row that opens and closes its content.
@Composable
fun Disclosure(title: String, open: Boolean, onToggle: () -> Unit, content: @Composable () -> Unit) {
    val c = WebastoColors.current
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(role = Role.Button, onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(title, color = c.muted, style = MaterialTheme.typography.bodyMedium)
            Icon(OverviewIcons.Chevron, null, Modifier.size(22.dp).rotate(if (open) 180f else 0f), tint = c.muted)
        }
        AnimatedVisibility(open) { Column(Modifier.fillMaxWidth()) { content() } }
    }
}
