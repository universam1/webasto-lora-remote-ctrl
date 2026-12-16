package webasto.protocol

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// The local history of one unit: own samples from the live status plus what the receiver delivered, kept sorted by
// time, merged and compacted (pwa/history.js create, merge, compactList, createRecorder, toCsv). No thread safety.

class HistoryOptions(
    val fullMs: Long = 2 * 3600000L,
    val maxMs: Long = 30 * 24 * 3600000L,
    val bucketMs: Long = 60000L,
    val maxSamples: Int = 50000,
    val intervalMs: Long = 5000L,
)

private fun wmean(group: List<HistorySample>, sel: (HistorySample) -> Double?): Double? {
    var sum = 0.0
    var w = 0
    for (s in group) sel(s)?.let { sum += it * s.weight; w += s.weight }
    return if (w > 0) sum / w else null
}

private fun wmeanInt(group: List<HistorySample>, sel: (HistorySample) -> Int?): Int? =
    wmean(group) { sel(it)?.toDouble() }?.let { Math.round(it).toInt() }

// The value with the largest total weight; on a tie the later one.
private fun dominant(group: List<HistorySample>, sel: (HistorySample) -> Int?): Int? {
    val w = HashMap<Int, Int>()
    for (s in group) sel(s)?.let { w[it] = (w[it] ?: 0) + s.weight }
    var best: Int? = null
    var bw = -1
    for (s in group) sel(s)?.let { if (w.getValue(it) >= bw) { bw = w.getValue(it); best = it } }
    return best
}

// Merges consecutive samples into one: weighted mean for gauges, maximum for the counters, dominant phase.
fun mergeSamples(group: List<HistorySample>): HistorySample {
    if (group.size == 1) return group[0]
    var n = 0
    var tw = 0.0
    var gap = false
    var remote = true
    var period = 0L
    for (s in group) {
        n += s.weight
        tw += s.tMs.toDouble() * s.weight
        if (s.gap) gap = true
        if (!s.remote) remote = false
        if (s.periodMs > period) period = s.periodMs
    }
    return HistorySample(
        tMs = Math.round(tw / n),
        phase = dominant(group) { it.phase },
        powerW = wmeanInt(group) { it.powerW },
        fuelUsedMl = group.mapNotNull { it.fuelUsedMl }.maxOrNull(),
        coolant = wmean(group) { it.coolant }, interior = wmean(group) { it.interior }, outside = wmean(group) { it.outside },
        starterMv = wmeanInt(group) { it.starterMv }, boardMv = wmeanInt(group) { it.boardMv },
        pvW = wmeanInt(group) { it.pvW }, yieldWh = group.mapNotNull { it.yieldWh }.maxOrNull(),
        climateStatus = dominant(group) { it.climateStatus },
        targetC = group.mapNotNull { it.targetC }.lastOrNull(),
        gap = gap, weight = n, periodMs = period, remote = remote,
    )
}

// Full resolution for the last fullMs, bucketMs averages up to maxMs, older data dropped.
fun compactSamples(list: List<HistorySample>, now: Long, o: HistoryOptions = HistoryOptions()): List<HistorySample> {
    val cutoff = now - o.fullMs
    val minT = now - o.maxMs
    val out = ArrayList<HistorySample>()
    var group = ArrayList<HistorySample>()
    var key: Long? = null
    fun flush() {
        if (group.isNotEmpty()) out.add(mergeSamples(group))
        group = ArrayList()
        key = null
    }
    for (s in list) {
        if (s.tMs < minT) continue
        if (s.tMs >= cutoff) { flush(); out.add(s); continue }
        val k = Math.floorDiv(s.tMs, o.bucketMs)
        if (key != null && k != key) flush()
        key = k
        group.add(s)
    }
    flush()
    return out
}

class HistoryLog(val options: HistoryOptions = HistoryOptions()) {
    private var arr = ArrayList<HistorySample>()

    private fun trim() {
        val over = arr.size - options.maxSamples
        if (over > 0) arr.subList(0, over).clear()
    }

    // Rejects a sample older than the newest one.
    fun add(s: HistorySample): Boolean {
        if (arr.isNotEmpty() && s.tMs < arr[arr.size - 1].tMs) return false
        arr.add(s)
        trim()
        return true
    }

    fun samples(): List<HistorySample> = arr
    val size: Int get() = arr.size
    fun last(): HistorySample? = arr.lastOrNull()
    fun clear() { arr = ArrayList() }
    fun remoteCount(): Int = arr.count { it.remote }

