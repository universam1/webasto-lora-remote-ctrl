package dev.webasto.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import webasto.protocol.ChartPoint
import webasto.protocol.Phase
import webasto.protocol.Role
import webasto.protocol.Status

// The cards of the overview, in the order of the PWA: connection, hero, error, values, command line.

@Composable
fun ConnectionCard(live: Live, view: ConnView, status: Status?, onConnect: () -> Unit, onDisconnect: () -> Unit) {
    val c = WebastoColors.current
    var guide by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(view.openGuide) { if (view.openGuide) guide = true }
    WebastoCard(spacing = 8.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(deviceName(live.info, live.demo).text(), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
                MutedText(deviceLine(live.info).text())
            }
            ConnChip(view)
        }
        if (view.showConnect || view.showRetry || view.showDisconnect) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                when {
                    view.showDisconnect -> SecondaryButton(stringId(R.string.btn_disconnect), onClick = onDisconnect)
                    view.showRetry -> SecondaryButton(stringId(R.string.btn_search_again), onClick = onConnect)
                    else -> PrimaryButton(stringId(R.string.btn_connect), onClick = onConnect)
                }
            }
        }
        if (live.info?.role == Role.SENDER && status != null) MutedText(linkAgeText(status).text())
        view.message?.let { Text(it.text(), color = c.err, style = MaterialTheme.typography.bodyMedium) }
        if (!view.connected) {
            Disclosure(stringId(R.string.pair_title), guide, { guide = !guide }) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for ((i, id) in listOf(R.string.pair_1, R.string.pair_2, R.string.pair_3).withIndex()) {
                        Text("${i + 1}. ${stringId(id)}", style = MaterialTheme.typography.bodyMedium)
                    }
                    MutedText(stringId(R.string.pair_wrong))
                }
            }
        }
    }
}

@Composable
fun stringId(id: Int): String = phrase(id).text()

private fun heroBg(kind: HeroKind, c: WebastoColors): Color = when (kind) {
    HeroKind.HEATING -> c.tileHeat
    HeroKind.RUNON -> c.tileRun
    HeroKind.VENT -> c.tileVent
    HeroKind.ERROR -> c.tileErr
    HeroKind.OFF, HeroKind.UNKNOWN -> c.tileOff
}

// radial-gradient(140% 85% at 50% 135%, glow, glow-2 38%, transparent 70%) of .hero[data-kind=heating]
private fun DrawScope.drawGlow(glow: Color, glow2: Color, k: Float) {
    val rx = size.width * 1.4f
    val ry = size.height * .85f
    withTransform({ translate(size.width * .5f, size.height * 1.35f); scale(1f, ry / rx, Offset.Zero) }) {
        drawCircle(
            Brush.radialGradient(
                0f to glow.copy(alpha = glow.alpha * k), .38f to glow2.copy(alpha = glow2.alpha * k), .7f to Color.Transparent,
                center = Offset.Zero, radius = rx,
            ),
            radius = rx, center = Offset.Zero,
        )
    }
}

