package dev.webasto.app

import androidx.annotation.StringRes
import webasto.protocol.CmdResult
import webasto.protocol.CommandResult
import webasto.protocol.Commands
import webasto.protocol.Setup
import webasto.protocol.SetupError
import webasto.protocol.SetupErrorKind
import webasto.protocol.SetupForm
import webasto.protocol.SetupStep
import webasto.protocol.SetupVerdict
import webasto.protocol.Stage
import webasto.protocol.StepKind
import webasto.protocol.VictronKeyInput

// The flows of the settings cards as plain Kotlin (setup, Victron key and clear). They return message ids with
// arguments, the screen turns them into text. Secrets only pass through; nothing here logs or stores them.

// argc: number of format arguments of the German text, checked against the resources by a test.
enum class Msg(@StringRes val id: Int, val argc: Int = 0) {
    PLAIN(R.string.settings_msg_plain, 1),

    // setup errors
    CODE_MISSING(R.string.settings_msg_code_missing),
    CODE_CHARS(R.string.settings_msg_code_chars, 1),
    CODE_LENGTH(R.string.settings_msg_code_length, 2),
    NOTHING_ENTERED(R.string.settings_msg_nothing_entered),
    VICTRON_HEX(R.string.settings_msg_victron_hex),
    VICTRON_ZERO(R.string.settings_msg_victron_zero),
    VICTRON_MISSING(R.string.settings_msg_victron_missing),

    // labels
    LABEL_LORA(R.string.settings_label_lora),
    LABEL_BLE(R.string.settings_label_ble),
    LABEL_VICTRON(R.string.settings_label_victron),
    LABEL_CLEAR(R.string.settings_label_clear),

    // flow progress and results
    CONNECTING(R.string.settings_msg_connecting),
    CONNECT_FAILED(R.string.settings_msg_connect_failed, 1),
    CODE_WRONG(R.string.settings_msg_code_wrong),
    SENDING_STEP(R.string.settings_msg_sending_step, 3),
    APPLYING(R.string.settings_msg_applying),
    CLEARING(R.string.settings_msg_clearing),
    STEP_FAILED(R.string.settings_msg_step_failed, 2),
    APPLY_FAILED(R.string.settings_msg_apply_failed, 1),
    UNCONFIRMED_SETUP(R.string.settings_msg_unconfirmed_setup),
    SETUP_DONE(R.string.settings_msg_setup_done),
    CLEAR_DONE(R.string.settings_msg_clear_done),
    DEVICE_BUSY(R.string.settings_msg_device_busy),
    NOT_CONNECTED(R.string.settings_msg_not_connected),
    CONNECT_FIRST_SEND(R.string.settings_msg_connect_first_send),
    NO_UNIT(R.string.settings_msg_no_unit),
    NO_KEY(R.string.settings_msg_no_key),
    WRONG_ROLE(R.string.settings_msg_wrong_role),
    ASSOC_FAILED(R.string.settings_associate_failed_why, 1),
    ASSOC_SENDER_DONE(R.string.settings_msg_assoc_sender_done),
    ASSOC_LIGHT_DONE(R.string.settings_msg_assoc_light_done),
    ASSOC_NOT_LIGHT(R.string.settings_msg_assoc_not_light),
    PAIR_CLOSED(R.string.settings_msg_pair_closed),
    ASSOC_IS_RECEIVER(R.string.settings_msg_assoc_is_receiver),
    KEYS_FORGOTTEN(R.string.settings_msg_keys_forgotten),
    LOG_UNAVAILABLE(R.string.settings_msg_log_unavailable),

    // victron
    VICTRON_SENDING(R.string.settings_msg_victron_sending),
    VICTRON_CLEARING(R.string.settings_msg_victron_clearing),
    VICTRON_SENT(R.string.settings_msg_victron_sent),
    VICTRON_CLEARED(R.string.settings_msg_victron_cleared),
    VICTRON_REJECTED(R.string.settings_msg_victron_rejected),
    VICTRON_NOT_STORED(R.string.settings_msg_victron_not_stored),

    // commands (console, TX power)
    CONSOLE_REFUSED(R.string.settings_msg_console_refused),
    CMD_RUNNING(R.string.settings_msg_cmd_running),
    TIMEOUT(R.string.settings_msg_timeout),
    DISCONNECTED(R.string.settings_msg_disconnected),
    SEND_FAILED(R.string.settings_msg_send_failed, 1),
    TX_AUTO_SENDING(R.string.settings_msg_tx_auto_sending),
    TX_SENDING(R.string.settings_msg_tx_sending, 1),

