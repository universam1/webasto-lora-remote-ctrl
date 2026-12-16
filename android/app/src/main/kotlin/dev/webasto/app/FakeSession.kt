package dev.webasto.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import webasto.protocol.Bulk
import webasto.protocol.BulkCrc
import webasto.protocol.BulkFailure
import webasto.protocol.BulkParams
import webasto.protocol.BulkResult
import webasto.protocol.CommandResult
import webasto.protocol.Info
import webasto.protocol.LogStream
import webasto.protocol.Proto
import webasto.protocol.Role
import webasto.protocol.SetupVerdict
import webasto.protocol.Stage
import webasto.protocol.Transport
import webasto.protocol.parseStatus

// Demo unit with the scenarios of DemoScenario. Same interface as GattSession; nothing touches Bluetooth.
// The status changes every tickMs, a command shows its stages and changes the schedule, History and trips are canned.
class FakeSession(
    private val scope: CoroutineScope,
    val scenario: DemoScenario = DemoScenario.DEFAULT,
    private val clock: () -> Long = System::currentTimeMillis,
    override val address: String = "demo",
    private val tickMs: Long = 2000,
    private val connectMs: Long = 900,
    private val stageMs: Long = 450,
) : DeviceSession {
    private val sender = scenario == DemoScenario.SENDER
    private var model: DemoModel? = null
    private var job: Job? = null
    private var cmdId = 1
    private var logging = false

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

    override fun start(retry: Boolean) {
        if (job?.isActive == true) return
        job = scope.launch {
            _state.value = ConnState.Connecting
            delay(connectMs)
            val now = clock()
            val m = DemoModel.create(now, scenario).also { it.warmUp(now) }
            model = m
            _info.value = if (sender) Info(Role.SENDER, Transport.NONE, "demo") else Info(Role.RECEIVER, Transport.CAN, "demo")
            _state.value = ConnState.Ready
            push()
            try {
                while (true) {
                    delay(tickMs)
                    push()
                }
            } finally {
                _state.value = ConnState.Disconnected()
            }
        }
    }

    private fun push() {
        val m = model ?: return
        m.step(clock())
        parseStatus(m.statusFrame())?.let { _status.value = StatusSample(it, clock()) }
    }

    override fun stop(): Job {
        val j = job
        j?.cancel()
        return j ?: Job().also { it.complete() }
    }

    override fun close(): Job = stop()

    override fun nextCmdId(): Int = webasto.protocol.Commands.nextCmdId(cmdId)

    override suspend fun command(cmd: Cmd, onStage: (CommandResult) -> Unit): CommandOutcome {
        val m = model
        if (_state.value !is ConnState.Ready || m == null) return CommandOutcome.failed(CommandFailure.NOT_CONNECTED)
        if (_busy.value) return CommandOutcome.failed(CommandFailure.BUSY)
        val id = webasto.protocol.Commands.nextCmdId(cmdId)
        if (runCatching { cmd.encode(id) }.isFailure) return CommandOutcome.failed(CommandFailure.REFUSED)
        cmdId = id
        m.cmdId = id
        _busy.value = true
        try {
            val now = clock()
            when (cmd.op) {
                Proto.OP_HEAT -> m.runs.add(DemoModel.Run(now, now + DemoModel.RUN_LEN))
                Proto.OP_STOP -> m.runs.forEach { if (now >= it.s && now < it.e) it.e = now }
                Proto.OP_CLIMATE_SET -> m.session = DemoModel.Climate(now, cmd.b, cmd.a)
                Proto.OP_CLIMATE_OFF -> m.session = null
                Proto.OP_TX_POWER -> { m.txAuto = cmd.a == 0; if (cmd.a != 0) m.txDbm = cmd.a }
                Proto.OP_CONSOLE -> consoleOutput(cmd)
            }
            for (stage in Stage.QUEUED..Stage.ACKED) {
                onStage(CommandResult(id, stage, 0, 0))
                delay(stageMs)
            }
            val done = CommandResult(id, Stage.DONE, 1, 0)
            onStage(done)
            push()
            return CommandOutcome(true, done, null)
        } finally {
            _busy.value = false
        }
    }

    // The console line has no text in the Cmd; the demo answers with canned lines.
    private fun consoleOutput(cmd: Cmd) {
        if (!logging) return
        for (l in listOf("[demo] console command", "[demo] ok")) {
            logStream.push((l + "\n").toByteArray()).forEach { _log.tryEmit(it) }
        }
    }

    override fun history(maxAgeMin: Int): Flow<HistoryEvent> = flow {
        val m = model
        if (_state.value !is ConnState.Ready || m == null) {
            emit(HistoryEvent.Failed(DownloadFailure.NOT_CONNECTED, Texts.NOT_CONNECTED, true))
            return@flow
        }
        if (sender) {
            emit(HistoryEvent.Failed(DownloadFailure.UNSUPPORTED, Texts.NO_HISTORY, true))
            return@flow
        }
        val d = DemoModel.receiverDownload(clock(), DemoModel.shiftFor(scenario), m.vehicle)
        val total = d.records.size
        for (i in 1..4) {
            emit(HistoryEvent.Progress(total * i / 4, total))
            delay(stageMs / 3)
        }
        emit(HistoryEvent.Done(d))
    }

    override suspend fun trips(retryBusy: Boolean): TripsResult {
        if (_state.value !is ConnState.Ready) return TripsResult.Failed(DownloadFailure.NOT_CONNECTED, Texts.NOT_CONNECTED)
        if (sender) return TripsResult.Failed(DownloadFailure.UNSUPPORTED, Texts.NO_HISTORY)
        return TripsResult.Ok(DemoModel.trips(clock()))
    }

    override suspend fun setTime(epochS: Long): CommandOutcome = command(Cmd.timeSet(epochS))

    override suspend fun console(text: String): CommandOutcome = command(Cmd.console(text))

    override suspend fun logStart(): Boolean {
        if (_state.value !is ConnState.Ready || sender) return false
        logging = true
        return true
    }

    override suspend fun logStop() { logging = false }

    // Canned result: about 8 kB/s, no NAKs. A sender answers Unsupported like the real one.
    override suspend fun bulkTest(p: BulkParams): BulkResult {
        if (_state.value !is ConnState.Ready || model == null) return BulkResult.failed(p, BulkFailure.NOT_CONNECTED, Texts.NOT_CONNECTED)
        if (sender) return BulkResult.failed(p, BulkFailure.UNSUPPORTED)
        delay(stageMs)
        val mtu = if (p.requestsMtu) p.mtu else 23
        val elapsed = (p.total / 8L).coerceAtLeast(1)
        val flash = if (p.mode == Bulk.MODE_FLASH) elapsed / 4 else 0
        return BulkResult(p, minOf(p.frame, Bulk.maxPayload(mtu)), mtu, p.total, elapsed, elapsed - 40, flash, 0, BulkCrc.OK, null)
    }

    override suspend fun setup(frames: List<ByteArray>): SetupOutcome = SetupOutcome(frames.map { SetupVerdict.OK }, frames.size)
}