// The big tile: interior temperature against the target, the curve, the state in one sentence and the two buttons.
@Composable
fun HeroTile(
    sum: Summary?, sub: Phrase?, loading: Boolean, trend: List<ChartPoint>, now: State<Long>,
    reason: Phrase?, enabled: Boolean, fmt: LiveFormat, onHeat: () -> Unit, onStop: () -> Unit,
) {
    val c = WebastoColors.current
    val kind = sum?.kind ?: HeroKind.UNKNOWN
    val bg by animateColorAsState(heroBg(kind, c), tween(600), label = "heroBg")
    val fg by animateColorAsState(if (kind == HeroKind.ERROR) c.tileErrText else c.tileText, tween(600), label = "heroFg")
    val glow by animateFloatAsState(if (kind == HeroKind.HEATING) 1f else 0f, tween(600), label = "heroGlow")
    val breathe = if (loading) {
        rememberInfiniteTransition(label = "breathe").animateFloat(1f, .6f, infiniteRepeatable(tween(750), RepeatMode.Reverse), label = "b").value
    } else 1f
    val interior = animatedNumber(sum?.interior)
    val shape = RoundedCornerShape(WebastoDims.heroRadius)
    Column(
        Modifier.fillMaxWidth().alpha(breathe).clip(shape).background(bg)
            .drawBehind { if (glow > 0f) drawGlow(c.glow, c.glow2, glow) }
            .padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 16.dp),
    ) {
        if (interior != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                Column {
                    Row(verticalAlignment = Alignment.Top) {
                        Text(fmt.num(interior, 1), style = WebastoType.hero, color = fg)
                        Text("°C", style = WebastoType.heroUnit, color = fg.copy(alpha = .7f), modifier = Modifier.padding(start = 4.dp, top = 9.dp))
                    }
                    Text(stringId(R.string.hero_inside), color = fg.copy(alpha = .75f), style = MaterialTheme.typography.bodyLarge)
                }
                sum?.target?.let { t ->
                    Column(Modifier.padding(bottom = 6.dp), horizontalAlignment = Alignment.End) {
                        Text(stringId(R.string.hero_target), color = fg.copy(alpha = .75f), style = MaterialTheme.typography.bodyMedium)
                        Text("$t °C", style = WebastoType.target, color = fg)
                    }
                }
            }
            OverviewSpark(
                trend, now, TrendBuffer.WINDOW_MS, if (kind == HeroKind.HEATING) c.ember else c.s1, 34.dp,
                Modifier.padding(top = 6.dp),
            )
        }
        Row(
            Modifier.padding(top = if (interior != null) 12.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StateIcon(kind, if (kind == HeroKind.ERROR) c.tileErrText else c.tileIcon)
            Column(Modifier.weight(1f)) {
                Text(
                    sum?.title?.text() ?: stringId(R.string.hero_no_data),
                    style = if (interior != null) WebastoType.state else WebastoType.state.copy(fontSize = 30.sp), color = fg,
                )
                Text(
                    sub?.text() ?: stringId(R.string.hero_no_data_sub), color = fg.copy(alpha = .85f),
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.2.sp),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton(stringId(R.string.btn_heat), Modifier.weight(1f).heightIn(min = 52.dp), enabled, onHeat)
            OutlinedButton(
                onStop, Modifier.weight(1f).heightIn(min = 52.dp), enabled, RoundedCornerShape(WebastoDims.buttonRadius),
                colors = ButtonDefaults.outlinedButtonColors(containerColor = c.card, contentColor = c.err, disabledContainerColor = c.card, disabledContentColor = c.err.copy(alpha = .45f)),
                border = BorderStroke(1.dp, if (enabled) c.err else c.err.copy(alpha = .45f)),
            ) { Text(stringId(R.string.btn_off), style = MaterialTheme.typography.labelLarge) }
        }
        reason?.let { Text(it.text(), color = fg.copy(alpha = .8f), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp)) }
    }
}

// Flame while heating or running on, fan while ventilating, power symbol when off, warning on an error.
@Composable
private fun StateIcon(kind: HeroKind, tint: Color) {
    val c = WebastoColors.current
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        IconLayer(OverviewIcons.Flame, kind == HeroKind.HEATING || kind == HeroKind.RUNON, if (kind == HeroKind.HEATING) c.ember else tint, flicker = kind == HeroKind.HEATING)
        IconLayer(OverviewIcons.Fan, kind == HeroKind.VENT, tint, spin = kind == HeroKind.VENT)
        IconLayer(OverviewIcons.Power, kind == HeroKind.OFF || kind == HeroKind.UNKNOWN, tint, shown = .55f)
        IconLayer(OverviewIcons.Warn, kind == HeroKind.ERROR, tint)
    }
}

@Composable
private fun IconLayer(icon: ImageVector, visible: Boolean, tint: Color, shown: Float = 1f, flicker: Boolean = false, spin: Boolean = false) {
    val a by animateFloatAsState(if (visible) shown else 0f, tween(400), label = "iconA")
    val sc by animateFloatAsState(if (visible) 1f else .6f, tween(400), label = "iconS")
    var f = 0f
    var rot = 0f
    if (visible && (flicker || spin)) {
        val t = rememberInfiniteTransition(label = "icon")
        if (flicker) f = t.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = EaseInOut), RepeatMode.Reverse), label = "f").value
        if (spin) rot = t.animateFloat(0f, 360f, infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "r").value
    }
    Icon(
        icon, null, Modifier.size(32.dp).graphicsLayer {
            alpha = a
            scaleX = sc * (1f + .12f * f)
            scaleY = sc * (1f + .18f * f)
            rotationZ = rot + if (flicker) -2f + 4f * f else 0f
            transformOrigin = TransformOrigin(.5f, if (flicker) .9f else .5f)
        },
        tint = tint,
    )
}