    // command stages and results
    STAGE_QUEUED(R.string.settings_stage_queued),
    STAGE_SENT(R.string.settings_stage_sent),
    STAGE_ACKED(R.string.settings_stage_acked),
    STAGE_DONE(R.string.settings_stage_done),
    STAGE_FAILED(R.string.settings_stage_failed),
    STAGE_UNKNOWN(R.string.settings_stage_unknown, 1),
    RESULT_PENDING(R.string.settings_result_pending),
    RESULT_OK(R.string.settings_result_ok),
    RESULT_OK_UNCONFIRMED(R.string.settings_result_ok_unconfirmed),
    RESULT_NOT_ADOPTED(R.string.settings_result_not_adopted),
    RESULT_UNSUPPORTED(R.string.settings_result_unsupported),
    RESULT_BUSY(R.string.settings_result_busy),
    RESULT_NO_BUS(R.string.settings_result_no_bus),
    RESULT_BUS_OFF(R.string.settings_result_bus_off),
    RESULT_TIMEOUT(R.string.settings_result_timeout),
    RESULT_LOW_MEMORY(R.string.settings_result_low_memory),
    RESULT_UNKNOWN(R.string.settings_result_unknown, 1),
    REASON_NO_ANSWER(R.string.settings_reason_no_answer),
    REASON_FAILED(R.string.settings_reason_failed),
}

// A message with its arguments: Int, String or another Say.
data class Say(val msg: Msg, val args: List<Any> = emptyList())

fun say(msg: Msg, vararg args: Any) = Say(msg, args.toList())

enum class Tone { NEUTRAL, OK, ERR }

// What a card shows under its buttons.
data class Line(val say: List<Say> = emptyList(), val tone: Tone = Tone.NEUTRAL) {
    companion object {
        val NONE = Line()
        fun of(s: Say, tone: Tone = Tone.NEUTRAL) = Line(listOf(s), tone)
    }
}

// text: the pieces are joined with a blank. invalidField: a field of Setup.validate (code, none) for a form error.
class FlowResult(
    val ok: Boolean,
    val text: List<Say>,
    val invalidField: String? = null,
    val role: Int? = null,
    val unconfirmed: Boolean = false,
    val busy: Boolean = false,
    val cancelled: Boolean = false,
    val sent: List<Say> = emptyList(),
    val invalid: Boolean = invalidField != null,
) {
    fun line() = Line(text, if (ok) Tone.OK else Tone.ERR)
}

private fun fail(vararg s: Say, role: Int? = null, busy: Boolean = false, unconfirmed: Boolean = false) =
    FlowResult(false, s.toList(), role = role, busy = busy, unconfirmed = unconfirmed)

// ---------- message mapping ----------

fun setupErrorSay(e: SetupError): Say = when (e.kind) {
    SetupErrorKind.CODE_MISSING -> say(Msg.CODE_MISSING)
    SetupErrorKind.CODE_CHARS -> say(Msg.CODE_CHARS, e.args[0])
    SetupErrorKind.CODE_LENGTH -> say(Msg.CODE_LENGTH, e.args[0].toInt(), e.args[1].toInt())
    SetupErrorKind.NOTHING -> say(Msg.NOTHING_ENTERED)
    SetupErrorKind.VICTRON_HEX -> say(Msg.VICTRON_HEX)
    SetupErrorKind.VICTRON_ZERO -> say(Msg.VICTRON_ZERO)
}

fun stepLabel(st: SetupStep): Say = when (st.kind) {
    StepKind.LORA_KEY -> say(Msg.LABEL_LORA)
    StepKind.BLE_KEY -> say(Msg.LABEL_BLE)
}

fun resultSay(code: Int): Say = when (code) {
    CmdResult.PENDING -> say(Msg.RESULT_PENDING)
    CmdResult.OK -> say(Msg.RESULT_OK)
    CmdResult.OK_UNCONFIRMED -> say(Msg.RESULT_OK_UNCONFIRMED)
    CmdResult.NOT_ADOPTED -> say(Msg.RESULT_NOT_ADOPTED)
    CmdResult.UNSUPPORTED -> say(Msg.RESULT_UNSUPPORTED)
    CmdResult.BUSY -> say(Msg.RESULT_BUSY)
    CmdResult.NO_BUS -> say(Msg.RESULT_NO_BUS)
    CmdResult.BUS_OFF -> say(Msg.RESULT_BUS_OFF)
    CmdResult.TIMEOUT -> say(Msg.RESULT_TIMEOUT)
    CmdResult.LOW_MEMORY -> say(Msg.RESULT_LOW_MEMORY)
    else -> say(Msg.RESULT_UNKNOWN, code)
}

