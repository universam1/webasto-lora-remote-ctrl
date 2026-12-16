package dev.webasto.app

import webasto.protocol.ClimateState
import webasto.protocol.ErrorCode
import webasto.protocol.Phase
import webasto.protocol.SolarState
import webasto.protocol.Status

// The texts of the status, ported from pwa/util.js (stateSummary, shareText, vehicleText, errorInfo) and pwa/parser.js
// (phase, result and solar state texts). They return phrases; LiveFormat supplies the numbers.

enum class HeroKind { UNKNOWN, OFF, HEATING, RUNON, VENT, ERROR }

class Summary(
    val kind: HeroKind,
    val title: Phrase,
    val sub: Phrase,
    val flags: List<Phrase>,
    // null without a valid sensor value
    val interior: Double?,
    // only while a climate session runs
    val target: Int?,
)

class ErrorInfo(val title: Phrase, val help: Phrase)

private val ERRORS = mapOf(
    ErrorCode.LOW_BOARD_BATTERY to (R.string.err_1_title to R.string.err_1_help),
    ErrorCode.LOW_FUEL to (R.string.err_2_title to R.string.err_2_help),
    ErrorCode.HEATER_DEFECT to (R.string.err_3_title to R.string.err_3_help),
    ErrorCode.CRASH to (R.string.err_4_title to R.string.err_4_help),
    ErrorCode.OTHER to (R.string.err_5_title to R.string.err_5_help),
    ErrorCode.OVERHEAT to (R.string.err_6_title to R.string.err_6_help),
    ErrorCode.NOT_ADOPTED to (R.string.err_8_title to R.string.err_8_help),
    ErrorCode.UNSUPPORTED to (R.string.err_9_title to R.string.err_9_help),
    ErrorCode.NO_BUS to (R.string.err_10_title to R.string.err_10_help),
)

fun errorInfo(code: Int): ErrorInfo = ERRORS[code]?.let { ErrorInfo(phrase(it.first), phrase(it.second)) }
    ?: ErrorInfo(if (code != 0) phrase(R.string.err_n_title, code) else phrase(R.string.err_plain_title), phrase(R.string.err_generic_help))

private val PHASE = intArrayOf(R.string.phase_0, R.string.phase_1, R.string.phase_2, R.string.phase_3, R.string.phase_4, R.string.phase_5)

fun phaseText(phase: Int): Phrase = phrase(PHASE.getOrElse(phase) { R.string.phase_0 })

private val RESULT = intArrayOf(
    R.string.result_0, R.string.result_1, R.string.result_2, R.string.result_3, R.string.result_4,
    R.string.result_5, R.string.result_6, R.string.result_7, R.string.result_8, R.string.result_9,
)
private val STAGE = intArrayOf(R.string.stage_0, R.string.stage_1, R.string.stage_2, R.string.stage_3, R.string.stage_4)

fun resultText(code: Int): Phrase = if (code in RESULT.indices) phrase(RESULT[code]) else phrase(R.string.result_n, code)

fun stageText(stage: Int): Phrase = if (stage in STAGE.indices) phrase(STAGE[stage]) else phrase(R.string.stage_n, stage)

private val SOLAR_STATE = mapOf(
    SolarState.OFF to R.string.solar_state_0, SolarState.LOW_POWER to R.string.solar_state_1, SolarState.FAULT to R.string.solar_state_2,
    SolarState.BULK to R.string.solar_state_3, SolarState.ABSORPTION to R.string.solar_state_4, SolarState.FLOAT to R.string.solar_state_5,
    SolarState.STORAGE to R.string.solar_state_6, SolarState.EQUALIZE to R.string.solar_state_7, SolarState.INVERTING to R.string.solar_state_9,
    SolarState.POWER_SUPPLY to R.string.solar_state_11, SolarState.STARTING_UP to R.string.solar_state_245,
    SolarState.REPEATED_ABSORPTION to R.string.solar_state_247, SolarState.RECONDITION to R.string.solar_state_248,
    SolarState.BATTERY_SAFE to R.string.solar_state_249, SolarState.EXTERNAL_CONTROL to R.string.solar_state_252,
)

fun solarStateText(code: Int): Phrase = SOLAR_STATE[code]?.let { phrase(it) } ?: phrase(R.string.solar_state_n, code)