// .banner.err.errbox
@Composable
fun ErrorBox(s: Status, fmt: LiveFormat) {
    val c = WebastoColors.current
    val info = errorInfo(s.errorCode)
    val extra = buildList {
        if (s.errorStored) add(stringId(R.string.err_stored))
        if (s.kl30Lost) add(stringId(R.string.err_kl30))
    }.joinToString(", ")
    Row(
        Modifier.fillMaxWidth().background(c.err, RoundedCornerShape(14.dp)).padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(OverviewIcons.Warn, null, Modifier.size(22.dp), tint = c.onErr)
        Column {
            Text(info.title.text(), color = c.onErr, style = MaterialTheme.typography.titleMedium)
            Text(info.help.text(), color = c.onErr, style = MaterialTheme.typography.bodyLarge)
            if (extra.isNotEmpty()) Text(extra, color = c.onErr, style = MaterialTheme.typography.bodySmall)
        }
    }
}

// One row of the values card: label left, value right, an optional second line and curve.
@Composable
private fun Kv(label: String, value: String, sub: String? = null, spark: (@Composable () -> Unit)? = null, divider: Boolean = true) {
    val c = WebastoColors.current
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = c.muted, style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.8.sp), modifier = Modifier.weight(1f))
            Text(value, style = WebastoType.value, color = c.text)
        }
        if (!sub.isNullOrEmpty()) {
            Text(sub, color = c.muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.End)
        }
        spark?.invoke()
        Box(Modifier.padding(top = 6.dp)) { if (divider) HorizontalDivider(color = c.grid) }
    }
}

@Composable
private fun KvHeading(text: String, first: Boolean = false) {
    Text(
        text.uppercase(), color = WebastoColors.current.muted,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = .5.sp),
        modifier = Modifier.padding(top = if (first) 2.dp else 14.dp),
    )
}

