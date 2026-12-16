package dev.webasto.app

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import webasto.protocol.BulkFailure
import webasto.protocol.BulkMatrix
import webasto.protocol.BulkParams
import webasto.protocol.BulkResult
import webasto.protocol.bulkLine

// State of the transfer test page: the runs so far (newest last) and the number of runs planned.
class BulkRunState(val running: Boolean = false, val planned: Int = 0, val results: List<BulkResult> = emptyList(), val message: String? = null)

// Runs a list of BulkParams one after the other on one session, for the debug page and for the adb intent. Every run
// gives one bulkLine to emit; a failed run is logged and the next one starts, a lost connection ends the matrix.
class BulkRunner(
    private val scope: CoroutineScope,
    private val begin: () -> Unit,
    private val emit: (String) -> Unit,
) {
    private val _state = MutableStateFlow(BulkRunState())
    val state: StateFlow<BulkRunState> get() = _state
    private var job: Job? = null

    // False while a matrix runs. session returns the connected session or null; release runs when the matrix ends
    // (finished, failed or stopped), to give back what session took.
    @Synchronized
    fun start(runs: List<BulkParams>, release: () -> Unit = {}, session: suspend () -> DeviceSession?): Boolean {
        if (job?.isActive == true) return false
        _state.value = BulkRunState(running = true, planned = runs.size)
        job = scope.launch { run(runs, release, session) }.also { j ->
            // A stop before the first line runs the body not at all.
            j.invokeOnCompletion { _state.update { if (it.running) BulkRunState(false, it.planned, it.results, it.message) else it } }
        }
        return true
    }

    @Synchronized
    fun stop() { job?.cancel() }

    private suspend fun run(runs: List<BulkParams>, release: () -> Unit, session: suspend () -> DeviceSession?) {
        begin()
        var message: String? = null
        try {
            val s = session()
            if (s == null) {
                emit(NO_SESSION)
                message = NO_SESSION
                return
            }
            for (p in runs) {
                val r = try {
                    s.bulkTest(p)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    BulkResult.failed(p, BulkFailure.PROTOCOL, e.javaClass.simpleName)
                }
                emit(bulkLine(r))
                _state.value = BulkRunState(true, runs.size, _state.value.results + r)
                if (r.failure == BulkFailure.NOT_CONNECTED || r.failure == BulkFailure.DISCONNECTED || s.state.value !is ConnState.Ready) {
                    emit(CONNECTION_LOST)
                    message = CONNECTION_LOST
                    return
                }
            }
        } finally {
            runCatching(release)
            _state.value = BulkRunState(false, runs.size, _state.value.results, message)
        }
    }

    companion object {
        const val NO_SESSION = "BULKTEST error=no-session"
        const val CONNECTION_LOST = "BULKTEST error=connection-lost"
        private const val TAG = "BulkTest"
        private const val SESSION_WAIT_MS = 20_000L

        @Volatile private var instance: BulkRunner? = null

        // Logcat tag BulkTest and files/bulktest.txt, which holds the lines of the newest matrix.
        fun of(ctx: Context): BulkRunner = instance ?: synchronized(this) {
            instance ?: create(ctx.applicationContext).also { instance = it }
        }

        private fun create(app: Context): BulkRunner {
            val file = File(app.filesDir, "bulktest.txt")
            return BulkRunner(
                CoroutineScope(SupervisorJob() + Dispatchers.Default),
                begin = { runCatching { file.writeText("") } },
                emit = { line ->
                    Log.i(TAG, line)
                    runCatching { file.appendText(line + "\n") }
                },
            )
        }

        // The session now when it is connected and authenticated; otherwise waits for it, as after an adb start.
        suspend fun connected(waitMs: Long = SESSION_WAIT_MS, pollMs: Long = 250, find: () -> DeviceSession?): DeviceSession? =
            withTimeoutOrNull(waitMs) {
                var s: DeviceSession? = null
                while (s == null) {
                    s = find()?.takeIf { it.state.value is ConnState.Ready }
                    if (s == null) delay(pollMs)
                }
                s
            }
    }
}

class BulkRequest(val matrix: String)

// adb shell am start -n dev.webasto.app/.MainActivity --ez bulktest true --es bulkmatrix quick|full.
// Debug builds only, like the demo extras: the activity is exported.
internal fun bulkRequest(debuggable: Boolean, hasFlag: Boolean, flag: Boolean, matrix: String?): BulkRequest? =
    if (debuggable && hasFlag && flag) BulkRequest(if (matrix == "full" || matrix == "tune") matrix else "quick") else null

internal fun matrixOf(r: BulkRequest): List<BulkParams> = BulkMatrix.of(r.matrix)