fun stageSay(stage: Int): Say = when (stage) {
    Stage.QUEUED -> say(Msg.STAGE_QUEUED)
    Stage.SENT -> say(Msg.STAGE_SENT)
    Stage.ACKED -> say(Msg.STAGE_ACKED)
    Stage.DONE -> say(Msg.STAGE_DONE)
    Stage.FAILED -> say(Msg.STAGE_FAILED)
    else -> say(Msg.STAGE_UNKNOWN, stage)
}

// Stage text, and from the final stage on the result text too.
fun commandSay(r: CommandResult): List<Say> =
    if (r.stage >= Stage.DONE) listOf(stageSay(r.stage), resultSay(r.result)) else listOf(stageSay(r.stage))

fun verdictSay(v: SetupVerdict): Say = when (v) {
    SetupVerdict.BUSY -> resultSay(CmdResult.BUSY)
    SetupVerdict.UNSUPPORTED -> resultSay(CmdResult.UNSUPPORTED)
    SetupVerdict.NOT_ADOPTED -> resultSay(CmdResult.NOT_ADOPTED)
    SetupVerdict.FAILED -> say(Msg.REASON_FAILED)
    SetupVerdict.OK, SetupVerdict.PENDING, SetupVerdict.NO_ANSWER -> say(Msg.REASON_NO_ANSWER)
}

fun failureSay(o: CommandOutcome): Say = when (o.failure) {
    CommandFailure.NOT_CONNECTED -> say(Msg.NOT_CONNECTED)
    CommandFailure.BUSY -> say(Msg.CMD_RUNNING)
    CommandFailure.TIMEOUT -> say(Msg.TIMEOUT)
    CommandFailure.DISCONNECTED -> say(Msg.DISCONNECTED)
    CommandFailure.SEND_FAILED -> say(Msg.SEND_FAILED, o.detail ?: "")
    CommandFailure.REFUSED -> say(Msg.CONSOLE_REFUSED)
    CommandFailure.DEVICE -> o.result?.let { resultSay(it.result) } ?: say(Msg.REASON_FAILED)
    null -> say(Msg.REASON_FAILED)
}

// ---------- links ----------

// Sends ready frames one at a time (DeviceSession and the provisioning connection both do).
interface FrameLink {
    fun nextCmdId(): Int
    suspend fun setup(frames: List<ByteArray>): SetupOutcome
}

fun DeviceSession.frames(): FrameLink = object : FrameLink {
    override fun nextCmdId() = this@frames.nextCmdId()
    override suspend fun setup(frames: List<ByteArray>) = this@frames.setup(frames)
}

// The provisioning connection of a setup (window of the device, key Kp from the code). close() ends it.
sealed interface ProvOutcome {
    class Connected(val link: FrameLink, val role: Int, val close: suspend () -> Unit) : ProvOutcome
    class Failed(val say: Say, val cancelled: Boolean = false) : ProvOutcome
}

private suspend fun FrameLink.send(frame: ByteArray): SetupVerdict = setup(listOf(frame)).verdicts.firstOrNull() ?: SetupVerdict.NO_ANSWER

// ---------- flows ----------

private fun invalid(e: SetupError) = FlowResult(false, listOf(setupErrorSay(e)), invalidField = e.field)

// The commit of a provisioning connection: the device answers Ok and restarts. A link drop after the Ok is success,
// a drop without the result is unconfirmed.
private suspend fun commit(conn: ProvOutcome.Connected, frame: ByteArray, progress: (Say) -> Unit): FlowResult? {
    progress(say(Msg.APPLYING))
    val v = conn.link.send(frame)
    conn.close()
    return when (v) {
        SetupVerdict.OK -> null
        SetupVerdict.NO_ANSWER -> fail(say(Msg.UNCONFIRMED_SETUP), role = conn.role, unconfirmed = true)
        else -> fail(say(Msg.APPLY_FAILED, verdictSay(v)), role = conn.role)
    }
}

// Device setup: sends the keys of the form (BLE key K and LoRa key of the stored passphrase) through the provisioning window.
suspend fun runSetup(form: SetupForm, connect: suspend (code: String) -> ProvOutcome, progress: (Say) -> Unit = {}): FlowResult {
    Setup.validate(form).firstOrNull()?.let { return invalid(it) }
    return sendSetup(form, { connect(Setup.normalizeCode(form.code)) }, progress)
}

// The light: no code (its window is opened with the button, docs/ble.md) and the BLE key only.
suspend fun runLightSetup(form: SetupForm, connect: suspend () -> ProvOutcome, progress: (Say) -> Unit = {}): FlowResult {
    if (form.bleKey == null) return invalid(SetupError("none", SetupErrorKind.NOTHING))
    return sendSetup(form.copy(loraKey = null), connect, progress)
}