private val IDLE = mapOf(
    ClimateState.IDLE to R.string.state_idle_1, ClimateState.STARTING to R.string.state_idle_2, ClimateState.HEATER_RUNNING to R.string.state_idle_3,
    ClimateState.PAUSE to R.string.state_idle_4, ClimateState.SENSOR_FAULT to R.string.state_idle_5,
    ClimateState.LOW_BOARD_BATTERY to R.string.state_idle_6, ClimateState.FAILED to R.string.state_idle_7,
)
private val HINT = mapOf(
    ClimateState.PAUSE to R.string.state_hint_4, ClimateState.SENSOR_FAULT to R.string.state_hint_5,
    ClimateState.LOW_BOARD_BATTERY to R.string.state_hint_6, ClimateState.FAILED to R.string.state_hint_7,
)

// One consistent description of the state for the overview and the climate tab. nowMs dates "Klima bis".
// The firmware starts a heating run when the interior falls below the target (hysteresis 0).
fun stateSummary(s: Status, nowMs: Long?, fmt: LiveFormat): Summary {
    val hasErr = s.errorCode != 0 || s.phase == Phase.ERROR
    val kind = if (hasErr) HeroKind.ERROR else when (s.phase) {
        Phase.OFF -> HeroKind.OFF
        Phase.HEATING -> HeroKind.HEATING
        Phase.RUN_ON -> HeroKind.RUNON
        Phase.VENTILATING -> HeroKind.VENT
        else -> HeroKind.UNKNOWN
    }
    val climate = s.climateActive
    val target = if (climate) s.targetC else null
    val title = when {
        hasErr -> errorInfo(s.errorCode).title
        kind == HeroKind.HEATING -> if (s.auxRunning) phrase(R.string.state_aux) else phaseText(Phase.HEATING)
        kind == HeroKind.RUNON -> phaseText(Phase.RUN_ON)
        kind == HeroKind.VENT -> phaseText(Phase.VENTILATING)
        kind == HeroKind.OFF -> if (climate) phrase(IDLE[s.climateStatus] ?: R.string.state_climate_waits) else phaseText(Phase.OFF)
        else -> phaseText(Phase.UNKNOWN)
    }
    val sub = mutableListOf<Phrase>()
    if (kind == HeroKind.RUNON) sub.add(phrase(R.string.state_waterpump))
    if (kind == HeroKind.HEATING && s.auxRunning) sub.add(phrase(R.string.state_aux_sub))
    if (climate) {
        if (kind == HeroKind.OFF) HINT[s.climateStatus]?.let { sub.add(phrase(it)) }
        if (kind == HeroKind.OFF && s.climateStatus == ClimateState.IDLE && target != null) sub.add(phrase(R.string.state_starts_below, target))
        if (s.remainingMin > 0 && nowMs != null) sub.add(phrase(R.string.state_climate_until, fmt.clock(nowMs + s.remainingMin * 60_000L)))
    }
    val flags = mutableListOf<Phrase>()
    if (s.assumed) flags.add(phrase(R.string.flag_assumed))
    if (s.stale) flags.add(phrase(R.string.flag_stale))
    if (!s.busAwake && !hasErr) flags.add(phrase(R.string.flag_bus_asleep))
    val interior = if (s.interiorValid) s.interior else null
    return Summary(kind, title, Phrase.Join(", ", sub), flags, interior, target)
}

// Texts under the hero: "Klima bis 21:30. Daten angenommen, veraltet".
fun heroSub(sum: Summary): Phrase {
    val parts = mutableListOf<Phrase>()
    if (!sum.sub.isEmpty()) parts.add(sum.sub)
    if (sum.flags.isNotEmpty()) parts.add(phrase(R.string.data_flags, Phrase.Join(", ", sum.flags)))
    return Phrase.Join(". ", parts)
}

private fun Phrase.isEmpty() = (this is Phrase.Join && parts.isEmpty()) || (this is Phrase.Plain && text.isEmpty())

// Status summary for the share sheet.
fun shareText(s: Status, nowMs: Long?, fmt: LiveFormat): Phrase {
    val parts = mutableListOf<Phrase>()
    val phase = if (s.auxRunning) phrase(R.string.state_aux) else phaseText(s.phase)
    parts.add(phrase(R.string.share_head, phase))
    if (s.errorCode != 0) parts.add(phrase(R.string.share_error, errorInfo(s.errorCode).title))
    s.interior?.let { parts.add(phrase(R.string.share_inside, fmt.num(it))) }
    s.outside?.let { parts.add(phrase(R.string.share_outside, fmt.num(it))) }
    s.coolant?.let { parts.add(phrase(R.string.share_coolant, fmt.num(it))) }
    if (s.phase == Phase.HEATING) parts.add(phrase(R.string.share_power, fmt.num(s.powerW / 1000.0, 1)))
    s.starterV?.let { parts.add(phrase(R.string.share_starter, fmt.num(it))) }
    s.boardV?.let { parts.add(phrase(R.string.share_board, fmt.num(it))) }
    if (s.climateActive && s.remainingMin > 0) parts.add(phrase(R.string.share_climate, s.targetC, fmt.hm(s.remainingMin)))
    if (nowMs != null) parts.add(phrase(R.string.share_asof, fmt.clock(nowMs)))
    return Phrase.Join(" · ", parts)
}

