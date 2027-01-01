package dev.webasto.app

import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import webasto.protocol.Bulk
import webasto.protocol.BulkCrc
import webasto.protocol.BulkFailure
import webasto.protocol.BulkNote
import webasto.protocol.BulkParams
import webasto.protocol.BulkResult
import webasto.protocol.BulkSender
import webasto.protocol.CmdResult
import webasto.protocol.CommandResult
import webasto.protocol.Commands
import webasto.protocol.Handshake
import webasto.protocol.Ota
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
import webasto.protocol.KeyExchange
import webasto.protocol.Keyx
import webasto.protocol.LightStatus
import webasto.protocol.Role
import webasto.protocol.parseLightStatus
import webasto.protocol.isCompatibleProfile
import webasto.protocol.parseBulkNote
import webasto.protocol.parseResult
import webasto.protocol.parseStatus

// One authenticated connection over a GattTransport, handshake, sealed frames opened in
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
    // Setup of the light without a code: Kp comes from a key exchange on this connection, key is null.
    private val keyExchange: Boolean = false,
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
    // Set under the lock when the run has decided to end; a start() after that begins a new run.
    private var finishing = false
    private var backoffWake: CompletableDeferred<Unit>? = null
    @Volatile private var retry = true
    // Set while a bulk test drops the link on purpose to change the MTU: the run loop reconnects even without retry.
    @Volatile private var holdRetry = false
    // Set by the ride-along (keepReconnecting): reconnect without limit, independent of the retry setting and of holdRetry.
    @Volatile private var rideRetry = false
    // stop() was the last word: keepReconnecting must not start the run again.
    @Volatile private var userStopped = false

    private val _state = MutableStateFlow<ConnState>(ConnState.Disconnected())
    private val _info = MutableStateFlow<Info?>(null)
    private val _status = MutableStateFlow<StatusSample?>(null)
    private val _light = MutableStateFlow<LightStatus?>(null)
    private val _busy = MutableStateFlow(false)
    private val _log = MutableSharedFlow<String>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val logStream = LogStream()

    override val state: StateFlow<ConnState> get() = _state
    override val info: StateFlow<Info?> get() = _info
    override val status: StateFlow<StatusSample?> get() = _status
    override val light: StateFlow<LightStatus?> get() = _light
    override val busy: StateFlow<Boolean> get() = _busy
    override val logLines: SharedFlow<String> get() = _log
    override fun logSnapshot(): List<String> = logStream.lines()

    @Volatile private var conn: Conn? = null
    @Volatile private var pending: Pending? = null
    @Volatile private var histSink: Channel<ByteArray>? = null
    // Notifications of the BULK characteristic while a transfer test runs.
    @Volatile private var bulkSink: Channel<ByteArray>? = null
    // The MTU the next connect asks for (0 = none); a bulk test with another MTU sets it and reconnects.
    @Volatile private var nextMtu = DEFAULT_MTU
    // The MTU the live connection asked for.
    @Volatile private var connMtu = DEFAULT_MTU
    // A download stream is open: other commands get Busy so that they do not interleave with its frames.
    @Volatile private var downloading = false
    // An OTA owns the link from its Start until the answer to its Finish (the device keeps the transfer open after DONE).
    @Volatile private var otaOpen = false
    private var cmdId = 0

    // ---- lifecycle ----

    override fun start(retry: Boolean) {
        synchronized(lock) {
            if (closed) return
            if (job?.isActive == true && !finishing) {
                this.retry = this.retry || retry
                // A reconnect waiting in its back-off tries at once.
                backoffWake?.complete(Unit)
                return
            }
            this.retry = retry
            userStopped = false
            launchRun()
        }
    }

    // Under the lock.
    private fun launchRun() {
        finishing = false
        val prev = job
        // A waiter must not see the Failed of the last run as the result of this one.
        _state.value = ConnState.Connecting
        job = scope.launch { prev?.join(); runLoop() }
    }

    override fun keepReconnecting(on: Boolean) {
        synchronized(lock) {
            rideRetry = on
            val ended = job != null && (job?.isActive != true || finishing)
            if (on && ended && !closed && !userStopped && _state.value is ConnState.Disconnected) launchRun()
        }
    }

    override fun stop(): Job {
        val j = synchronized(lock) { userStopped = true; job }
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
                    if (endRun(null)) return
                } else {
                    log("OPEN_FAIL ${failure.reason} ${failure.message}")
                    teardown(c)
                    val fatal = failure.reason == FailReason.WRONG_PASSPHRASE || failure.reason == FailReason.INCOMPATIBLE_FIRMWARE
                    val failed = ConnState.Failed(failure.reason, failure.message ?: Texts.CONNECT_FAILED)
                    if (endRun(failed, force = fatal || (attempt >= Timing.MAX_ATTEMPTS && !rideRetry))) return
                }
                val s = Timing.BACKOFF_S[minOf(attempt, Timing.BACKOFF_S.size - 1)]
                attempt++
                _state.value = ConnState.Disconnected(s)
                val wake = CompletableDeferred<Unit>()
                synchronized(lock) { backoffWake = wake }
                try {
                    withTimeoutOrNull(s * 1000L) { wake.await() }
                } finally {
                    synchronized(lock) { if (backoffWake === wake) backoffWake = null }
                }
            }
        } finally {
            withContext(NonCancellable) {
                teardown(conn)
                if (_state.value !is ConnState.Failed) _state.value = ConnState.Disconnected()
            }
        }
    }

    // Decides under the lock whether the run ends (no retry, or force); a start() racing with this either sees the retry
    // or begins a new run, never a run that is about to return. failed is the state to leave behind.
    private fun endRun(failed: ConnState.Failed?, force: Boolean = false): Boolean = synchronized(lock) {
        val end = force || (!retry && !holdRetry && !rideRetry)
        if (end) {
            finishing = true
            if (failed != null) _state.value = failed
        }
        end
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
        if (!keyExchange && key == null) throw LinkException(Texts.KEY_MISSING, FailReason.WRONG_PASSPHRASE)
        _state.value = ConnState.Connecting
        transport.requestMtuOnConnect(nextMtu)
        connMtu = nextMtu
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
        val k = if (keyExchange) exchangeKey(c) else key!!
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

    // A device without an open window answers FAIL.
    private suspend fun exchangeKey(c: Conn): ByteArray {
        if (transport.mtu < Keyx.MIN_MTU) throw LinkException("MTU ${transport.mtu} zu klein")
        val kx = KeyExchange()
        transport.write(Proto.AUTH_UUID, kx.message)
        return kx.key(awaitAuth(c)) ?: throw LinkException(Texts.PAIR_CLOSED, FailReason.WRONG_PASSPHRASE)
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
        if (m.uuid == Proto.BULK_UUID) {
            bulkSink?.trySend(m.bytes)
            return
        }
        val n = chrOf(m.uuid)
        if (n < 0) return
        val pt = c.session?.open(n, m.bytes)
        if (pt == null) {
            log("DROP chr=$n len=${m.bytes.size}")
            return
        }
        when (n) {
            // The light has its own layout under the same version byte: never read it as a heater status.
            Proto.CHR_STATUS -> if (_info.value?.role == Role.LIGHT) {
                parseLightStatus(pt)?.let { _light.value = it } ?: log("STATUS unreadable")
            } else {
                parseStatus(pt)?.let { _status.value = StatusSample(it, clock()) } ?: log("STATUS unreadable")
            }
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
        sendFrame({ id -> runCatching { cmd.encode(id) }.getOrNull() }, null, cmd.timeoutMs, onStage = onStage)
    }

    // One command at a time. frame returns null for a command that cannot be built.
    private suspend fun sendFrame(
        frame: (Int) -> ByteArray?,
        fixedId: Int?,
        timeoutMs: Long,
        ofDownload: Boolean = false,
        onStage: (CommandResult) -> Unit,
    ): CommandOutcome {
        val c = conn
        if (!isReady() || c == null) return CommandOutcome.failed(CommandFailure.NOT_CONNECTED)
        if (pending != null || ((downloading || otaOpen) && !ofDownload)) return CommandOutcome.failed(CommandFailure.BUSY)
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
    // The stream may outlast the command timeout: the wait is for the next frame (restarted by every frame), capped
    // overall by DOWNLOAD_CAP_MS; the command itself waits up to the cap for its final result.
    private suspend fun download(cmd: Cmd, feed: (ByteArray) -> Step): DlEnd = coroutineScope {
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        histSink = frames
        downloading = true
        val sent = async { sendFrame({ id -> runCatching { cmd.encode(id) }.getOrNull() }, null, DOWNLOAD_CAP_MS, ofDownload = true) {} }
        try {
            withTimeoutOrNull(DOWNLOAD_CAP_MS) {
                var wait = cmd.timeoutMs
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
            } ?: DlEnd.Timeout
        } finally {
            if (histSink === frames) histSink = null
            downloading = false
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

    // ---- bulk transfer test ----

    override suspend fun bulkTest(p: BulkParams): BulkResult = withContext(dispatcher) {
        try {
            bulkOnce(p) { Bulk.payload(p.total, image = p.mode == Bulk.MODE_FLASH) to Cmd.bulkTest(p.mode, p.total, p.window, p.timeoutMs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            BulkResult.failed(p, BulkFailure.PROTOCOL, e.javaClass.simpleName)
        }
    }

    private fun bulkFailure(o: CommandOutcome): BulkFailure = when {
        o.result?.result == CmdResult.UNSUPPORTED -> BulkFailure.UNSUPPORTED
        o.result?.result == CmdResult.BUSY -> BulkFailure.BUSY
        o.result?.result == CmdResult.TIMEOUT -> BulkFailure.TIMEOUT
        o.failure == CommandFailure.DEVICE -> BulkFailure.DEVICE
        o.failure == CommandFailure.TIMEOUT -> BulkFailure.TIMEOUT
        o.failure == CommandFailure.BUSY -> BulkFailure.BUSY
        o.failure == CommandFailure.NOT_CONNECTED -> BulkFailure.NOT_CONNECTED
        o.failure == CommandFailure.SEND_FAILED -> BulkFailure.SEND_FAILED
        else -> BulkFailure.DISCONNECTED
    }

    // The MTU is fixed per connection, so another request needs a new connection: the run loop is told the link is lost
    // and reconnects after its first back-off step.
    private suspend fun reconnectWithMtu(mtu: Int): Boolean {
        val old = conn ?: return false
        nextMtu = mtu
        holdRetry = true
        old.lostSignal.complete("Neuverbindung für MTU")
        return withTimeoutOrNull(RECONNECT_WAIT_MS) { _state.first { it is ConnState.Ready && conn !== old } } != null
    }

    // data and the opening command are made after the link checks, so a refused run builds nothing.
    private suspend fun bulkOnce(
        p: BulkParams,
        onProgress: (Int) -> Unit = {},
        onQueued: () -> Unit = {},
        make: () -> Pair<ByteArray, Cmd>,
    ): BulkResult {
        if (!isReady() || conn == null) return BulkResult.failed(p, BulkFailure.NOT_CONNECTED, Texts.NOT_CONNECTED)
        if (provisioning || !transport.hasCharacteristic(Proto.BULK_UUID)) return BulkResult.failed(p, BulkFailure.UNSUPPORTED, "no BULK characteristic")
        // The history sync of the screen starts commands on every Ready; wait for it instead of failing with Busy.
        if (!awaitIdle()) return BulkResult.failed(p, BulkFailure.BUSY, Texts.COMMAND_RUNNING)
        val wantMtu = if (p.requestsMtu) p.mtu else 0
        var changed = false
        try {
            // A link that already negotiated at least the wanted MTU (Android gives 517 to the 247 request) stays.
            if (wantMtu != connMtu && !(wantMtu != 0 && transport.mtu >= wantMtu)) {
                changed = true
                if (!reconnectWithMtu(wantMtu)) return BulkResult.failed(p, BulkFailure.DISCONNECTED, "reconnect failed")
                if (!awaitIdle()) return BulkResult.failed(p, BulkFailure.BUSY, Texts.COMMAND_RUNNING)
            }
            val (data, start) = make()
            return bulkRun(p, data, start, onProgress, onQueued)
        } finally {
            // Later reconnects take the normal MTU and the retry setting of the session again; the live link keeps what it has.
            if (changed) {
                nextMtu = DEFAULT_MTU
                holdRetry = false
            }
        }
    }

    private fun isIdle() = pending == null && !downloading && bulkSink == null && !otaOpen

    private suspend fun awaitIdle(): Boolean = withTimeoutOrNull(IDLE_WAIT_MS) {
        while (!isIdle()) delay(IDLE_POLL_MS)
        true
    } ?: false

    private suspend fun bulkRun(p: BulkParams, data: ByteArray, start: Cmd, onProgress: (Int) -> Unit, onQueued: () -> Unit): BulkResult {
        val negotiated = transport.mtu
        val frame = minOf(p.frame, Bulk.MAX_FRAME - Bulk.HEADER, Bulk.maxPayload(negotiated))
        if (frame < 1) return BulkResult.failed(p, BulkFailure.PROTOCOL, "frame size", negotiated)
        val sink = Channel<ByteArray>(Channel.UNLIMITED)
        try {
            transport.setHighPriority(p.highPriority)
            transport.subscribe(Proto.BULK_UUID)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return BulkResult.failed(p, BulkFailure.SEND_FAILED, e.message, negotiated)
        }
        bulkSink = sink
        val sender = BulkSender(data, p.window, frame)
        var t0 = clock()
        var t1 = t0
        var aborted = false
        var outcome: CommandOutcome? = null
        try {
            coroutineScope {
                val queued = CompletableDeferred<Unit>()
                val cmd = async {
                    sendFrame(
                        { id -> runCatching { start.encode(id) }.getOrNull() },
                        null, p.timeoutMs + BULK_CMD_SLACK_MS, ofDownload = true,
                    ) { if (it.queued) { queued.complete(Unit); onQueued() } }
                }
                val ready = withTimeoutOrNull(BULK_READY_MS) {
                    select<Boolean> {
                        queued.onAwait { true }
                        cmd.onAwait { outcome = it; false }
                    }
                }
                if (ready != true) {
                    val o = outcome
                    if (o != null) sender.fail(bulkFailure(o), "test refused (${o.result?.result})") else sender.fail(BulkFailure.TIMEOUT, "no QUEUED")
                } else {
                    t0 = clock()
                    withTimeoutOrNull(p.timeoutMs) { bulkPump(sender, sink, cmd, onProgress) { outcome = it } }
                    if (!sender.finished && sender.failure == null) sender.fail(BulkFailure.TIMEOUT, "no DONE in ${p.timeoutMs} ms")
                    t1 = clock()
                    // The final ACK (CRC of everything) may follow the DONE.
                    if (sender.finished && sender.crc == BulkCrc.NONE) withTimeoutOrNull(BULK_ACK_GRACE_MS) {
                        while (sender.crc == BulkCrc.NONE && sender.failure == null) parseBulkNote(sink.receive())?.let { sender.onNote(it) }
                    }
                }
                if (sender.failure != null || !sender.finished) {
                    cmd.cancel()
                    cmd.join()
                } else {
                    withTimeoutOrNull(BULK_ACK_GRACE_MS) { cmd.join() }
                    cmd.cancel()
                }
            }
        } finally {
            // Also after a cancel (Stop, the screen leaving): the unit has the transfer open unless it ended it itself
            // (its own FAILED or DONE) or the link is gone.
            withContext(NonCancellable) {
                if ((sender.failure != null || !sender.finished) && outcome?.result == null &&
                    sender.failure != BulkFailure.DISCONNECTED && sender.failure != BulkFailure.NOT_CONNECTED
                ) {
                    aborted = true
                    sendFrame({ id -> Commands.bulkAbort(id) }, null, 5_000, ofDownload = true) {}
                }
                bulkSink = null
                sink.close()
                if (isReady()) {
                    runCatching { transport.unsubscribe(Proto.BULK_UUID) }
                    runCatching { transport.setHighPriority(false) }
                }
            }
        }
        val d = sender.done
        log("BULK ${if (sender.failure == null) "ok" else sender.failure} frame=$frame mtu=$negotiated naks=${sender.naks}${if (aborted) " aborted" else ""}")
        return BulkResult(
            p, frame, negotiated, if (sender.finished) p.total else sender.acked, t1 - t0,
            d?.rxMs ?: 0, d?.flashMs ?: 0, sender.naks, sender.crc, sender.failure, sender.failureDetail, outcome?.result?.result,
        )
    }

    // Writes frames while the window allows, feeds the notifications to the sender. Returns when the run is finished or
    // failed (also when the command ended with a failure or the link dropped).
    private suspend fun bulkPump(
        sender: BulkSender, sink: Channel<ByteArray>, cmd: Deferred<CommandOutcome>, onProgress: (Int) -> Unit, onOutcome: (CommandOutcome) -> Unit,
    ) {
        var seen = false
        var reported = 0
        fun outcome(o: CommandOutcome) {
            seen = true
            onOutcome(o)
            if (!o.ok) sender.fail(bulkFailure(o), "command ${o.failure} ${o.result?.result ?: ""}".trim())
        }
        while (sender.failure == null && !sender.finished) {
            while (true) {
                val b = sink.tryReceive().getOrNull() ?: break
                parseBulkNote(b)?.let(sender::onNote)
            }
            if (!seen && cmd.isCompleted) outcome(cmd.await())
            if (sender.acked != reported) { reported = sender.acked; onProgress(reported) }
            if (sender.failure != null || sender.finished) break
            val f = sender.nextFrame()
            if (f != null) {
                try {
                    transport.writeNoResponse(Proto.BULK_UUID, f)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A dropped link shows in the state a moment after the failed write.
                    val lost = withTimeoutOrNull(LOST_WAIT_MS) { _state.first { it !is ConnState.Ready } } != null
                    sender.fail(if (lost) BulkFailure.DISCONNECTED else BulkFailure.SEND_FAILED, e.message)
                }
                continue
            }
            // Window full or everything sent: wait for the device.
            val got = withTimeoutOrNull(STALL_MS) {
                if (seen) {
                    parseBulkNote(sink.receive())?.let(sender::onNote)
                } else {
                    select<Unit> {
                        sink.onReceive { b -> parseBulkNote(b)?.let(sender::onNote) }
                        cmd.onAwait { outcome(it) }
                    }
                }
                true
            }
            if (got == null && sender.failure == null && !sender.finished) sender.restart()
        }
    }

    // ---- OTA over the bulk transfer ----

    override suspend fun ota(req: OtaRequest, onPhase: (OtaPhase) -> Unit, onProgress: (Int) -> Unit): OtaResult = withContext(dispatcher) {
        try {
            otaOnce(req, onPhase, onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            OtaResult(false, OtaStage.START, BulkFailure.PROTOCOL, null, e.javaClass.simpleName)
        }
    }

    private suspend fun otaOnce(req: OtaRequest, onPhase: (OtaPhase) -> Unit, onProgress: (Int) -> Unit): OtaResult {
        val p = BulkParams(Ota.MTU, Ota.PAYLOAD, Ota.WINDOW, highPriority = true, mode = Bulk.MODE_FLASH, total = req.wire.size, timeoutMs = Ota.timeoutMs(req.wire.size.toLong()))
        var queued = false
        var finishSent = false
        var finishAnswered = false
        try {
            val r = bulkOnce(p, onProgress, { queued = true }) {
                // Taken after the wait for an idle link, kept until the answer to Finish.
                otaOpen = true
                req.wire to Cmd.otaStart(req.role, req.flags, req.wire.size.toLong(), req.imageSize, req.sha256, Ota.WINDOW, p.timeoutMs)
            }
            if (!r.ok) return OtaResult(false, if (queued) OtaStage.SEND else OtaStage.START, r.failure, r.code, r.detail, bulk = r)
            onPhase(OtaPhase.FINISHING)
            finishSent = true
            val o = sendFrame({ id -> Commands.otaFinish(id) }, null, OTA_FINISH_MS, ofDownload = true) {}
            finishAnswered = true
            log("OTA finish ok=${o.ok} failure=${o.failure} code=${o.result?.result}")
            if (o.ok) return OtaResult(true, OtaStage.FINISH, null, null, null, bulk = r)
            // No answer on a link that is still up: the device does not install, so close the transfer and fail.
            if (o.result == null && o.failure == CommandFailure.TIMEOUT && isReady()) {
                withContext(NonCancellable) { sendFrame({ id -> Commands.bulkAbort(id) }, null, 5_000, ofDownload = true) {} }
                return OtaResult(false, OtaStage.FINISH, BulkFailure.TIMEOUT, null, o.failure?.name, bulk = r)
            }
            // The link dropped (or went away while waiting): the device may have installed the image.
            val unconfirmed = o.result == null && (o.failure == CommandFailure.DISCONNECTED || o.failure == CommandFailure.TIMEOUT)
            return OtaResult(false, OtaStage.FINISH, bulkFailure(o), o.result?.result, o.failure?.name, unconfirmed = unconfirmed, bulk = r)
        } finally {
            if (finishSent && !finishAnswered) {
                withContext(NonCancellable) { if (isReady()) sendFrame({ id -> Commands.bulkAbort(id) }, null, 5_000, ofDownload = true) {} }
            }
            otaOpen = false
        }
    }

    private companion object {
        const val DEFAULT_MTU = 247
        const val RECONNECT_WAIT_MS = 30_000L
        const val IDLE_WAIT_MS = 30_000L
        const val IDLE_POLL_MS = 100L
        const val BULK_READY_MS = 10_000L
        const val STALL_MS = 2_000L
        const val LOST_WAIT_MS = 1_000L
        const val BULK_CMD_SLACK_MS = 5_000L
        const val BULK_ACK_GRACE_MS = 500L
        const val OTA_FINISH_MS = 30_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val DISCONNECT_WAIT_MS = 3_000L
        const val DOWNLOAD_CAP_MS = 180_000L
    }
}