private suspend fun sendSetup(form: SetupForm, connect: suspend () -> ProvOutcome, progress: (Say) -> Unit): FlowResult {
    progress(say(Msg.CONNECTING))
    val conn = when (val c = connect()) {
        is ProvOutcome.Failed -> return FlowResult(false, listOf(c.say), cancelled = c.cancelled)
        is ProvOutcome.Connected -> c
    }
    val steps = Setup.buildSteps(form)
    val frames = Setup.setupFrames(steps, conn.link.nextCmdId())
    for ((i, st) in steps.withIndex()) {
        val label = stepLabel(st)
        progress(say(Msg.SENDING_STEP, label, i + 1, steps.size))
        val v = conn.link.send(frames[i])
        if (v != SetupVerdict.OK) {
            conn.close()
            return fail(say(Msg.STEP_FAILED, label, verdictSay(v)), role = conn.role)
        }
    }
    commit(conn, frames.last(), progress)?.let { return it }
    return FlowResult(true, listOf(say(Msg.SETUP_DONE)), role = conn.role, sent = steps.map(::stepLabel))
}

// Clear the device: ProvClear, then ProvCommit.
suspend fun runClear(code: String, connect: suspend (code: String) -> ProvOutcome, progress: (Say) -> Unit = {}): FlowResult {
    Setup.codeErrors(code).firstOrNull()?.let { return invalid(it) }
    return runLightClear({ connect(Setup.normalizeCode(code)) }, progress)
}

// Clear over a connection that needs no further check; for the light there is no code.
suspend fun runLightClear(connect: suspend () -> ProvOutcome, progress: (Say) -> Unit = {}): FlowResult {
    progress(say(Msg.CONNECTING))
    val conn = when (val c = connect()) {
        is ProvOutcome.Failed -> return FlowResult(false, listOf(c.say), cancelled = c.cancelled)
        is ProvOutcome.Connected -> c
    }
    val frames = Setup.clearFrames(conn.link.nextCmdId())
    progress(say(Msg.CLEARING))
    val v = conn.link.send(frames[0])
    if (v != SetupVerdict.OK) {
        conn.close()
        return fail(say(Msg.STEP_FAILED, say(Msg.LABEL_CLEAR), verdictSay(v)), role = conn.role)
    }
    commit(conn, frames[1], progress)?.let { return it }
    return FlowResult(true, listOf(say(Msg.CLEAR_DONE)), role = conn.role)
}

// Victron key plus the check of the card: an empty field must not clear by accident, "clear" does.
suspend fun runVictron(text: String, clear: Boolean, link: FrameLink, progress: (Say) -> Unit = {}): FlowResult {
    if (!clear && text.isBlank()) return FlowResult(false, listOf(say(Msg.VICTRON_MISSING)), invalid = true)
    val key = when (val k = Setup.parseVictronKey(if (clear) "" else text)) {
        is VictronKeyInput.Invalid -> return FlowResult(false, listOf(setupErrorSay(SetupError("victron", k.kind))), invalid = true)
        VictronKeyInput.Clear -> ByteArray(0)
        is VictronKeyInput.Key -> k.key
    }
    try {
        val clearing = key.isEmpty()
        progress(say(if (clearing) Msg.VICTRON_CLEARING else Msg.VICTRON_SENDING))
        return when (val v = link.send(Setup.buildVictronSet(link.nextCmdId(), key))) {
            SetupVerdict.OK -> FlowResult(true, listOf(say(if (clearing) Msg.VICTRON_CLEARED else Msg.VICTRON_SENT)))
            SetupVerdict.BUSY -> fail(say(Msg.DEVICE_BUSY), busy = true)
            SetupVerdict.UNSUPPORTED -> fail(say(Msg.VICTRON_REJECTED))
            SetupVerdict.NOT_ADOPTED -> fail(say(Msg.VICTRON_NOT_STORED))
            else -> fail(say(Msg.STEP_FAILED, say(Msg.LABEL_VICTRON), verdictSay(v)))
        }
    } finally {
        key.fill(0)
    }
}

// Console line of the card: only what the firmware accepts goes out (Commands.normalizeConsole). Null = refused.
fun consoleCommand(text: String): String? = Commands.normalizeConsole(text)

// TX power: what a tap on a chip or on Set has to do. 0 is Auto and needs no confirmation.
enum class TxStep { SEND, CONFIRM }

fun txStep(dbm: Int): TxStep = if (dbm != 0 && Commands.txNeedsConfirm(dbm)) TxStep.CONFIRM else TxStep.SEND
