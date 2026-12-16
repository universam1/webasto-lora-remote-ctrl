package webasto.protocol

// History download on the History characteristic (lib/webasto_core/history_ble.h, history_ring.h):
// kind 0 header, kind 1 data, kind 2 end. Format versions 1 and 2 carry 8 byte records, version 3 16 byte records.
// Mirrors createHistoryReader and fromReceiver of pwa/parser.js and pwa/history.js.

const val HISTORY_AGE_NONE = 0xFFFFFFFFL
private const val REC_SHORT = 8
private const val REC_LONG = 16
private const val HEADER_LEN = 19
private const val INT16_MIN = -32768
private const val UNKNOWN_W = 0xFFFF

// One record of the download. Marker records (RunStart, Anchor) are never valid.
class HistoryRecord(
    val flags: Int,
    val valid: Boolean, val phase: Int, val aggregate: Boolean,
    val marker: Boolean, val anchor: Boolean, val anchorMs: Long?,
    val powerRaw: Int, val powerW: Int, val fuelUsedMl: Int,
    val interior: Double?, val outside: Double?, val weight: Int,
    val starterMv: Int?, val boardMv: Int?, val pvW: Int?, val yieldWh: Int?,
) {
    val starterV: Double? get() = starterMv?.let { it / 1000.0 }
    val boardV: Double? get() = boardMv?.let { it / 1000.0 }
}

// Header: [kind][seq][ver][cmdId][total u16][n2 u16][ageT1 u32][ageT2 u32][periodT1 s][periodT2 s][recBytes].
// n2 is the number of flash records at the start (the firmware calls it n1min); the rest are 10 s samples from RAM.
class HistoryHeader(
    val version: Int, val cmdId: Int, val total: Int, val n2: Int,
    val ageT1Ms: Long, val ageT2Ms: Long, val periodT1Ms: Long, val periodT2Ms: Long,
)

class HistoryDownload(val header: HistoryHeader, val recvAtMs: Long, val records: List<HistoryRecord>)

sealed interface HistoryFeed {
    object More : HistoryFeed
    object Done : HistoryFeed
    class Error(val reason: String) : HistoryFeed
}

fun parseHistoryRecord(b: ByteArray, o: Int, recBytes: Int = REC_SHORT): HistoryRecord {
    val flags = b.u8(o)
    val raw = b.u8(o + 1)
    val ti = b.i16(o + 4)
    val to = b.u8(o + 6)
    val ext = recBytes == REC_LONG
    val sv = if (ext) b.u16(o + 8) else 0
    val bv = if (ext) b.u16(o + 10) else 0
    val pv = if (ext) b.u16(o + 12) else UNKNOWN_W
    val yw = if (ext) b.u16(o + 14) else UNKNOWN_W
    return HistoryRecord(
        flags = flags, valid = flags and 0x08 != 0, phase = flags and 7, aggregate = flags and 0x10 != 0,
        marker = flags and 0x20 != 0, anchor = flags and 0x20 != 0 && flags and 0x40 != 0,
        anchorMs = if (flags and 0x60 == 0x60) b.u32(o + 2) * 1000 else null,
        powerRaw = raw, powerW = (raw * 207 + 5) / 10, fuelUsedMl = b.u16(o + 2),
        interior = if (ti == INT16_MIN) null else ti / 10.0,
        outside = if (to == 0xFF) null else (to - 80) / 2.0,
        weight = b.u8(o + 7),
        starterMv = sv.takeIf { it != 0 }, boardMv = bv.takeIf { it != 0 },
        pvW = pv.takeIf { it != UNKNOWN_W }, yieldWh = yw.takeIf { it != UNKNOWN_W },
    )
}

// Feed the opened History notifications in order. Any gap, wrong count or cut-short end is an error.
// result() is valid after Done. nowMs of the header is the receive time the record ages are subtracted from.
class HistoryReader {
    private var header: HistoryHeader? = null
    private val recs = mutableListOf<HistoryRecord>()
    private var seq = 0
    private var chunks = 0
    private var recvAt = 0L
    private var recBytes = REC_SHORT

