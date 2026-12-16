package dev.webasto.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import webasto.protocol.GAP_MS
import webasto.protocol.HistorySample
import webasto.protocol.Status
import webasto.protocol.historySampleOf

// Decides when a status becomes a sample (createRecorder of pwa/history.js): every intervalMs, and at once when phase,
// climate status or error change. The first sample after markGap, or after a stretch longer than GAP_MS, starts a line.
class StatusRecorder(private val intervalMs: Long = 5000) {
    private var lastT: Long? = null
    private var lastKey: Triple<Int, Int, Int>? = null
    private var gap = true

    fun markGap() { gap = true }

    fun offer(s: Status, nowMs: Long): HistorySample? {
        val key = Triple(s.phase, s.climateStatus, s.errorCode)
        val t = lastT
        if (t != null && nowMs <= t) return null
        if (t != null && key == lastKey && nowMs - t < intervalMs) return null
        val g = gap || (t != null && nowMs - t > GAP_MS)
        gap = false
        lastT = nowMs
        lastKey = key
        return historySampleOf(s, nowMs, g)
    }
}

// The newest samples of the live link, for the curves on the overview. It keeps WINDOW_MS and a margin.
class TrendBuffer(private val windowMs: Long = WINDOW_MS) {
    private val _samples = MutableStateFlow<List<HistorySample>>(emptyList())
    val samples: StateFlow<List<HistorySample>> get() = _samples

    @Synchronized
    fun add(s: HistorySample) {
        val cut = s.tMs - windowMs - MARGIN_MS
        _samples.value = (_samples.value + s).dropWhile { it.tMs < cut }
    }

    // Older samples from elsewhere (the history cache); samples that are already there are ignored.
    @Synchronized
    fun seed(older: List<HistorySample>) {
        val have = _samples.value
        val first = have.firstOrNull()?.tMs ?: Long.MAX_VALUE
        _samples.value = (older.filter { it.tMs < first }.sortedBy { it.tMs } + have)
    }

    companion object {
        const val WINDOW_MS = 30 * 60_000L
        const val MARGIN_MS = 60_000L
    }
}

// One buffer for the session that the screen shows, kept above the tab switch (the tabs leave the composition).
// A new session starts an empty buffer. The collection runs in its own scope and ends with the next session.
object LiveTrend {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var current: DeviceSession? = null
    private var job: Job? = null
    private val _buffer = MutableStateFlow(TrendBuffer())
    val buffer: StateFlow<TrendBuffer> get() = _buffer

    @Synchronized
    fun attach(session: DeviceSession) {
        if (current === session) return
        job?.cancel()
        current = session
        val b = TrendBuffer()
        _buffer.value = b
        job = collect(scope, session, b)
    }

    fun collect(scope: CoroutineScope, session: DeviceSession, into: TrendBuffer, rec: StatusRecorder = StatusRecorder()): Job = scope.launch {
        launch { session.state.collect { if (it != ConnState.Ready) rec.markGap() } }
        session.status.filterNotNull().collect { rec.offer(it.status, it.receivedAtMs)?.let(into::add) }
    }
}