    // A copy of the samples at or after tMs.
    fun since(tMs: Long): List<HistorySample> {
        var lo = 0
        var hi = arr.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (arr[mid].tMs < tMs) lo = mid + 1 else hi = mid }
        return ArrayList(arr.subList(lo, arr.size))
    }

    // Inserts receiver samples (historySamples) only where there is no own coverage: before the first sample, inside a
    // gap between two samples (flagged or further apart than the line-break limit) and after the last one if that is
    // older than the limit. Own samples always win. Returns the number inserted.
    fun fill(remote: List<HistorySample>, now: Long): Int {
        val margin = 1000L
        val minT = now - options.maxMs
        val gaps = ArrayList<LongArray>()
        if (arr.isEmpty()) gaps.add(longArrayOf(Long.MIN_VALUE, Long.MAX_VALUE))
        else {
            gaps.add(longArrayOf(Long.MIN_VALUE, arr[0].tMs))
            for (i in 1 until arr.size) if (arr[i].gap || isGap(arr[i - 1], arr[i])) gaps.add(longArrayOf(arr[i - 1].tMs, arr[i].tMs))
            val lastS = arr[arr.size - 1]
            if (isGap(lastS, HistorySample(now))) gaps.add(longArrayOf(lastS.tMs, Long.MAX_VALUE))
        }
        val add = ArrayList<HistorySample>()
        for (s in remote.sortedBy { it.tMs }) {
            if (s.tMs < minT || s.tMs > now) continue
            if (gaps.any { s.tMs > it[0] + margin && s.tMs < it[1] - margin }) add.add(s.copy(remote = true))
        }
        if (add.isEmpty()) return 0
        val all = ArrayList<Pair<HistorySample, Boolean>>(arr.size + add.size)
        arr.forEach { all.add(it to false) }
        add.forEach { all.add(it to true) }
        all.sortBy { it.first.tMs }
        for (i in all.indices) {
            val (cur, fromReceiver) = all[i]
            val prev = if (i > 0) all[i - 1].first else null
            val g = when {
                fromReceiver -> cur.afterInvalid || prev == null || isGap(prev, cur)
                cur.gap && prev != null && prev.remote && !isGap(prev, cur) -> false
                else -> cur.gap
            }
            all[i] = cur.copy(gap = g, afterInvalid = false) to fromReceiver
        }
        val merged = ArrayList<HistorySample>(all.size)
        for ((k, p) in all.withIndex()) if (k == 0 || p.first.tMs != all[k - 1].first.tMs) merged.add(p.first)
        arr = merged
        trim()
        return add.size
    }

    fun compact(now: Long): Int {
        arr = ArrayList(compactSamples(arr, now, options))
        trim()
        return arr.size
    }

    // Merges stored samples with what was recorded meanwhile; on the same time the stored one wins.
    fun load(stored: List<HistorySample>): Int {
        val all = (stored + arr).sortedBy { it.tMs }
        val merged = ArrayList<HistorySample>(all.size)
        for ((i, s) in all.withIndex()) if (i == 0 || s.tMs != all[i - 1].tMs) merged.add(s)
        arr = merged
        trim()
        return arr.size
    }
}

// Decides when a status becomes a sample: every intervalMs, and at once when phase, climate or error change.
// A status whose time is not newer than the last sample is ignored.
class HistoryRecorder(private val intervalMs: Long = HistoryOptions().intervalMs) {
    private var lastT: Long? = null
    private var lastKey: String? = null
    private var gap = true

    fun markGap(v: Boolean = true) { gap = v }

    fun offer(status: Status?, nowMs: Long): HistorySample? {
        if (status == null) return null
        val key = "${status.phase}|${status.climateStatus}|${status.errorCode}"
        val last = lastT
        if (last != null && nowMs <= last) return null
        if (last != null && key == lastKey && nowMs - last < intervalMs) return null
        var s = historySampleOf(status, nowMs)
        if (gap || (last != null && nowMs - last > GAP_MS)) { s = s.copy(gap = true); gap = false }
        lastT = nowMs
        lastKey = key
        return s
    }
}

val HISTORY_CSV_HEADER = listOf(
    "Zeit", "Phase", "Phase_Text", "Leistung_W", "Kraftstoff_ml", "Kuehlmittel_C", "Innen_C", "Aussen_C", "Starterbatterie_V",
    "Klima_Status", "Ziel_C", "Luecke", "Boardbatterie_V", "Solar_PV_W", "Solar_Ertrag_Wh",
)

private val stampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

// German Excel style: ';' separator, ',' decimal, CRLF. Rounds half up like toFixed of the PWA.
fun historyCsv(
    samples: List<HistorySample>, zone: ZoneId = ZoneId.systemDefault(), decimal: Char = ',',
    phaseText: List<String>? = null, header: List<String> = HISTORY_CSV_HEADER,
): String {
    fun f(v: Double?, d: Int): String = if (v == null) "" else BigDecimal(v).setScale(d, RoundingMode.HALF_UP).toPlainString().replace('.', decimal)
    fun f(v: Int?, d: Int): String = f(v?.toDouble(), d)
    val sb = StringBuilder(header.joinToString(";")).append("\r\n")
    for (s in samples) {
        sb.append(listOf(
            stampFormat.format(Instant.ofEpochMilli(s.tMs).atZone(zone)),
            s.phase?.toString() ?: "",
            if (s.phase != null && phaseText != null) phaseText.getOrNull(s.phase).orEmpty() else "",
            f(s.powerW, 0), f(s.fuelUsedMl, 0), f(s.coolant, 1), f(s.interior, 1), f(s.outside, 1), f(s.starterV, 2),
            s.climateStatus?.toString() ?: "", f(s.targetC, 0), if (s.gap) "1" else "0",
            f(s.boardV, 2), f(s.pvW, 0), f(s.yieldWh, 0),
        ).joinToString(";")).append("\r\n")
    }
    return sb.toString()
}