    fun feed(b: ByteArray, nowMs: Long): HistoryFeed {
        if (b.size < 2) return HistoryFeed.Error("packet too short")
        val kind = b.u8(0)
        if (b.u8(1) != (seq and 255)) return HistoryFeed.Error("packet missing")
        seq++
        if (kind == 0) {
            if (header != null || b.size < HEADER_LEN) return HistoryFeed.Error("invalid header")
            val ver = b.u8(2)
            val rec = FORMATS[ver]
            if (rec == null || b.u8(18) != rec) return HistoryFeed.Error("format not supported")
            recBytes = rec
            val h = HistoryHeader(
                version = ver, cmdId = b.u8(3), total = b.u16(4), n2 = b.u16(6),
                ageT1Ms = b.u32(8), ageT2Ms = b.u32(12), periodT1Ms = b.u8(16) * 1000L, periodT2Ms = b.u8(17) * 1000L,
            )
            if (h.n2 > h.total) return HistoryFeed.Error("invalid header")
            header = h
            recvAt = nowMs
            chunks = 1
            return HistoryFeed.More
        }
        val h = header ?: return HistoryFeed.Error("header missing")
        return when (kind) {
            1 -> {
                if ((b.size - 2) % recBytes != 0) return HistoryFeed.Error("invalid packet")
                var o = 2
                while (o < b.size) { recs.add(parseHistoryRecord(b, o, recBytes)); o += recBytes }
                if (recs.size > h.total) return HistoryFeed.Error("too many records")
                chunks++
                HistoryFeed.More
            }
            2 -> when {
                b.size < 7 -> HistoryFeed.Error("invalid end")
                b.u8(6) != 0 -> HistoryFeed.Error("aborted by the receiver")
                b.u16(2) != chunks || b.u16(4) != recs.size || recs.size != h.total -> HistoryFeed.Error("incomplete")
                else -> HistoryFeed.Done
            }
            else -> HistoryFeed.Error("unknown packet")
        }
    }

    // Null before the header.
    fun result(): HistoryDownload? = header?.let { HistoryDownload(it, recvAt, recs.toList()) }

    private companion object {
        val FORMATS = mapOf(1 to REC_SHORT, 2 to REC_SHORT, 3 to REC_LONG)
    }
}

// One dated sample for charts and the local history (pwa/history.js norm). Null = unknown.
// gap: first sample after a connection gap or after a stretch the receiver could not sample.
// weight: number of slots behind it (more than 1 in a flash bucket). periodMs: sample period of its tier, 0 for an own
// sample; the line-break rule allows 2.5 times the period. remote: delivered by the receiver.
data class HistorySample(
    val tMs: Long,
    val phase: Int? = null, val powerW: Int? = null, val fuelUsedMl: Int? = null,
    val coolant: Double? = null, val interior: Double? = null, val outside: Double? = null,
    val starterMv: Int? = null, val boardMv: Int? = null, val pvW: Int? = null, val yieldWh: Int? = null,
    val climateStatus: Int? = null, val targetC: Int? = null,
    val flags: Int = 0, val aggregate: Boolean = false,
    val gap: Boolean = false, val weight: Int = 1, val periodMs: Long = 0, val remote: Boolean = false,
    val afterInvalid: Boolean = false,
) {
    val starterV: Double? get() = starterMv?.let { it / 1000.0 }
    val boardV: Double? get() = boardMv?.let { it / 1000.0 }
}

const val GAP_MS = 150000L
const val GAP_FACTOR = 2.5

// Longest distance between two neighbouring points that is still one line.
fun gapLimitMs(periodA: Long, periodB: Long): Double = maxOf(GAP_MS.toDouble(), GAP_FACTOR * maxOf(periodA, periodB))

fun isGap(prev: HistorySample, cur: HistorySample): Boolean = cur.tMs - prev.tMs > gapLimitMs(prev.periodMs, cur.periodMs)

// Own sample from a live status (pwa/history.js fromStatus). The caller sets gap after a connection gap.
fun historySampleOf(s: Status, tMs: Long, gap: Boolean = false): HistorySample {
    val climate = s.climateActive || s.climateStatus in 2..4
    val known = s.phase != 0
    return HistorySample(
        tMs = tMs, phase = s.phase, powerW = if (known) s.powerW else null, fuelUsedMl = if (known) s.fuelUsedMl else null,
        coolant = s.coolant, interior = s.interior, outside = s.outside,
        starterMv = s.raw.starterMv.takeIf { it != 0 }, boardMv = s.raw.boardMv.takeIf { it != 0 },
        pvW = s.solar?.pvW, yieldWh = s.solar?.yieldWh,
        climateStatus = s.climateStatus, targetC = if (climate && s.targetC > 0) s.targetC else null,
        gap = gap,
    )
}

