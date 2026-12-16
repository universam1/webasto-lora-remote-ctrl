package dev.webasto.app

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import webasto.protocol.HistoryDownload
import webasto.protocol.HistoryHeader
import webasto.protocol.HistoryRecord
import webasto.protocol.Trip

// Scenarios of pwa/demo.js (?demo=1&scn=...). The key is what the setting stores.
enum class DemoScenario(val key: String) {
    DEFAULT(""), HEAT("heat"), VENT("vent"), ERR("err"), NOSENSOR("nosensor"), STALE("stale"), SENDER("sender"), AUX("aux");

    companion object {
        fun of(key: String?): DemoScenario = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

// Vehicle rows: parked (default), driving with the Zuheizer (aux) or nothing (sender: not over LoRa).
class DemoVehicle(
    val ignitionOn: Boolean, val rpm: Int?, val speedKmh: Double?, val fuelLevelL: Int?, val engineRunning: Boolean?,
    val clutch: Boolean?, val brake: Boolean?, val door: Boolean?, val lowBeam: Boolean?, val reverse: Boolean?,
    val blower: Boolean?, val gear: Int?,
) {
    companion object {
        val PARKED = DemoVehicle(false, 0, 0.0, 33, false, false, false, false, false, false, null, 0)
        val DRIVING = DemoVehicle(true, 1800, 25.0, 32, true, false, false, false, true, false, true, 2)
        val REMOTE = DemoVehicle(false, null, null, null, null, null, null, null, null, null, null, null)
    }
}

// mulberry32, as in the PWA demo.
class DemoRandom(private var seed: Int) {
    fun next(): Double {
        seed += 0x6D2B79F5
        var t = (seed xor (seed ushr 15)) * (1 or seed)
        t = (t + (t xor (t ushr 7)) * (61 or t)) xor t
        return ((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL) / 4294967296.0
    }
}

class DemoSolar(val boardV: Double, val pvW: Int, val yieldWh: Int, val currentA: Double, val state: Int, val error: Int)

// What the model reports at one moment (the History download samples these).
class DemoSnap(
    val t: Long, val phase: Int, val powerW: Int, val fuelMl: Int, val interior: Double, val outside: Double,
    val starterV: Double, val solar: DemoSolar?,
)

// The simulated unit of pwa/demo.js: three heating runs and a ventilation phase within 3 hours, a climate session,
// believable temperatures and voltages. step() advances it to a time; commands change the schedule.
class DemoModel(now: Long, shiftMin: Int, val vehicle: DemoVehicle = DemoVehicle.PARKED) {
    class Run(val s: Long, var e: Long)
    class Climate(val s: Long, val durMin: Int, val target: Int)

    private val start = now - HISTORY_MS
    private val rnd = DemoRandom(7)
    private val sh = shiftMin * MIN
    val runs = mutableListOf(
        Run(start + 45 * MIN - sh, start + 75 * MIN - sh), Run(start + 125 * MIN - sh, start + 155 * MIN - sh), Run(start + 205 * MIN - sh, start + 235 * MIN - sh),
    )
    private val vents = listOf(start + 158 * MIN - sh to start + 168 * MIN - sh)
    var session: Climate? = Climate(start + 125 * MIN - sh, 240, 21)
    var errorCode = 0
    var noSensor = false
    var stale = false
    var aux = false
    var txDbm = 10
    var txAuto = true
    var cmdId = 1
    var t = start
        private set
    private var coolant = 14.0
    private var interior = 9.5
    private var outside = 3.2
    private var starterV = 12.62
    private var fuel = 0.0
    private var power = 0.0
    private var phase = 1
    private var prevPhase = 1

    private fun phaseAt(x: Long): Int {
        for (r in runs) {
            if (x >= r.s && x < r.e) return 2
            if (x >= r.e && x < r.e + RUNON) return 3
        }
        for (v in vents) if (x >= v.first && x < v.second) return 4
        return 1
    }

    private fun runStart(x: Long): Long = runs.firstOrNull { x >= it.s && x < it.e }?.s ?: x

    fun step(to: Long) {
        val dt = to - t
        if (dt <= 0) return
        val p = phaseAt(to)
        val dm = dt.toDouble() / MIN
        val e = (to - runStart(to)).toDouble() / MIN
        if (p == 2 && prevPhase != 2) fuel = 0.0
        prevPhase = p
        phase = p
        val target = if (p == 2) 4800 * min(1.0, 0.25 + e / 6) * (if (e > 26) 0.8 else 1.0) else 0.0
        power += (target - power) * min(1.0, dm * 1.5)
        if (p != 2 && power < 30) power = 0.0
        val coolTarget = if (p == 2) 78.0 else if (p == 4) outside + 4 else outside + 2
        val tau = if (p == 2) 6.0 else if (p == 3) 9.0 else 35.0
        coolant += (coolTarget - coolant) * (1 - exp(-dm / tau))
        val heat = if (p == 2) (coolant - interior) * 0.0056 * power / 4800 else if (p == 3) 0.04 else 0.0
        interior += (heat - (interior - outside) / 240) * dm
        outside = 3.2 + 0.6 * sin(to / (47.0 * MIN))
        if (p == 2) fuel += power * 0.104 / 3600000 * dt
        var v = if (p == 2) 12.35 else if (p == 3) 12.45 else 12.62 - min(0.15, (to - start).toDouble() / HISTORY_MS * 0.1)
        if (p == 2 && e < 0.6) v -= 0.9 * (1 - e / 0.6)
        starterV = v + (rnd.next() - 0.5) * 0.06
        if (rnd.next() < 0.002) starterV -= 0.45
        t = to
    }

    // Steps from 3 hours ago to now in 5 s steps, so the state at now is settled.
    fun warmUp(now: Long) {
        var x = now - HISTORY_MS + STEP_MS
        while (x <= now) { step(x); x += STEP_MS }
        if (t < now) step(now)
    }

    fun snap(): DemoSnap = DemoSnap(
        t, phase, power.roundToInt(), fuel.roundToInt(), round1(interior), round1(outside),
        starterV, if (vehicle === DemoVehicle.REMOTE) null else solarAt(t),
    )

    // The 53 byte Status frame of the unit as the firmware sends it.
    fun statusFrame(): ByteArray {
        val s = session
        val active = s != null && t >= s.s && t < s.s + s.durMin * MIN
        val remaining = if (active) ceilDiv(s!!.s + s.durMin * MIN - t, MIN).toInt() else 0
        val ph = if (errorCode != 0) 5 else phase
        val climateStatus = if (!active) 0 else if (phase == 2 || phase == 3) 3 else if (interior >= s!!.target) 1 else 4
        val v = vehicle
        val remote = v === DemoVehicle.REMOTE
        val b = ByteArray(53)
        fun u8(o: Int, x: Int) { b[o] = x.toByte() }
        fun u16(o: Int, x: Int) { b[o] = x.toByte(); b[o + 1] = (x shr 8).toByte() }
        b[0] = 1
        val ign = v.ignitionOn
        u8(1, ph or (if (!stale) 8 else 0) or (if (active) 16 else 0) or (if (!noSensor) 32 else 0) or 64 or (if (ign) 128 else 0))
        u8(2, (errorCode and 15) or (if (errorCode != 0) 16 else 0) or (if (stale) 64 or 128 else 0))
        u8(3, climateStatus)
        u16(4, power.roundToInt())
        u16(6, fuel.roundToInt())
        u16(8, (power * 0.104).roundToInt())
        u16(10, if (noSensor) INT16_MIN else (round1(interior) * 10).roundToInt())
        u16(12, (round1(outside) * 10).roundToInt())
        u16(14, (round1(coolant) * 10).roundToInt())
        u16(16, if (remote) INT16_MIN else (round1(coolant - (if (v.engineRunning == true) 3 else 0)) * 10).roundToInt())
        u16(18, ((starterV + (if (v.engineRunning == true) 1.9 else 0.0)) * 1000).roundToInt())
        for (i in 0 until 4) b[20 + i] = (ODO ushr (8 * i)).toByte()
        u8(24, if (active) s!!.target else 21)
        u16(25, if (active) s!!.durMin else 0)
        u16(27, remaining)
        u8(29, -71)
        u8(30, 8)
        u8(31, 2)
        u8(32, cmdId)
        u8(33, 1)
        u8(34, txDbm)
        u16(35, v.rpm ?: 0xFFFF)
        u16(37, v.speedKmh?.let { (it * 10).roundToInt() } ?: 0xFFFF)
        u8(39, v.fuelLevelL ?: 0xFF)
        u8(40, (if (v.engineRunning != null) 0x10 else 0) or (if (v.engineRunning == true) 1 else 0) or
            (if (v.clutch != null) 0x20 else 0) or (if (v.clutch == true) 2 else 0) or (if (v.brake == true) 4 else 0))
        u8(41, (if (v.door == true) 1 else 0) or (if (v.lowBeam == true) 2 else 0) or (if (v.reverse == true) 4 else 0) or
            (if (v.blower == true) 8 else 0) or (if (aux && ph == 2) 0x10 else 0) or (if (v.door != null) 0x20 else 0) or
            (if (v.blower != null) 0x40 else 0) or (if (txAuto) 0x80 else 0))
        u8(42, v.gear ?: 0xFF)
        if (remote) {
            u16(43, 0); u16(45, 0xFFFF); u16(47, 0xFFFF); u16(49, INT16_MIN); u8(51, 0xFF); u8(52, 0xFF)
        } else {
            val sl = solarAt(t)
            u16(43, (sl.boardV * 1000).roundToInt()); u16(45, sl.pvW); u16(47, sl.yieldWh)
            u16(49, (sl.currentA * 10).roundToInt()); u8(51, sl.state); u8(52, sl.error)
        }
        return b
    }

    companion object {
        const val MIN = 60_000L
        const val RUNON = 3 * MIN
        const val RUN_LEN = 30 * MIN
        const val HISTORY_MS = 180 * MIN
        const val STEP_MS = 5000L
        const val ODO = 48213L
        private const val INT16_MIN = -32768

        private fun round1(x: Double) = (x * 10).roundToInt() / 10.0
        private fun ceilDiv(a: Long, b: Long) = Math.floorDiv(a + b - 1, b)

        // PV power is a bell curve between 7:00 and 19:00 local time (peak 120 W at 13:00); the yield is its integral
        // since sunrise and resets at midnight.
        fun solarAt(t: Long): DemoSolar {
            val c = java.util.Calendar.getInstance().apply { timeInMillis = t }
            val h = c.get(java.util.Calendar.HOUR_OF_DAY) + c.get(java.util.Calendar.MINUTE) / 60.0 + c.get(java.util.Calendar.SECOND) / 3600.0
            val pv = if (h > 7 && h < 19) 120 * sin(PI * (h - 7) / 12).pow(2) else 0.0
            var yieldWh = 0.0
            var x = 7.0
            while (x < h && x < 19) {
                yieldWh += 120 * sin(PI * (min(x + 0.125, h) - 7) / 12).pow(2) * (min(x + 0.25, h) - x)
                x += 0.25
            }
            val sun = pv / 120
            val charging = pv > 5
            return DemoSolar(
                boardV = ((12.9 + sun * 1.0) * 100).roundToInt() / 100.0, pvW = pv.roundToInt(), yieldWh = yieldWh.roundToInt(),
                currentA = if (charging) (pv / 13.5 * 10).roundToInt() / 10.0 else -0.3,
                state = if (!charging) 0 else if (sun > 0.8) 5 else if (sun > 0.3) 4 else 3, error = 0,
            )
        }

        // What the receiver would deliver: the last hour every 10 s, the rest of the 3 hours as 2 minute buckets.
        fun receiverDownload(now: Long, shiftMin: Int, vehicle: DemoVehicle): HistoryDownload {
            val m = DemoModel(now, shiftMin, vehicle)
            val h10 = 10_000L
            val t1 = 60 * MIN
            val b = 12
            val all = ArrayList<DemoSnap>()
            var x = now - HISTORY_MS + h10
            while (x <= now) { m.step(x); all.add(m.snap()); x += h10 }
            fun rec(g: List<DemoSnap>, aggregate: Boolean): HistoryRecord {
                val last = g.last()
                val n = g.size
                val power = (g.sumOf { it.powerW } / n.toDouble()).roundToInt()
                val heat = g.any { it.phase == 2 }
                val ph = if (heat) 2 else last.phase
                val raw = (power / 20.7).roundToInt().coerceIn(0, 255)
                val sl = last.solar
                return HistoryRecord(
                    flags = ph or 0x08 or (if (aggregate) 0x10 else 0), valid = true, phase = ph, aggregate = aggregate,
                    marker = false, anchor = false, anchorMs = null,
                    powerRaw = raw, powerW = (raw * 207 + 5) / 10, fuelUsedMl = g.maxOf { it.fuelMl },
                    interior = (g.sumOf { it.interior } / n * 10).roundToInt() / 10.0,
                    outside = (g.sumOf { it.outside } / n * 2).roundToInt() / 2.0, weight = n,
                    starterMv = (g.sumOf { it.starterV } / n * 1000).roundToInt(),
                    boardMv = if (sl != null) (g.sumOf { it.solar?.boardV ?: 0.0 } / n * 1000).roundToInt() else null,
                    pvW = if (sl != null) (g.sumOf { it.solar?.pvW ?: 0 } / n.toDouble()).roundToInt() else null,
                    yieldWh = if (sl != null) g.maxOf { it.solar?.yieldWh ?: 0 } else null,
                )
            }
            val older = all.filter { it.t < now - t1 }
            val recent = all.filter { it.t >= now - t1 }
            val recs = ArrayList<HistoryRecord>()
            for (i in older.indices step b) recs.add(rec(older.subList(i, min(i + b, older.size)), true))
            val n2 = recs.size
            recent.forEach { recs.add(rec(listOf(it), false)) }
            val newestBucket = older[(older.size - 1) / b * b]
            val header = HistoryHeader(
                version = 3, cmdId = 0, total = recs.size, n2 = n2, ageT1Ms = 0, ageT2Ms = now - newestBucket.t,
                periodT1Ms = h10, periodT2Ms = b * h10,
            )
            return HistoryDownload(header, now, recs)
        }

        // The 5 demo trips: three at home, one open, one undated.
        fun trips(now: Long): List<Trip> {
            val day = 24 * 60 * MIN
            var km = (ODO - 120).toInt()
            fun trip(id: Long, startAgo: Long, lenMin: Int, dist: Int, fl: Int): Trip {
                val dated = fl and 32 == 0
                val open = fl and 1 != 0
                val s = now - startAgo
                val t = Trip(
                    id = id, startKm = km, endKm = km + dist, dated = dated, open = open, guess = fl and 2 != 0,
                    startHome = fl and 8 != 0, endHome = fl and 16 != 0,
                    startMs = if (dated) s else null, endMs = if (dated && !open) s + lenMin * MIN else null, km = dist,
                )
                km += dist
                return t
            }
            return listOf(
                trip(1, 3 * day + 8 * 60 * MIN, 35, 24, 8 or 16), trip(2, 2 * day, 80, 71, 8 or 2), trip(3, day + 5 * 60 * MIN, 25, 12, 16),
                trip(4, 60 * MIN, 0, 18, 1 or 8), trip(5, 0, 0, 3, 32),
            )
        }

        fun shiftFor(s: DemoScenario): Int = when (s) {
            DemoScenario.HEAT, DemoScenario.AUX -> 37
            DemoScenario.VENT -> -17
            else -> 0
        }

        fun vehicleFor(s: DemoScenario): DemoVehicle = when (s) {
            DemoScenario.SENDER -> DemoVehicle.REMOTE
            DemoScenario.AUX -> DemoVehicle.DRIVING
            else -> DemoVehicle.PARKED
        }

        fun create(now: Long, s: DemoScenario): DemoModel = DemoModel(now, shiftFor(s), vehicleFor(s)).also {
            if (s == DemoScenario.ERR) it.errorCode = 6
            if (s == DemoScenario.NOSENSOR) it.noSensor = true
            if (s == DemoScenario.STALE) it.stale = true
            if (s == DemoScenario.AUX) it.aux = true
        }
    }
}
