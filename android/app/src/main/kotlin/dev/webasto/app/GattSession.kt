package dev.webasto.app

import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import webasto.protocol.CmdResult
import webasto.protocol.CommandResult
import webasto.protocol.Commands
import webasto.protocol.Handshake
import webasto.protocol.HistoryFeed
import webasto.protocol.HistoryReader
import webasto.protocol.LogStream
import webasto.protocol.Proto
import webasto.protocol.Setup
import webasto.protocol.SetupVerdict
import webasto.protocol.Timing
import webasto.protocol.TripFeed
import webasto.protocol.TripReader
import webasto.protocol.Info
import webasto.protocol.isCompatibleProfile
import webasto.protocol.parseResult
import webasto.protocol.parseStatus

// One authenticated connection over a GattTransport, with the semantics of pwa/ble.js: handshake, sealed frames opened in
// arrival order by one coroutine, one command at a time, reconnect with back-off, no retry after a wrong passphrase or an
// incompatible firmware. The scope's dispatcher must be serial (limitedParallelism(1)); all state lives on it.
// The key (K, or Kp for a setup connection) is copied and wiped by close(). Nothing secret is logged.
class GattSession(
    override val address: String,
    private val transport: GattTransport,
    key: ByteArray?,
    private val scope: CoroutineScope,
    private val provisioning: Boolean = false,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) : DeviceSession {
    private sealed interface Rx {
        class Frame(val uuid: String, val bytes: ByteArray) : Rx
        class Lost(val reason: String) : Rx
    }

    private inner class Conn : GattTransport.Listener {
        val inbox = Channel<Rx>(Channel.UNLIMITED)
        var session: webasto.protocol.Session? = null
        var rxJob: Job? = null
        var hasHistory = false
        val lostSignal = CompletableDeferred<String>()

        override fun onNotification(uuid: String, bytes: ByteArray) { inbox.trySend(Rx.Frame(uuid, bytes)) }
        override fun onDisconnected(reason: String) { inbox.trySend(Rx.Lost(reason)) }
    }

    private class Pending(val id: Int, val onStage: (CommandResult) -> Unit) {
        val done = CompletableDeferred<CommandOutcome>()
        var last: CommandResult? = null
    }

    private sealed interface Step {
        object More : Step
        object Done : Step
        class Error(val reason: String) : Step
    }

    private sealed interface DlEnd {
        object Finished : DlEnd
        object Timeout : DlEnd
        class Rejected(val outcome: CommandOutcome) : DlEnd
        class Bad(val reason: String) : DlEnd
    }

    private val dispatcher = scope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    private val lock = Any()
    private var key: ByteArray? = key?.copyOf()
    private var job: Job? = null
    private var closed = false
    @Volatile private var retry = true

    private val _state = MutableStateFlow<ConnState>(ConnState.Disconnected())
    private val _info = MutableStateFlow<Info?>(null)
    private val _status = MutableStateFlow<StatusSample?>(null)
    private val _busy = MutableStateFlow(false)
    private val _log = MutableSharedFlow<String>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val logStream = LogStream()

    override val state: StateFlow<ConnState> get() = _state
    override val info: StateFlow<Info?> get() = _info
    override val status: StateFlow<StatusSample?> get() = _status
    override val busy: StateFlow<Boolean> get() = _busy
    override val logLines: SharedFlow<String> get() = _log
    override fun logSnapshot(): List<String> = logStream.lines()

    @Volatile private var conn: Conn? = null
    @Volatile private var pending: Pending? = null
    @Volatile private var histSink: Channel<ByteArray>? = null
    private var cmdId = 0

    // ---- lifecycle ----

    override fun start(retry: Boolean) {
        synchronized(lock) {
            if (closed) return
            if (job?.isActive == true) {
                this.retry = this.retry || retry
                return
            }
            this.retry = retry
            val prev = job
            // A waiter must not see the Failed of the last run as the result of this one.
            _state.value = ConnState.Connecting
            job = scope.launch { prev?.join(); runLoop() }
        }
    }

    override fun stop(): Job {
        val j = synchronized(lock) { job }
        j?.cancel()
        return j ?: Job().also { it.complete() }
    }

    override fun close(): Job {
        val j = synchronized(lock) { closed = true; job }
        j?.cancel()
        return scope.launch { j?.join(); key?.fill(0); key = null }
    }

    private suspend fun runLoop() {
        var attempt = 0
        try {
            while (true) {
                val c = Conn()
                conn = c
                transport.listener = c
                var failure: LinkException? = null
                try {
                    openOnce(c)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e as? LinkException ?: LinkException(e.message ?: e.javaClass.simpleName)
                }
                if (failure == null) {
                    attempt = 0
                    _state.value = ConnState.Ready
                    val why = c.lostSignal.await()
                    log("LOST $why")
                    teardown(c)
                    if (!retry) return
                } else {
                    log("OPEN_FAIL ${failure.reason} ${failure.message}")
                    teardown(c)
                    val fatal = failure.reason == FailReason.WRONG_PASSPHRASE || failure.reason == FailReason.INCOMPATIBLE_FIRMWARE
                    if (fatal || !retry || attempt >= Timing.MAX_ATTEMPTS) {
                        _state.value = ConnState.Failed(failure.reason, failure.message ?: Texts.CONNECT_FAILED)
                        return
                    }
                }
                val s = Timing.BACKOFF_S[minOf(attempt, Timing.BACKOFF_S.size - 1)]
                attempt++
                _state.value = ConnState.Disconnected(s)
                delay(s * 1000L)
            }
        } finally {
            withContext(NonCancellable) {
                teardown(conn)
                if (_state.value !is ConnState.Failed) _state.value = ConnState.Disconnected()
            }
        }
    }

    private suspend fun teardown(c: Conn?) {
        c ?: return
        c.rxJob?.cancel()
        c.inbox.close()
        if (conn === c) conn = null
        histSink?.close()
        histSink = null
        finishPending(CommandFailure.DISCONNECTED)
        withTimeoutOrNull(DISCONNECT_WAIT_MS) { runCatching { transport.disconnect() } }
    }

    // ---- connect and handshake ----

    private suspend fun openOnce(c: Conn) {
        val k = key ?: throw LinkException(Texts.KEY_MISSING, FailReason.WRONG_PASSPHRASE)
        _state.value = ConnState.Connecting
        if (withTimeoutOrNull(CONNECT_TIMEOUT_MS) { transport.connect(); true } == null) {
            throw LinkException(Texts.TIMEOUT, FailReason.TIMEOUT)
        }
        if (!transport.hasCharacteristic(Proto.INFO_UUID) || !transport.hasCharacteristic(Proto.AUTH_UUID)) {
            throw LinkException(Texts.INCOMPATIBLE_FIRMWARE, FailReason.INCOMPATIBLE_FIRMWARE)
        }
        if (!isCompatibleProfile(transport.read(Proto.INFO_UUID))) {
            throw LinkException(Texts.INCOMPATIBLE_PROFILE, FailReason.INCOMPATIBLE_FIRMWARE)
        }
        val needed = if (provisioning) listOf(Proto.COMMAND_UUID, Proto.RESULT_UUID)
        else listOf(Proto.STATUS_UUID, Proto.COMMAND_UUID, Proto.RESULT_UUID)
        needed.firstOrNull { !transport.hasCharacteristic(it) }?.let { throw LinkException("Characteristic fehlt") }

        _state.value = ConnState.Authenticating
        transport.subscribe(Proto.AUTH_UUID)
        val cn = Handshake.randomNonce()
        transport.write(Proto.AUTH_UUID, Handshake.hello(cn))
        val challenge = awaitAuth(c)
        val proof = Handshake.proof(k, cn, challenge) ?: throw LinkException(Texts.WRONG_PASSPHRASE, FailReason.WRONG_PASSPHRASE)
        transport.write(Proto.AUTH_UUID, proof.message)
        val ok = awaitAuth(c)
        if (ok.isEmpty() || ok[0].toInt() != Proto.OK) throw LinkException(Texts.PASSPHRASE_WRONG, FailReason.WRONG_PASSPHRASE)
        val accepted = Handshake.accept(proof.sk, ok) ?: throw LinkException(Texts.AUTH_FAILED, FailReason.WRONG_PASSPHRASE)
        c.session = accepted.session
        c.hasHistory = !provisioning && transport.hasCharacteristic(Proto.HISTORY_UUID)
        _info.value = accepted.info
        log("AUTH_OK role=${accepted.info.role} fw=${accepted.info.fw}")
        c.rxJob = scope.launch { rxLoop(c) }

        if (c.hasHistory) transport.subscribe(Proto.HISTORY_UUID)
        transport.subscribe(Proto.RESULT_UUID)
        // The unit sends the current Status once after this subscription.
        if (!provisioning) transport.subscribe(Proto.STATUS_UUID)
    }

    private suspend fun awaitAuth(c: Conn): ByteArray = withTimeoutOrNull(Timing.AUTH_TIMEOUT_MS) {
        var out: ByteArray? = null
        while (out == null) {
            when (val m = c.inbox.receive()) {
                is Rx.Frame -> if (m.uuid == Proto.AUTH_UUID) out = m.bytes
                is Rx.Lost -> throw LinkException(m.reason)
            }
        }
        out
    } ?: throw LinkException(Texts.AUTH_TIMEOUT, FailReason.TIMEOUT)

    // ---- receiving ----

    private suspend fun rxLoop(c: Conn) {
        for (m in c.inbox) {
            when (m) {
                is Rx.Lost -> {
                    c.lostSignal.complete(m.reason)
                    finishPending(CommandFailure.DISCONNECTED)
                    histSink?.close()
                    return
                }
                is Rx.Frame -> try { handleFrame(c, m) } catch (e: CancellationException) { throw e } catch (e: Exception) { log("RX_ERROR ${e.javaClass.simpleName}") }
            }
        }
    }

    private fun chrOf(uuid: String): Int = when (uuid) {
        Proto.STATUS_UUID -> Proto.CHR_STATUS
        Proto.RESULT_UUID -> Proto.CHR_RESULT
        Proto.HISTORY_UUID -> Proto.CHR_HISTORY
        Proto.LOG_UUID -> Proto.CHR_LOG
        else -> -1
    }

    private fun handleFrame(c: Conn, m: Rx.Frame) {
        val n = chrOf(m.uuid)
        if (n < 0) return
        val pt = c.session?.open(n, m.bytes)
        if (pt == null) {
            log("DROP chr=$n len=${m.bytes.size}")
            return
        }
        when (n) {
            Proto.CHR_STATUS -> parseStatus(pt)?.let { _status.value = StatusSample(it, clock()) } ?: log("STATUS unreadable")
            Proto.CHR_RESULT -> parseResult(pt)?.let { handleResult(it) }
            Proto.CHR_HISTORY -> histSink?.trySend(pt)
            Proto.CHR_LOG -> logStream.push(pt).forEach { _log.tryEmit(it) }
        }
    }

    private fun handleResult(r: CommandResult) {
        val p = pending ?: return
        if (r.cmdId != p.id) return
        p.last = r
        runCatching { p.onStage(r) }
        if (r.final) p.done.complete(if (r.done) CommandOutcome(true, r, null) else CommandOutcome(false, r, CommandFailure.DEVICE))
    }

    private fun finishPending(f: CommandFailure) {
        val p = pending ?: return
        p.done.complete(CommandOutcome.failed(f, last = p.last))
    }

    // ---- commands ----

    private fun isReady() = _state.value is ConnState.Ready

    override fun nextCmdId(): Int = Commands.nextCmdId(cmdId)

    override suspend fun command(cmd: Cmd, onStage: (CommandResult) -> Unit): CommandOutcome = withContext(dispatcher) {
        sendFrame({ id -> runCatching { cmd.encode(id) }.getOrNull() }, null, cmd.timeoutMs, onStage)
    }

    // One command at a time. frame returns null for a command that cannot be built.
    private suspend fun sendFrame(frame: (Int) -> ByteArray?, fixedId: Int?, timeoutMs: Long, onStage: (CommandResult) -> Unit): CommandOutcome {
        val c = conn
        if (!isReady() || c == null) return CommandOutcome.failed(CommandFailure.NOT_CONNECTED)
        if (pending != null) return CommandOutcome.failed(CommandFailure.BUSY)
        val id = fixedId ?: Commands.nextCmdId(cmdId)
        val data = frame(id) ?: return CommandOutcome.failed(CommandFailure.REFUSED)
        cmdId = id
        val p = Pending(id, onStage)
        pending = p
        _busy.value = true
        try {
            try {
                transport.write(Proto.COMMAND_UUID, c.session!!.seal(Proto.CHR_COMMAND, data))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return CommandOutcome.failed(CommandFailure.SEND_FAILED, e.message)
            }
            return withTimeoutOrNull(timeoutMs) { p.done.await() } ?: CommandOutcome.failed(CommandFailure.TIMEOUT, last = p.last)
        } finally {
            if (pending === p) pending = null
            _busy.value = false
        }
    }

    override suspend fun setTime(epochS: Long): CommandOutcome = command(Cmd.timeSet(epochS))

    override suspend fun console(text: String): CommandOutcome = command(Cmd.console(text))

    override suspend fun setup(frames: List<ByteArray>): SetupOutcome = withContext(dispatcher) {
        val verdicts = mutableListOf<SetupVerdict>()
        for (f in frames) {
            val id = if (f.size >= 2) f[1].toInt() and 0xFF else 0
            val o = if (id == 0) CommandOutcome.failed(CommandFailure.REFUSED)
            else sendFrame({ f }, id, Timing.CMD_TIMEOUT_MS) {}
            val v = when (o.failure) {
                CommandFailure.BUSY -> SetupVerdict.BUSY
                CommandFailure.REFUSED -> SetupVerdict.FAILED
                else -> Setup.verdict(o.result)
            }
            verdicts.add(v)
            if (v != SetupVerdict.OK) break
        }
        SetupOutcome(verdicts, frames.size)
    }

    // ---- log ----

    override suspend fun logStart(): Boolean = withContext(dispatcher) {
        if (!isReady() || !transport.hasCharacteristic(Proto.LOG_UUID)) return@withContext false
        try { transport.subscribe(Proto.LOG_UUID); true } catch (e: LinkException) { false }
    }

    override suspend fun logStop() = withContext(dispatcher) {
        if (isReady()) runCatching { transport.unsubscribe(Proto.LOG_UUID) }
        Unit
    }

    // ---- history and trips ----

    // Feeds the frames of one download after the command; ends on the end marker, an error, the idle time or a rejection.
    private suspend fun download(cmd: Cmd, feed: (ByteArray) -> Step): DlEnd = coroutineScope {
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        histSink = frames
        val sent = async { sendFrame({ id -> runCatching { cmd.encode(id) }.getOrNull() }, null, cmd.timeoutMs) {} }
        try {
            var wait = Timing.CMD_TIMEOUT_MS
            var sentDone = false
            var out: DlEnd? = null
            while (out == null) {
                val ev: Any? = withTimeoutOrNull(wait) {
                    select<Any> {
                        frames.onReceiveCatching { it.getOrNull() ?: Closed }
                        if (!sentDone) sent.onAwait { it }
                    }
                }
                when (ev) {
                    null -> out = DlEnd.Timeout
                    is ByteArray -> when (val st = feed(ev)) {
                        Step.More -> wait = Timing.HISTORY_IDLE_MS
                        Step.Done -> out = DlEnd.Finished
                        is Step.Error -> out = DlEnd.Bad(st.reason)
                    }
                    is CommandOutcome -> if (!ev.ok) out = DlEnd.Rejected(ev) else { sentDone = true; wait = Timing.HISTORY_IDLE_MS }
                    else -> out = DlEnd.Rejected(CommandOutcome.failed(CommandFailure.DISCONNECTED))
                }
            }
            out
        } finally {
            if (histSink === frames) histSink = null
            sent.cancel()
        }
    }

    private object Closed

    override fun history(maxAgeMin: Int): Flow<HistoryEvent> = channelFlow {
        var last: HistoryEvent.Failed? = null
        for (attempt in 0 until 2) {
            if (!isReady()) break
            val r = withContext(dispatcher) { historyOnce(maxAgeMin) { trySend(it) } }
            if (r is HistoryEvent.Done) { send(r); return@channelFlow }
            last = r as HistoryEvent.Failed
            if (last.final) break
        }
        send(last ?: HistoryEvent.Failed(DownloadFailure.NOT_CONNECTED, Texts.NOT_CONNECTED, true))
    }

    private suspend fun historyOnce(maxAgeMin: Int, progress: (HistoryEvent.Progress) -> Unit): HistoryEvent {
        if (!isReady()) return HistoryEvent.Failed(DownloadFailure.NOT_CONNECTED, Texts.NOT_CONNECTED)
        if (conn?.hasHistory != true) return HistoryEvent.Failed(DownloadFailure.UNSUPPORTED, Texts.NO_HISTORY, true)
        if (histSink != null || pending != null) return HistoryEvent.Failed(DownloadFailure.BUSY, Texts.COMMAND_RUNNING)
        val reader = HistoryReader()
        var total = 0
        var got = 0
        var recBytes = 16
        val end = download(Cmd(Proto.OP_HISTORY_GET, maxAgeMin) { Commands.historyGet(it, maxAgeMin) }) { b ->
            when (val f = reader.feed(b, clock())) {
                HistoryFeed.More -> {
                    if (b.size >= 19 && b[0].toInt() == 0) {
                        total = (b[4].toInt() and 0xFF) or ((b[5].toInt() and 0xFF) shl 8)
                        recBytes = (b[18].toInt() and 0xFF).coerceAtLeast(1)
                    } else if (b.size >= 2 && b[0].toInt() == 1) got += (b.size - 2) / recBytes
                    progress(HistoryEvent.Progress(got, total))
                    Step.More
                }
                HistoryFeed.Done -> Step.Done
                is HistoryFeed.Error -> Step.Error(f.reason)
            }
        }
        return when (end) {
            DlEnd.Finished -> reader.result()?.let { HistoryEvent.Done(it) } ?: HistoryEvent.Failed(DownloadFailure.DATA, "header missing")
            DlEnd.Timeout -> HistoryEvent.Failed(DownloadFailure.TIMEOUT, Texts.HISTORY_TIMEOUT)
            is DlEnd.Bad -> HistoryEvent.Failed(DownloadFailure.DATA, end.reason)
            is DlEnd.Rejected -> {
                val o = end.outcome
                // An answer of the unit (Unsupported, Busy, low memory) is final; a lost link or a timeout is not.
                HistoryEvent.Failed(failureOf(o), null, final = o.result != null, code = o.result?.result)
            }
        }
    }

    private fun failureOf(o: CommandOutcome): DownloadFailure = when {
        o.result?.result == CmdResult.UNSUPPORTED -> DownloadFailure.UNSUPPORTED
        o.result?.result == CmdResult.BUSY -> DownloadFailure.BUSY
        o.failure == CommandFailure.DEVICE -> DownloadFailure.DEVICE
        o.failure == CommandFailure.TIMEOUT -> DownloadFailure.TIMEOUT
        o.failure == CommandFailure.BUSY -> DownloadFailure.BUSY
        o.failure == CommandFailure.NOT_CONNECTED -> DownloadFailure.NOT_CONNECTED
        else -> DownloadFailure.DISCONNECTED
    }

    override suspend fun trips(retryBusy: Boolean): TripsResult {
        var r = withContext(dispatcher) { tripsOnce() }
        if (retryBusy && r is TripsResult.Failed && r.failure == DownloadFailure.BUSY) {
            delay(Timing.TRIPS_RETRY_MS)
            r = withContext(dispatcher) { tripsOnce() }
        }
        return r
    }

    private suspend fun tripsOnce(): TripsResult {
        if (!isReady()) return TripsResult.Failed(DownloadFailure.NOT_CONNECTED, Texts.NOT_CONNECTED)
        if (conn?.hasHistory != true) return TripsResult.Failed(DownloadFailure.UNSUPPORTED, Texts.NO_HISTORY)
        if (histSink != null || pending != null) return TripsResult.Failed(DownloadFailure.BUSY, Texts.COMMAND_RUNNING)
        val reader = TripReader()
        val end = download(Cmd(Proto.OP_TRIPS_GET) { Commands.tripsGet(it) }) { b ->
            when (val f = reader.feed(b)) {
                TripFeed.More -> Step.More
                TripFeed.Done -> Step.Done
                is TripFeed.Error -> Step.Error(f.reason)
            }
        }
        return when (end) {
            DlEnd.Finished -> TripsResult.Ok(reader.result())
            DlEnd.Timeout -> TripsResult.Failed(DownloadFailure.TIMEOUT, Texts.TRIPS_TIMEOUT)
            is DlEnd.Bad -> TripsResult.Failed(DownloadFailure.DATA, end.reason)
            is DlEnd.Rejected -> TripsResult.Failed(failureOf(end.outcome), null, end.outcome.result?.result)
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val DISCONNECT_WAIT_MS = 3_000L
    }
}
