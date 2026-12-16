package dev.webasto.app

import androidx.annotation.StringRes
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import webasto.protocol.Status

// Dial, presets and ring of the Klima tab (pwa/app.js "climate controls", pwa/util.js PRESETS).
// The firmware accepts a target of 10..24 degC and a duration of 10..480 min; anything else answers Unsupported.
object ClimateLogic {
    const val MIN_C = 10
    const val MAX_C = 24
    const val MIN_MIN = 10
    const val MAX_MIN = 480
    const val STEP_MIN = 10
    const val DEFAULT_C = 20
    const val DEFAULT_MIN = 120
    val DURATIONS = listOf(60, 120, 240, 480)

    class Preset(val id: String, @StringRes val label: Int, val targetC: Int, val durationMin: Int)

    val PRESETS = listOf(
        Preset("comfort", R.string.preset_comfort, 21, 240),
        Preset("eco", R.string.preset_eco, 16, 480),
        Preset("frost", R.string.preset_frost, 10, 480),
    )

    fun clampTarget(v: Int): Int = v.coerceIn(MIN_C, MAX_C)

    // A stored or typed value to a valid one; 0 or nothing gives the default (+store('target') || 20).
    fun targetOrDefault(v: Int): Int = if (v == 0) DEFAULT_C else clampTarget(v)

    // Rounded to a multiple of 10 and kept inside 10..480.
    fun snapDuration(min: Int): Int = (Math.round(min / STEP_MIN.toDouble()).toInt() * STEP_MIN).coerceIn(MIN_MIN, MAX_MIN)

    fun durationOrDefault(v: Int): Int = if (v == 0) DEFAULT_MIN else snapDuration(v)

    fun matchPreset(targetC: Int, durationMin: Int): String? = PRESETS.firstOrNull { it.targetC == targetC && it.durationMin == durationMin }?.id

    fun presetLabel(p: Preset): Phrase = phrase(R.string.preset_fmt, phrase(p.label), p.targetC, Math.round(p.durationMin / 60.0).toInt())

    // "2 h" for whole hours, else "1 h 30 min" (setDuration).
    fun durationLabel(min: Int, fmt: LiveFormat): Phrase = if (min % 60 != 0) fmt.duration(min) else phrase(R.string.dur_h, min / 60)

    // The dial runs from 150 degrees clockwise over 240 degrees (A0 and SWEEP of the PWA).
    const val A0 = 150.0
    const val SWEEP = 240.0

    fun dialAngle(targetC: Int): Double = A0 + SWEEP * (clampTarget(targetC) - MIN_C) / (MAX_C - MIN_C)

    // Point on the dial of radius r around the center (cx, cy) for an angle in degrees.
    fun polar(angle: Double, r: Double, cx: Double = 100.0, cy: Double = 100.0): Pair<Double, Double> {
        val a = angle * PI / 180
        return (cx + r * cos(a)) to (cy + r * sin(a))
    }

    // Target for a touch at (dx, dy) relative to the dial center. The gap at the bottom snaps to the nearer end.
    fun dialValue(dx: Double, dy: Double): Int {
        var d = ((atan2(dy, dx) * 180 / PI) - A0 + 720) % 360
        if (d > SWEEP) d = if (d > SWEEP + (360 - SWEEP) / 2) 0.0 else SWEEP
        return MIN_C + Math.round(d / SWEEP * (MAX_C - MIN_C)).toInt()
    }
}

// Ring and texts of the running session (renderStatus in pwa/app.js).
class ClimateView(
    val active: Boolean,
    val stateText: Phrase,
    val subText: Phrase,
    // share of the session that is left, 0..1
    val fraction: Float,
    val ringValue: Phrase,
    val ringLabel: Phrase,
    val ringDescription: Phrase,
)

fun climateView(s: Status, sum: Summary, nowMs: Long, fmt: LiveFormat): ClimateView {
    val rem = s.climateActive && s.remainingMin > 0
    val sub = mutableListOf<Phrase>()
    sum.target?.let { sub.add(phrase(R.string.climate_target_sub, it)) }
    if (rem) sub.add(phrase(R.string.climate_until, fmt.clock(nowMs + s.remainingMin * 60_000L)))
    val dur = s.durationMin
    return ClimateView(
        active = s.climateActive,
        stateText = if (s.climateActive) sum.title else phrase(R.string.climate_none),
        subText = if (s.climateActive) Phrase.Join(", ", sub) else phrase(R.string.climate_choose),
        fraction = if (rem && dur > 0) (s.remainingMin.toFloat() / dur).coerceIn(0f, 1f) else 0f,
        ringValue = if (rem) phrase(R.string.ring_hours, fmt.hm(s.remainingMin)) else plain(LiveFormat.NONE),
        ringLabel = phrase(if (rem) R.string.ring_left else R.string.ring_off),
        ringDescription = if (rem) phrase(R.string.ring_desc, fmt.duration(s.remainingMin)) else phrase(R.string.climate_none),
    )
}

// The command for the buttons, from values that are valid by construction.
fun climateStartCmd(targetC: Int, durationMin: Int): Cmd =
    Cmd.climateSet(ClimateLogic.clampTarget(targetC), ClimateLogic.snapDuration(durationMin))
