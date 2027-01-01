package dev.webasto.app

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import webasto.protocol.BulkFailure
import webasto.protocol.BulkParams
import webasto.protocol.BulkResult
import webasto.protocol.CmdResult
import webasto.protocol.CommandResult
import webasto.protocol.Commands
import webasto.protocol.HistoryDownload
import webasto.protocol.Info
import webasto.protocol.LightSetting
import webasto.protocol.LightStatus
import webasto.protocol.Proto
import webasto.protocol.SetupVerdict
import webasto.protocol.Status
import webasto.protocol.Trip

enum class FailReason { WRONG_PASSPHRASE, INCOMPATIBLE_FIRMWARE, TIMEOUT, OTHER }

// Disconnected: no link; retryInS is set while a reconnect is scheduled. Failed: the session gave up.
sealed interface ConnState {
    data class Disconnected(val retryInS: Int? = null) : ConnState
    object Connecting : ConnState
    object Authenticating : ConnState
    object Ready : ConnState
    data class Failed(val reason: FailReason, val message: String) : ConnState
}

// The newest Status and when it arrived (epoch ms of the phone). Use isStale(now - receivedAtMs).
class StatusSample(val status: Status, val receivedAtMs: Long)

// One command: op, its two numeric arguments for display and the fake, and the frame builder.
class Cmd(
    val op: Int,
    val a: Int = 0,
    val b: Int = 0,
    val timeoutMs: Long = CMD_TIMEOUT_MS,
    val encode: (Int) -> ByteArray,
) {
    companion object {
        private const val CMD_TIMEOUT_MS = webasto.protocol.Timing.CMD_TIMEOUT_MS
        fun heat() = Cmd(Proto.OP_HEAT) { Commands.heat(it) }
        fun stop() = Cmd(Proto.OP_STOP) { Commands.stop(it) }
        fun climateSet(targetC: Int, durationMin: Int) = Cmd(Proto.OP_CLIMATE_SET, targetC, durationMin) { Commands.climateSet(it, targetC, durationMin) }
        fun climateOff() = Cmd(Proto.OP_CLIMATE_OFF) { Commands.climateOff(it) }
        fun query() = Cmd(Proto.OP_QUERY) { Commands.query(it) }
        fun lightSet(level: Int) = Cmd(Proto.OP_LIGHT, level) { Commands.lightSet(it, level) }
        fun lightFull() = Cmd(Proto.OP_LIGHT) { Commands.lightFull(it) }
        fun lightClock(localS: Long) = Cmd(Proto.OP_LIGHT) { Commands.lightClock(it, localS) }
        fun lightConfig(s: LightSetting, value: Int) = Cmd(Proto.OP_LIGHT, s.key, value) { Commands.lightConfig(it, s, value) }
        fun txPower(dbm: Int) = Cmd(Proto.OP_TX_POWER, dbm) { Commands.txPower(it, dbm) }
        fun txPowerAuto() = Cmd(Proto.OP_TX_POWER, 0) { Commands.txPowerAuto(it) }
        fun timeSet(epochS: Long) = Cmd(Proto.OP_TIME_SET) { Commands.timeSet(it, epochS) }
        fun console(text: String) = Cmd(Proto.OP_CONSOLE) { Commands.console(it, text) }
        fun bulkTest(mode: Int, total: Int, window: Int, timeoutMs: Long) =
            Cmd(Proto.OP_BULK, mode, window, timeoutMs) { Commands.bulkTest(it, mode, total.toLong(), window) }
        fun bulkAbort() = Cmd(Proto.OP_BULK, timeoutMs = 5_000) { Commands.bulkAbort(it) }
        fun otaStart(role: Int, flags: Int, wireSize: Long, imageSize: Long, sha256: ByteArray, window: Int, timeoutMs: Long) =
            Cmd(Proto.OP_BULK, role, window, timeoutMs) { Commands.otaStart(it, role, flags, wireSize, imageSize, sha256, window) }
    }
}

enum class CommandFailure {
    NOT_CONNECTED, // no authenticated link
    BUSY,          // another command of this app is running ("Befehl läuft noch")
    TIMEOUT,       // no final result in time
    DISCONNECTED,  // the link dropped before the final result
    SEND_FAILED,   // the write failed
    REFUSED,       // refused before sending (console line outside the allow list)
    DEVICE,        // the unit answered with stage FAILED; see result
}

// result is the final Result of the unit (stage DONE or FAILED), null when there was none. last is the newest
// Result seen for the command, also an intermediate stage (queued, sent, acked).
class CommandOutcome(
    val ok: Boolean,
    val result: CommandResult?,
    val failure: CommandFailure?,
    val last: CommandResult? = result,
    val detail: String? = null,
) {
    val resultCode: Int? get() = result?.result

    companion object {
        fun failed(f: CommandFailure, detail: String? = null, last: CommandResult? = null) = CommandOutcome(false, null, f, last, detail)
    }
}

enum class DownloadFailure { NOT_CONNECTED, UNSUPPORTED, BUSY, TIMEOUT, DEVICE, DISCONNECTED, DATA }

sealed interface HistoryEvent {
    class Progress(val records: Int, val total: Int) : HistoryEvent
    class Done(val download: HistoryDownload) : HistoryEvent

    // final: the unit answered (Unsupported, Busy, low memory) and a retry will not help.
    class Failed(val failure: DownloadFailure, val message: String? = null, val final: Boolean = false, val code: Int? = null) : HistoryEvent
}