// Start time of every flash record that is a bucket (null for markers and undated runs).
// The newest run is dated from ageT2, earlier runs from their Anchor markers.
private fun bucketStarts(d: HistoryDownload): List<Long?> {
    val recs = d.records
    val n2 = d.header.n2
    val t2 = d.header.periodT2Ms
    val start = arrayOfNulls<Long>(n2)
    var cur = 0
    for (i in 0 until n2) if (recs[i].marker && !recs[i].anchor) cur = i + 1

    class Anchor(val j: Int, val t: Long)
    var buckets = mutableListOf<Int>()
    var anchors = mutableListOf<Anchor>()
    fun flush() {
        buckets.forEachIndexed { kk, idx ->
            var best: Anchor? = null
            for (a in anchors) if (best == null || Math.abs(kk - a.j) < Math.abs(kk - best.j)) best = a
            if (best != null) start[idx] = best.t + (kk - best.j) * t2
        }
        buckets = mutableListOf(); anchors = mutableListOf()
    }
    for (i in 0 until cur) {
        val r = recs[i]
        if (r.marker) { if (r.anchor) anchors.add(Anchor(buckets.size, r.anchorMs!!)) else flush() } else buckets.add(i)
    }
    flush()
    val curB = (cur until n2).filter { !recs[it].marker }
    if (d.header.ageT2Ms != HISTORY_AGE_NONE) {
        for (k in curB.indices) start[curB[k]] = d.recvAtMs - (d.header.ageT2Ms + (curB.size - 1 - k) * t2)
    }
    return start.toList()
}

// Dated samples of a download, oldest first. Invalid records and undated runs are left out and the next sample
// starts a new line (gap). Fields the receiver does not keep (coolant, climate, target) stay null.
fun historySamples(d: HistoryDownload): List<HistorySample> {
    val h = d.header
    val recs = d.records
    val n = recs.size
    val n2 = h.n2
    val start = bucketStarts(d)
    val out = mutableListOf<HistorySample>()
    var afterInvalid = false
    var first = true
    for ((i, r) in recs.withIndex()) {
        val t: Long
        if (i < n2) {
            if (r.marker) { if (!r.anchor) afterInvalid = true; continue }
            val s = start[i]
            if (s == null) { afterInvalid = true; continue }
            t = s + (h.periodT2Ms - h.periodT1Ms) / 2
        } else t = d.recvAtMs - (h.ageT1Ms + (n - 1 - i) * h.periodT1Ms)
        if (!r.valid) { afterInvalid = true; continue }
        val known = r.phase != 0
        out.add(HistorySample(
            tMs = t, phase = r.phase, powerW = if (known) r.powerW else null, fuelUsedMl = if (known) r.fuelUsedMl else null,
            interior = r.interior, outside = r.outside,
            starterMv = r.starterMv, boardMv = r.boardMv, pvW = r.pvW, yieldWh = r.yieldWh,
            flags = r.flags, aggregate = r.aggregate,
            gap = first || afterInvalid, weight = if (r.weight > 0) r.weight else 1,
            periodMs = if (i < n2) h.periodT2Ms else h.periodT1Ms, remote = true, afterInvalid = afterInvalid,
        ))
        first = false
        afterInvalid = false
    }
    return out
}

// ---- display helpers (pwa/charts.js, pwa/history.js) ----

// One chart point: t in ms, v null = unknown, gap = start a new line, periodMs of its tier (0 = none).
class ChartPoint(val tMs: Long, val v: Double?, val gap: Boolean = false, val periodMs: Long = 0)

