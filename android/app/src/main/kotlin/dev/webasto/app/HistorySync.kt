package dev.webasto.app

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import webasto.protocol.Commands
import webasto.protocol.HistoryLog
import webasto.protocol.HistoryOptions
import webasto.protocol.HistoryRecorder
import webasto.protocol.HistorySample
import webasto.protocol.Role
import webasto.protocol.Trip
import webasto.protocol.historySamples

sealed interface DownloadState {
    object Idle : DownloadState
    class Loading(val records: Int, val total: Int) : DownloadState
    class Done(val added: Int, val received: Int) : DownloadState
    object Unsupported : DownloadState
    class Failed(val failure: DownloadFailure, val message: String?, val code: Int?) : DownloadState
}

enum class TripsKind { IDLE, LOADING, OK, UNSUPPORTED, FAILED }

// trips (newest first) is set only for the demo unit, whose list is not stored.
class TripsState(
    val kind: TripsKind = TripsKind.IDLE,
    val failed: TripsResult.Failed? = null,
    val trips: List<Trip>? = null,
    val atMs: Long = 0,
)

class HistoryStats(val size: Int, val remote: Int, val firstMs: Long?)

fun interface TripSink { fun merge(receiver: String, trips: List<Trip>, ignitionOn: Boolean?) }