// Vehicle values from the Komfort-CAN (receiver only). null = unknown, shown as "-".
class VehicleText(
    val engine: Phrase, val engineCoolant: Phrase, val speed: Phrase, val gear: Phrase, val reverse: Phrase,
    val pedals: Phrase, val door: Phrase, val lowBeam: Phrase, val blower: Phrase, val fuel: Phrase,
)

private val DASH = plain(LiveFormat.NONE)

private fun yesNo(v: Boolean?, yes: Int, no: Int): Phrase = if (v == null) DASH else phrase(if (v) yes else no)

private fun gearText(s: Status): Phrase {
    if (s.reverseGear == true) return phrase(R.string.veh_reverse_gear)
    val g = s.gear ?: return DASH
    if (g in 1..3) return phrase(R.string.veh_gear_n, g)
    if (g == webasto.protocol.Gear.HIGHER) return phrase(R.string.veh_gear_higher)
    if (s.speedKmh != null && s.speedKmh!! <= 5) return phrase(R.string.veh_stationary)
    if (s.clutchPressed == true) return phrase(R.string.veh_clutch_in)
    return phrase(R.string.veh_not_detected)
}

fun vehicleText(s: Status, fmt: LiveFormat): VehicleText {
    val rpm = s.rpm?.let { phrase(R.string.veh_rpm, it.toString()) }
    val engine = when {
        s.engineRunning == true -> if (rpm != null) phrase(R.string.veh_running_rpm, rpm) else phrase(R.string.veh_running)
        s.engineRunning == false -> phrase(R.string.overview_off)
        rpm != null -> rpm
        else -> DASH
    }
    val pedals = if (s.clutchPressed == null) DASH else {
        val p = mutableListOf<Phrase>()
        if (s.clutchPressed == true) p.add(phrase(R.string.veh_clutch))
        if (s.brakePressed == true) p.add(phrase(R.string.veh_brake))
        if (p.isEmpty()) phrase(R.string.veh_not_pressed) else phrase(R.string.veh_pressed, Phrase.Join(", ", p))
    }
    // the firmware reports the blower only with the ignition on (0x5E1 reads "on" with the key off too)
    val blower = when {
        s.cabinBlowerOn != null -> phrase(if (s.cabinBlowerOn == true) R.string.overview_on else R.string.overview_off)
        s.driverDoorOpen != null && !s.ignitionOn -> phrase(R.string.veh_ignition_only)
        else -> DASH
    }
    return VehicleText(
        engine = engine,
        engineCoolant = s.engineCoolant?.let { plain(fmt.num(it, 1) + " °C") } ?: DASH,
        speed = s.speedKmh?.let { plain(fmt.num(it, 0) + " km/h") } ?: DASH,
        gear = gearText(s),
        reverse = yesNo(s.reverseGear, R.string.veh_engaged, R.string.veh_not_engaged),
        pedals = pedals,
        door = yesNo(s.driverDoorOpen, R.string.veh_open, R.string.veh_closed),
        lowBeam = yesNo(s.lowBeam, R.string.overview_on, R.string.overview_off),
        blower = blower,
        fuel = s.fuelLevelL?.let { plain("$it l") } ?: DASH,
    )
}

// The link line of the sender: age of the last LoRa status and reception.
fun linkAgeText(s: Status): Phrase {
    val recv = phrase(when { s.rssi > -100 -> R.string.linkage_recv_good; s.rssi > -115 -> R.string.linkage_recv_weak; else -> R.string.linkage_recv_very_weak })
    val rssi = s.rssi.toString().replace('-', '−')
    val snr = s.snr.toString().replace('-', '−')
    return if (s.linkAgeSaturated) phrase(R.string.linkage_saturated, recv, rssi, snr) else phrase(R.string.linkage, recv, rssi, snr, s.linkAgeS)
}