// Outside, batteries, heater power, fuel of the run, solar, and "Weitere Werte" with the heater and the vehicle.
@Composable
fun ValuesCard(
    s: Status?, sender: Boolean, samples: List<webasto.protocol.HistorySample>, lastCmd: Phrase?, now: State<Long>, fmt: LiveFormat,
) {
    val c = WebastoColors.current
    var more by rememberSaveable { mutableStateOf(false) }
    val none = LiveFormat.NONE
    val burning = s?.phase == Phase.HEATING
    fun spark(color: Color, f: (webasto.protocol.HistorySample) -> Double?): @Composable () -> Unit = {
        OverviewSpark(sparkPoints(samples, f), now, TrendBuffer.WINDOW_MS, color, 22.dp, Modifier.padding(top = 2.dp))
    }
    WebastoCard(spacing = 0.dp) {
        val outside = animatedNumber(s?.outside)
        Kv(stringId(R.string.val_outside), outside?.let { fmt.num(it, 1) + " °C" } ?: none)
        val starter = animatedNumber(s?.starterV)
        Kv(stringId(R.string.val_starter), starter?.let { fmt.num(it, 1) + " V" } ?: none, spark = spark(c.s1) { it.starterV })
        val power = animatedNumber(if (s == null) null else if (burning) s.powerW / 1000.0 else 0.0)
        Kv(
            stringId(R.string.val_power), if (power == null) none else if (burning) fmt.num(power, 1) + " kW" else stringId(R.string.val_power_off),
            spark = spark(c.s2) { it.powerW?.let { w -> w / 1000.0 } },
        )
        Kv(
            stringId(if (burning) R.string.val_fuel_this else R.string.val_fuel_last),
            if (s != null && s.fuelUsedMl != 0) fmt.int(s.fuelUsedMl) + " ml" else none,
            sub = if (s != null && burning) fmt.num(s.fuelRateLph, 2) + " l/h" else null,
        )
        val sol = s?.solar
        if (s != null && sol != null) {
            val board = animatedNumber(s.boardV)
            Kv(stringId(R.string.val_board), board?.let { fmt.num(it, 2) + " V" } ?: none, spark = spark(c.s3) { it.boardV })
            Kv(
                stringId(R.string.val_solar), sol.pvW?.let { fmt.int(it) + " W" } ?: none,
                sub = sol.yieldWh?.let { phrase(R.string.val_solar_yield, fmt.int(it)).text() },
            )
            Kv(stringId(R.string.val_solar_current), sol.currentA?.let { fmt.signed(it) + " A" } ?: none)
            Kv(stringId(R.string.val_charger), sol.state?.let { solarStateText(it).text() } ?: none)
            sol.error?.takeIf { it != 0 }?.let { Kv(stringId(R.string.val_charger_error), phrase(R.string.val_charger_error_n, it).text()) }
        }
        Disclosure(stringId(R.string.more_values), more, { more = !more }) {
            Column(Modifier.fillMaxWidth()) {
                KvHeading(stringId(R.string.more_heater), first = true)
                Kv(stringId(R.string.val_coolant), s?.coolant?.let { fmt.num(it, 1) + " °C" } ?: none)
                Kv(stringId(R.string.val_transport), if (s == null) none else stringId(if (s.transportHealthy) R.string.transport_ok else R.string.transport_bad))
                Kv(stringId(R.string.val_last_cmd), lastCmd?.text() ?: none, divider = false)
                KvHeading(stringId(R.string.more_vehicle))
                Kv(stringId(R.string.val_ignition), if (s == null) none else stringId(if (s.ignitionOn) R.string.overview_on else R.string.overview_off))
                Kv(stringId(R.string.val_odometer), s?.odometerKm?.let { fmt.int(it) + " km" } ?: none, divider = sender)
                if (sender) {
                    MutedText(stringId(R.string.rx_hint), Modifier.padding(top = 8.dp, bottom = 2.dp))
                } else if (s != null) {
                    val v = vehicleText(s, fmt)
                    Kv(stringId(R.string.val_engine), v.engine.text())
                    Kv(stringId(R.string.val_engine_coolant), v.engineCoolant.text())
                    Kv(stringId(R.string.val_speed), v.speed.text())
                    Kv(stringId(R.string.val_gear), v.gear.text())
                    Kv(stringId(R.string.val_reverse), v.reverse.text())
                    Kv(stringId(R.string.val_pedals), v.pedals.text())
                    Kv(stringId(R.string.val_door), v.door.text())
                    Kv(stringId(R.string.val_low_beam), v.lowBeam.text())
                    Kv(stringId(R.string.val_blower), v.blower.text())
                    Kv(stringId(R.string.val_tank), v.fuel.text(), divider = false)
                }
            }
        }
    }
}

// Last command with its stages, the age of the data, Teilen and Abfragen.
@Composable
fun CommandCard(line: CmdLine, live: Live, now: State<Long>, fmt: LiveFormat, canQuery: Boolean, onShare: () -> Unit, onQuery: () -> Unit) {
    WebastoCard(spacing = 10.dp) {
        LiveCmdLine(line)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            val st = live.status
            MutedText(
                if (st == null) phrase(R.string.age_none).text() else phrase(R.string.age_updated, fmt.ago(now.value - st.receivedAtMs)).text(),
                Modifier.weight(1f),
            )
            if (st != null) GhostButton(stringId(R.string.btn_share), onClick = onShare)
            SecondaryButton(stringId(R.string.btn_query), enabled = canQuery, onClick = onQuery)
        }
    }
}

// The sheet "Heizung ausschalten?" before Aus while the heater runs.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StopSheet(phase: Phrase, onOk: () -> Unit, onCancel: () -> Unit) {
    val c = WebastoColors.current
    ModalBottomSheet(onDismissRequest = onCancel, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = c.card, contentColor = c.text) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CardTitle(stringId(R.string.stop_title))
            MutedText(phrase(R.string.stop_text, phase).text())
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton(stringId(R.string.stop_cancel), Modifier.weight(1f), onClick = onCancel)
                Button(
                    onOk, Modifier.weight(1f).heightIn(min = WebastoDims.buttonHeight), shape = RoundedCornerShape(WebastoDims.buttonRadius),
                    colors = ButtonDefaults.buttonColors(containerColor = c.err, contentColor = c.onErr),
                ) { Text(stringId(R.string.stop_ok), style = MaterialTheme.typography.labelLarge) }
            }
        }
    }
}