// Keeps the history of the watched unit while the app lives, whichever tab is open.
// Per connection: the live statuses become samples; after the first fresh status of a receiver the history download
// fills what the own recording is missing, then the trips are read and merged into the logbook. The history of a
// receiver is cached in Room; the demo unit stays in memory.
class HistorySync(
    private val scope: CoroutineScope,
    private val sessions: (address: String?) -> Flow<DeviceSession?>,
    private val store: HistoryStore,
    private val tripSink: TripSink,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val flushMs: Long = 30_000,
    private val options: HistoryOptions = HistoryOptions(),
    private val log: (String) -> Unit = {},
    // pause() takes effect after this time; a watch() of the same unit before that cancels it (a rotation stops and
    // starts the screen within a moment and must not restart the download).
    private val pauseGraceMs: Long = 2000,
    // True while something else needs the link for itself (a bulk transfer run): no download starts meanwhile.
    private val hold: Flow<Boolean> = flowOf(false),
) {
    private val lock = Any()
    private val logs = HashMap<String, HistoryLog>()
    private val pending = HashMap<String, MutableList<HistorySample>>()
    // Keys whose stored history was read successfully; only then is the store replaced from memory.
    private val loadedKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var job: Job? = null
    private var pauseJob: Job? = null
    @Volatile private var cacheReady = CompletableDeferred(Unit)
    @Volatile private var lastCompactMs = 0L

    private val _key = MutableStateFlow<String?>(null)
    private val _version = MutableStateFlow(0)
    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    private val _trips = MutableStateFlow(TripsState())
    private val _connected = MutableStateFlow(false)
    private val _receiver = MutableStateFlow(false)

    // The unit whose history is shown: its address, DEMO_KEY in demo mode, null without a unit.
    val key: StateFlow<String?> = _key.asStateFlow()

    // Rises when the stored part of the history changed (loaded, filled, cleared); live samples do not raise it.
    val version: StateFlow<Int> = _version.asStateFlow()
    val download: StateFlow<DownloadState> = _download.asStateFlow()
    val trips: StateFlow<TripsState> = _trips.asStateFlow()

    // A link of the watched unit is Ready.
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    // The Ready link is a receiver (the trip list and the history exist only there).
    val receiver: StateFlow<Boolean> = _receiver.asStateFlow()
    val persistent: Boolean get() = _key.value.let { it != null && it != DEMO_KEY }

    private fun bump() = _version.update { it + 1 }

    private fun logOf(key: String) = synchronized(lock) { logs.getOrPut(key) { HistoryLog(options) } }

    // Follows the unit with this address (the demo unit when demo is set). Calling it again for the same unit does nothing
    // while it runs (it also cancels a pause() still in its grace time); after a pause it starts again and keeps what is
    // in memory.
    @Synchronized
    fun watch(address: String?, demo: Boolean) {
        val key = if (demo) DEMO_KEY else address?.uppercase()
        pauseJob?.cancel()
        pauseJob = null
        val changed = key != _key.value
        if (!changed && job?.isActive == true) return
        job?.cancel()
        if (changed) {
            _key.value = key
            _download.value = DownloadState.Idle
            _trips.value = TripsState()
            synchronized(lock) { if (key == DEMO_KEY) { logs.remove(key); pending.remove(key) } }
            bump()
        }
        if (key == null) return
        val ready = CompletableDeferred<Unit>()
        cacheReady = ready
        job = scope.launch {
            try {
                ensureLoaded(key)
            } finally {
                ready.complete(Unit)
            }
            sessions(if (demo) null else address).collectLatest { s -> if (s != null) follow(key, s) }
        }
    }

    // Stops recording and downloading after the grace time (the screen is gone; a visit may use the link). The history
    // stays in memory and the pending samples are stored; watch() starts again.
    @Synchronized
    fun pause() {
        pauseJob?.cancel()
        pauseJob = null
        if (pauseGraceMs <= 0) {
            job?.cancel()
            job = null
            return
        }
        pauseJob = scope.launch {
            delay(pauseGraceMs)
            val me = coroutineContext[Job]
            synchronized(this@HistorySync) {
                if (pauseJob === me) {
                    pauseJob = null
                    job?.cancel()
                    job = null
                }
            }
        }
    }

    // Reads the stored history once per key. A failed or cancelled read leaves the key unloaded, so that nothing
    // replaces the store from the incomplete memory and the next call reads again.
    private suspend fun ensureLoaded(key: String) {
        if (key == DEMO_KEY || key in loadedKeys) return
        if (loadCache(key)) loadedKeys.add(key)
    }

    private suspend fun loadCache(key: String): Boolean {
        val rows = try {
            withContext(io) { store.load(key) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("HISTORY_LOAD_FAIL ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        synchronized(lock) {
            val l = logOf(key)
            l.load(rows)
            l.compact(clock())
        }
        lastCompactMs = clock()
        bump()
        return true
    }

    // ---- readers for the screen ----

    fun samplesSince(tMs: Long): List<HistorySample> = synchronized(lock) { _key.value?.let { logs[it] }?.since(tMs) ?: emptyList() }

    fun allSamples(): List<HistorySample> = samplesSince(Long.MIN_VALUE)

    fun stats(): HistoryStats = synchronized(lock) {
        val l = _key.value?.let { logs[it] }
        HistoryStats(l?.size ?: 0, l?.remoteCount() ?: 0, l?.samples()?.firstOrNull()?.tMs)
    }

    suspend fun clear() {
        val key = _key.value ?: return
        synchronized(lock) { logs[key]?.clear(); pending[key]?.clear() }
        if (key != DEMO_KEY) withContext(io) { runCatching { store.clear(key) } }
        bump()
    }

    // ---- one unit ----

    private suspend fun follow(key: String, session: DeviceSession) {
        var downAt = 0L
        session.state.collectLatest { st ->
            if (st is ConnState.Ready) connection(key, session, downAt) else downAt = clock()
        }
    }

    // Runs while the link is Ready; the end (link lost, another unit) cancels it.
    private suspend fun connection(key: String, session: DeviceSession, downAt: Long) {
        val recorder = HistoryRecorder(options.intervalMs)
        // The request asks for what is missing since the newest sample before this connection; the first live sample
        // of the connection comes before the download and must not count.
        val lastBefore = synchronized(lock) { logOf(key).last()?.tMs }
        _receiver.value = session.role == Role.RECEIVER
        _connected.value = true
        try {
            coroutineScope {
                launch { session.status.filterNotNull().collect { record(key, recorder, it) } }
                launch { while (true) { delay(flushMs); flush(key) } }
                launch { download(key, session, downAt, lastBefore) }
            }
        } finally {
            _connected.value = false
            _receiver.value = false
            withContext(NonCancellable) {
                flush(key)
                if (_download.value is DownloadState.Loading) _download.value = DownloadState.Idle
                if (_trips.value.kind == TripsKind.LOADING) _trips.value = TripsState()
            }
        }
    }

    private fun record(key: String, recorder: HistoryRecorder, sample: StatusSample) {
        val s = recorder.offer(sample.status, sample.receivedAtMs) ?: return
        synchronized(lock) {
            val l = logOf(key)
            if (l.last()?.let { it.tMs >= s.tMs } == true) return
            if (l.add(s)) pending.getOrPut(key) { ArrayList() }.add(s)
        }
    }

    private suspend fun flush(key: String) {
        if (key == DEMO_KEY) return
        val now = clock()
        if (now - lastCompactMs > COMPACT_EVERY_MS) {
            lastCompactMs = now
            synchronized(lock) { logOf(key).compact(now) }
            persistAll(key)
            return
        }
        val rows = synchronized(lock) { pending[key]?.let { val c = it.toList(); it.clear(); c } } ?: return
        if (rows.isEmpty()) return
        withContext(io) { runCatching { store.append(key, rows, now - options.maxMs) }.onFailure { log("HISTORY_SAVE_FAIL ${it.message}") } }
    }

    private suspend fun persistAll(key: String) {
        if (key == DEMO_KEY || key !in loadedKeys) return
        val snap = synchronized(lock) { pending[key]?.clear(); logOf(key).samples().toList() }
        withContext(io) { runCatching { store.replace(key, snap) }.onFailure { log("HISTORY_SAVE_FAIL ${it.message}") } }
    }

    // After the first fresh status of a receiver: history, then trips whatever the history result was.
    private suspend fun download(key: String, session: DeviceSession, downAt: Long, lastBefore: Long?) {
        session.status.first { it != null && it.receivedAtMs >= downAt }
        if (session.role != Role.RECEIVER) return
        hold.first { !it }
        cacheReady.await()
        ensureLoaded(key)
        downloadHistory(key, session, lastBefore)
        loadTrips(key, session)
    }

    private suspend fun downloadHistory(key: String, session: DeviceSession, lastBefore: Long?) {
        _download.value = DownloadState.Loading(0, 0)
        val now = clock()
        val age = Commands.historyMaxAgeMin(lastBefore, now, options.maxMs)
        runCatching { session.setTime() }
        var done: webasto.protocol.HistoryDownload? = null
        var failed: HistoryEvent.Failed? = null
        session.history(age).collect { ev ->
            when (ev) {
                is HistoryEvent.Progress -> _download.value = DownloadState.Loading(ev.records, ev.total)
                is HistoryEvent.Done -> done = ev.download
                is HistoryEvent.Failed -> failed = ev
            }
        }
        val d = done
        if (d == null) {
            val f = failed
            _download.value = if (f == null) DownloadState.Idle
            else if (f.failure == DownloadFailure.UNSUPPORTED) DownloadState.Unsupported
            else DownloadState.Failed(f.failure, f.message, f.code)
            return
        }
        val t = clock()
        val samples: List<HistorySample>
        val added: Int
        try {
            samples = historySamples(d)
            added = synchronized(lock) { logOf(key).let { l -> l.fill(samples, t).also { l.compact(t) } } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("HISTORY_DATA_FAIL ${e.javaClass.simpleName}: ${e.message}")
            _download.value = DownloadState.Failed(DownloadFailure.DATA, e.message, null)
            return
        }
        lastCompactMs = t
        persistAll(key)
        bump()
        _download.value = DownloadState.Done(added, samples.size)
    }

    private suspend fun loadTrips(key: String, session: DeviceSession) {
        _trips.value = TripsState(TripsKind.LOADING)
        when (val r = session.trips()) {
            is TripsResult.Ok -> {
                if (key != DEMO_KEY) withContext(io) { runCatching { tripSink.merge(key, r.trips, session.status.value?.status?.ignitionOn) }.onFailure { log("TRIPS_SAVE_FAIL ${it.message}") } }
                _trips.value = TripsState(TripsKind.OK, trips = if (key == DEMO_KEY) r.trips.reversed() else null, atMs = clock())
            }
            is TripsResult.Failed ->
                _trips.value = TripsState(if (r.failure == DownloadFailure.UNSUPPORTED) TripsKind.UNSUPPORTED else TripsKind.FAILED, r)
        }
    }

    companion object {
        const val DEMO_KEY = "demo"
        private const val COMPACT_EVERY_MS = 3600000L

        @Volatile private var instance: HistorySync? = null

        fun of(ctx: Context): HistorySync = instance ?: synchronized(this) {
            instance ?: run {
                val app = ctx.applicationContext
                val db = AppDb.get(app)
                HistorySync(
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> AppLog.add(app, "HISTORY_FAIL ${e.javaClass.simpleName}: ${e.message}") }),
                    sessions = Links.of(app)::session,
                    hold = combine(BulkRunner.of(app).state.map { it.running }, OtaRunner.of(app).state.map { it.active }) { a, b -> a || b },
                    store = RoomHistoryStore(db.history()),
                    tripSink = TripSink { receiver, trips, ignitionOn -> HomeSource.of(app).merge(db.log(), receiver, trips, ignitionOn) },
                    log = { AppLog.add(app, it) },
                ).also { instance = it }
            }
        }
    }
}