sealed interface TripsResult {
    class Ok(val trips: List<Trip>) : TripsResult
    class Failed(val failure: DownloadFailure, val message: String? = null, val code: Int? = null) : TripsResult
}

// verdicts holds one entry per frame that was sent; the sending stops at the first verdict other than OK.
class SetupOutcome(val verdicts: List<SetupVerdict>, val total: Int) {
    val ok: Boolean get() = verdicts.size == total && verdicts.all { it == SetupVerdict.OK }

    // The last frame (the commit) got no answer: the unit restarts and the link drops, so the values are usually taken.
    val unconfirmedCommit: Boolean
        get() = verdicts.size == total && total > 0 && verdicts.last() == SetupVerdict.NO_ANSWER && verdicts.dropLast(1).all { it == SetupVerdict.OK }
}

// One unit (receiver, sender or light), one authenticated connection. Implemented by GattSession (real) and FakeSession (demo).
interface DeviceSession {
    val address: String
    val state: StateFlow<ConnState>

    // Role and transport of the unit; kept after a disconnect.
    val info: StateFlow<Info?>

    // The newest Status; kept after a disconnect so a screen can show it as stale.
    val status: StateFlow<StatusSample?>

    // The newest status of a light; status stays null for it. Kept after a disconnect.
    val light: StateFlow<LightStatus?> get() = NO_LIGHT

    // A command is running.
    val busy: StateFlow<Boolean>

    // Lines of the log characteristic while logStart() is on.
    val logLines: SharedFlow<String>

    // The newest lines (at most 500), for a log view that opens later.
    fun logSnapshot(): List<String>

    // Begins connecting. retry: reconnect with the back-off 1, 2, 4, 8, 15 s (8 attempts) after a failure or a drop.
    // Without retry a failed connect ends in Failed and a drop in Disconnected. Called on a running session it
    // only turns retry on; on a finished one it connects again.
    fun start(retry: Boolean = true)

    // The ride-along holds the link: while on, a drop or a failed connect is followed by a reconnect with the usual back-off,
    // without the limit of attempts, whatever the retry setting is (fatal failures still end the run). A run that ended in
    // Disconnected (not by stop()) starts again. Turning it off leaves the retry setting as it was.
    fun keepReconnecting(on: Boolean) {}

    // User disconnect: no reconnect. The returned job completes when the link is closed.
    fun stop(): Job

    // Final: stop() and forget the key.
    fun close(): Job

    // The id the next command gets; Setup.setupFrames(plan, firstCmdId) numbers its frames from here.
    fun nextCmdId(): Int

    // Sends a sealed command and follows its stages. onStage gets every Result of the command (queued, sent, acked, done, failed).
    suspend fun command(cmd: Cmd, onStage: (CommandResult) -> Unit = {}): CommandOutcome

    // History download (receiver only). Emits Progress and ends with Done or Failed. A failed download is retried once.
    fun history(maxAgeMin: Int): Flow<HistoryEvent>

    // Trip list (receiver only). Busy is retried once after 1.5 s unless retryBusy is false.
    suspend fun trips(retryBusy: Boolean = true): TripsResult

    // Tells the receiver the time for the history anchors; old firmware answers Unsupported.
    suspend fun setTime(epochS: Long = System.currentTimeMillis() / 1000): CommandOutcome

    // Allow-listed console line (status, can, can wake, ...). The output arrives in logLines.
    suspend fun console(text: String): CommandOutcome

    // Subscribes the log characteristic; it keeps the receiver awake, so use it only while a log view is open.
    suspend fun logStart(): Boolean
    suspend fun logStop()

    // Debug transfer test (bulk transfer v0): one run with the parameters, never throws. Reconnects first when the
    // requested MTU differs from the one of the link.
    suspend fun bulkTest(p: BulkParams): BulkResult

    // Firmware update over the bulk transfer: OtaStart, the image in frames, OtaFinish. Never throws. onProgress gets the
    // bytes of the wire data the device has confirmed. Cancelling the caller sends Abort. The link stays reserved for the
    // OTA until the answer to Finish, so no other command interleaves.
    suspend fun ota(req: OtaRequest, onPhase: (OtaPhase) -> Unit = {}, onProgress: (Int) -> Unit = {}): OtaResult =
        OtaResult(false, OtaStage.START, BulkFailure.UNSUPPORTED, null, "not supported")

    // Sends ready frames (Setup.setupFrames, clearFrames or a single command) one at a time.
    suspend fun setup(frames: List<ByteArray>): SetupOutcome
}

private val NO_LIGHT = MutableStateFlow<LightStatus?>(null)

val DeviceSession.role: Int? get() = info.value?.role

class SessionFailed(val reason: FailReason, message: String) : Exception(message)

// Waits for Ready or Failed; throws SessionFailed for Failed.
suspend fun DeviceSession.awaitReady(): Info {
    val s = state.first { it is ConnState.Ready || it is ConnState.Failed }
    if (s is ConnState.Failed) throw SessionFailed(s.reason, s.message)
    return info.value ?: throw SessionFailed(FailReason.OTHER, Texts.NOT_CONNECTED)
}

// A device answer worth showing: stage FAILED with its CmdResult code.
fun CommandOutcome.deviceCode(): Int? = if (failure == CommandFailure.DEVICE) result?.result else null

const val RESULT_UNSUPPORTED = CmdResult.UNSUPPORTED
const val RESULT_BUSY = CmdResult.BUSY
