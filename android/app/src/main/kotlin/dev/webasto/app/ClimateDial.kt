package dev.webasto.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The target dial: an arc of 240 degrees from 10 to 24 degC, a knob that follows the finger, and minus and plus below.
@Composable
fun ClimateDial(target: Int, onTarget: (Int) -> Unit) {
    val c = WebastoColors.current
    val current = rememberUpdatedState(onTarget)
    val desc = stringId(R.string.target_title)
    val valueText = phrase(R.string.target_value, target).text()
    BoxWithConstraints(Modifier.fillMaxWidth().widthIn(max = 300.dp)) {
        val unit = maxWidth / 200f
        val density = LocalDensity.current
        Box(Modifier.fillMaxWidth().aspectRatio(200f / 170f)) {
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            fun touch(p: Offset) {
                                val k = 200f / size.width
                                current.value(ClimateLogic.dialValue((p.x * k - 100f).toDouble(), (p.y * k - 100f).toDouble()))
                            }
                            touch(down.position)
                            down.consume()
                            do {
                                val ev = awaitPointerEvent()
                                ev.changes.firstOrNull { it.pressed }?.let { touch(it.position); it.consume() }
                            } while (ev.changes.any { it.pressed })
                        }
                    }
                    .semantics {
                        contentDescription = desc
                        stateDescription = valueText
                        progressBarRangeInfo = ProgressBarRangeInfo(target.toFloat(), ClimateLogic.MIN_C.toFloat()..ClimateLogic.MAX_C.toFloat(), ClimateLogic.MAX_C - ClimateLogic.MIN_C - 1)
                        setProgress { v -> current.value(ClimateLogic.clampTarget(Math.round(v))); true }
                    },
            ) {
                val s = size.width / 200f
                val r = 80f * s
                val topLeft = Offset(100f * s - r, 100f * s - r)
                val arc = Size(2 * r, 2 * r)
                val stroke = Stroke(14f * s, cap = StrokeCap.Round)
                drawArc(c.grid, ClimateLogic.A0.toFloat(), ClimateLogic.SWEEP.toFloat(), false, topLeft, arc, style = stroke)
                val a = ClimateLogic.dialAngle(target)
                drawArc(c.accent, ClimateLogic.A0.toFloat(), (a - ClimateLogic.A0).toFloat(), false, topLeft, arc, style = stroke)
                val (kx, ky) = ClimateLogic.polar(a, 80.0)
                val k = Offset(kx.toFloat() * s, ky.toFloat() * s)
                drawCircle(c.card, 13f * s, k)
                drawCircle(c.accent, 13f * s, k, style = Stroke(4f * s))
            }
            Column(Modifier.align(Alignment.TopCenter).offset(y = unit * 52), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("$target", color = c.text, fontWeight = FontWeight.Bold, fontSize = with(density) { (46 * unit.toPx()).toSp() }, lineHeight = with(density) { (50 * unit.toPx()).toSp() })
                Text("°C", color = c.muted, fontSize = with(density) { (15 * unit.toPx()).toSp() })
            }
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(64.dp)) {
                StepButton(OverviewIcons.Minus, stringId(R.string.target_dec), target > ClimateLogic.MIN_C) { onTarget(target - 1) }
                StepButton(OverviewIcons.Plus, stringId(R.string.target_inc), target < ClimateLogic.MAX_C) { onTarget(target + 1) }
            }
        }
    }
}

@Composable
private fun StepButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, enabled: Boolean, onClick: () -> Unit) {
    val c = WebastoColors.current
    IconButton(
        onClick, Modifier.size(48.dp).alpha(if (enabled) 1f else .45f).background(c.card, CircleShape).border(BorderStroke(1.dp, c.border), CircleShape),
        enabled = enabled,
    ) { Icon(icon, description, Modifier.size(22.dp), tint = c.text) }
}

// A choice chip: filled with the accent when it is the current one.
@Composable
fun ClimateChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val c = WebastoColors.current
    val shape = RoundedCornerShape(22.dp)
    Box(
        Modifier.heightIn(min = 44.dp)
            .background(if (selected) c.accent else c.card, shape)
            .border(1.dp, if (selected) c.accent else c.border, shape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (selected) c.accentText else c.text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium))
    }
}

// The remaining time of the running session as a ring with the state beside it.
@Composable
fun ClimateRing(view: ClimateView?) {
    val c = WebastoColors.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        val desc = (view?.ringDescription ?: phrase(R.string.climate_none)).text()
        Box(Modifier.size(112.dp).semantics { contentDescription = desc }, contentAlignment = Alignment.Center) {
            val frac = view?.fraction ?: 0f
            Canvas(Modifier.fillMaxSize()) {
                val w = 10f * size.width / 120f
                val inset = 60f * size.width / 120f - 52f * size.width / 120f
                val tl = Offset(inset, inset)
                val sz = Size(size.width - 2 * inset, size.height - 2 * inset)
                drawArc(c.grid, 0f, 360f, false, tl, sz, style = Stroke(w))
                if (frac > 0f) drawArc(c.accent, -90f, 360f * frac, false, tl, sz, style = Stroke(w, cap = StrokeCap.Round))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text((view?.ringValue ?: plain(LiveFormat.NONE)).text(), color = c.text, fontWeight = FontWeight.Bold, fontSize = 20.8.sp)
                Text((view?.ringLabel ?: phrase(R.string.ring_off)).text(), color = c.muted, fontSize = 11.5.sp)
            }
        }
        Column(Modifier.weight(1f)) {
            Text((view?.stateText ?: phrase(R.string.climate_none)).text(), color = c.text, fontWeight = FontWeight.Bold, fontSize = 20.8.sp)
            MutedText((view?.subText ?: phrase(R.string.climate_choose)).text())
        }
    }
}