// Split into continuous runs: null values, gap flags and long time gaps break the line.
fun chartSegments(data: List<ChartPoint>, gapMs: Long = GAP_MS): List<List<ChartPoint>> {
    val out = mutableListOf<MutableList<ChartPoint>>()
    var cur: MutableList<ChartPoint>? = null
    var prev: ChartPoint? = null
    for (p in data) {
        if (p.v == null) { cur = null; prev = null; continue }
        if (cur == null || p.gap || (prev != null && p.tMs - prev.tMs > maxOf(gapMs.toDouble(), GAP_FACTOR * maxOf(prev.periodMs, p.periodMs)))) {
            cur = mutableListOf(); out.add(cur)
        }
        cur.add(p); prev = p
    }
    return out
}

// Display decimation for long ranges: mean per time bucket, nulls and gap flags preserved. The period of a point is
// the largest period of its members; the bucket width itself is not added, so a real gap still breaks the line.
fun bucketize(data: List<ChartPoint>, t0: Long, t1: Long, buckets: Int): List<ChartPoint> {
    class Acc(val k: Long, val gap: Boolean) { var ts = 0.0; var n = 0; var vs = 0.0; var nv = 0; var p = 0L }
    val w = (t1 - t0).toDouble() / buckets
    val out = mutableListOf<ChartPoint>()
    var cur: Acc? = null
    fun push() {
        val c = cur!!
        out.add(ChartPoint(Math.round(c.ts / c.n), if (c.nv > 0) c.vs / c.nv else null, c.gap, c.p))
    }
    for (p in data) {
        if (p.tMs < t0 || p.tMs > t1) continue
        val k = Math.floor((p.tMs - t0) / w).toLong()
        if (p.gap || cur == null || cur.k != k) {
            if (cur != null) push()
            cur = Acc(k, p.gap)
        }
        cur.ts += p.tMs; cur.n++
        if (p.periodMs > cur.p) cur.p = p.periodMs
        if (p.v != null) { cur.vs += p.v; cur.nv++ }
    }
    if (cur != null) push()
    return out
}

// Intervals [t0, t1] where the heater was heating (shaded chart bands). maxGapMs: fixed limit instead of the period rule.
fun heatingBands(samples: List<HistorySample>, maxGapMs: Long? = null): List<LongArray> {
    val out = mutableListOf<LongArray>()
    var cur: LongArray? = null
    var prev: HistorySample? = null
    for (s in samples) {
        val on = s.phase == Phase.HEATING
        val p = prev
        if (cur != null && p != null && (s.gap || (if (maxGapMs != null) s.tMs - p.tMs > maxGapMs else isGap(p, s)))) {
            cur[1] = p.tMs; out.add(cur); cur = null
        }
        if (on && cur == null) cur = longArrayOf(s.tMs, s.tMs)
        else if (!on && cur != null) { cur[1] = s.tMs; out.add(cur); cur = null }
        prev = s
    }
    val p = prev
    if (cur != null && p != null) { cur[1] = p.tMs; out.add(cur) }
    return out
}

class FuelRun(val t0Ms: Long, val t1Ms: Long, val ml: Int)
class FuelRuns(val runs: List<FuelRun>, val totalMl: Int)

// Heating runs. The fuel counter resets with every run, so each run contributes its maximum.
// A run only counts if heating (or run-on) was seen in it.
fun fuelRuns(samples: List<HistorySample>): FuelRuns {
    class Cur(val t0: Long, var t1: Long, var ml: Int, var active: Boolean)
    val runs = mutableListOf<FuelRun>()
    var cur: Cur? = null
    var prevF: Int? = null
    var prevPhase: Int? = null
    fun close() {
        val c = cur
        if (c != null && c.active && c.ml > 0) runs.add(FuelRun(c.t0, c.t1, c.ml))
        cur = null
    }
    for (s in samples) {
        val entering = s.phase == Phase.HEATING && prevPhase != Phase.HEATING && prevPhase != Phase.RUN_ON
        val f = s.fuelUsedMl
        if (f != null) {
            if (cur == null || f < prevF!! || (entering && f != prevF)) { close(); cur = Cur(s.tMs, s.tMs, f, false) }
            val c = cur!!
            if (f > c.ml) c.ml = f
            c.t1 = s.tMs
            if (s.phase == Phase.HEATING || s.phase == Phase.RUN_ON) c.active = true
            prevF = f
        }
        prevPhase = s.phase
    }
    close()
    return FuelRuns(runs, runs.sumOf { it.ml })
}
