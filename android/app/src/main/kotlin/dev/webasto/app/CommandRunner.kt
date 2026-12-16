package dev.webasto.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import webasto.protocol.CommandResult
import webasto.protocol.Stage

enum class LineKind { IDLE, RUNNING, OK, ERR }

// The command line of the overview: "Heizen …", then the stages, then "Heizen: Fertig: OK".
class CmdLine(val kind: LineKind, val text: Phrase)

// Text of one Result of the unit: the stage, and with a final stage the result code (pwa/ble.js _handleResult).
fun stagePhrase(r: CommandResult): Phrase =
    if (r.stage >= Stage.DONE) phrase(R.string.cmd_result, stageText(r.stage), resultText(r.result)) else stageText(r.stage)

fun outcomePhrase(o: CommandOutcome): Phrase {
    o.result?.let { return stagePhrase(it) }
    return when (o.failure) {
        CommandFailure.NOT_CONNECTED -> phrase(R.string.fail_not_connected)
        CommandFailure.BUSY -> phrase(R.string.fail_busy)
        CommandFailure.TIMEOUT -> phrase(R.string.fail_timeout)
        CommandFailure.DISCONNECTED -> phrase(R.string.fail_disconnected)
        CommandFailure.SEND_FAILED -> o.detail?.let { phrase(R.string.fail_send, it) } ?: phrase(R.string.fail_send_plain)
        CommandFailure.REFUSED -> phrase(R.string.fail_refused)
        else -> o.last?.let(::stagePhrase) ?: phrase(R.string.fail_send_plain)
    }
}

// Runs the commands of the buttons. It lives outside the screens, so a command goes on when the tab changes and the
// line is there when the tab comes back. One command at a time is the session's rule: a second one answers Busy.
class CommandRunner(private val scope: CoroutineScope) {
    private val _line = MutableStateFlow(CmdLine(LineKind.IDLE, phrase(R.string.cmd_none)))
    val line: StateFlow<CmdLine> get() = _line

    fun run(session: DeviceSession, label: Phrase, cmd: Cmd): Job = scope.launch {
        _line.value = CmdLine(LineKind.RUNNING, phrase(R.string.cmd_running, label))
        val o = session.command(cmd) { r ->
            _line.value = CmdLine(if (r.stage == Stage.FAILED) LineKind.ERR else LineKind.RUNNING, stagePhrase(r))
        }
        _line.value = CmdLine(if (o.ok) LineKind.OK else LineKind.ERR, phrase(R.string.cmd_result, label, outcomePhrase(o)))
    }

    companion object {
        val shared = CommandRunner(CoroutineScope(SupervisorJob() + Dispatchers.Default))
    }
}
