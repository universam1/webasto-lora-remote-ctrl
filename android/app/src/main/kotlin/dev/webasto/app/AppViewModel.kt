package dev.webasto.app

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executor
import java.util.concurrent.Executors

// State that outlives the activity (rotation, language switch): the setup state and the typed values of the settings
// tab. Memory only: it never goes into a saved-state Bundle, so passphrase and passwords are gone with the process.
// Background work reports here, not to the activity.
class AppViewModel(
    private val worker: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "app-work").apply { isDaemon = true } },
    private val main: Executor = Executor { r -> mainHandler.post(r) },
) : ViewModel() {
    var ui by mutableStateOf(SetupState())
        private set
    var passphrase by mutableStateOf("")
    var form by mutableStateOf(ForwardingForm())
    var sendOld by mutableStateOf(false)

    // Counts stored keys; the activity connects when it changes while it is started.
    var keyRev by mutableIntStateOf(0)
        private set

    private var formLoaded = false

    // The saved configuration fills the form once; later activities keep what was typed.
    fun loadForm(saved: () -> ForwardingForm) {
        if (formLoaded) return
        formLoaded = true
        form = saved()
    }

    fun draft() = SettingsDraft(passphrase, { passphrase = it }, form, { form = it }, sendOld, { sendOld = it })

    @Synchronized
    fun update(change: (SetupState) -> SetupState) {
        ui = change(ui)
    }

    fun message(text: String) = update { it.copy(message = text) }

    fun keyChanged() {
        keyRev++
    }

    // The saved form replaces the typed one unless the user kept typing while it was saved.
    fun saved(submitted: ForwardingForm, config: UplinkConfig) {
        if (form == submitted) form = ForwardingForm.of(config)
    }

    // job runs off the main thread with busy set; onDone runs on the main thread, whatever the activity does.
    fun <T> runBusy(job: () -> T, onDone: (Result<T>) -> Unit) {
        update { it.copy(busy = true) }
        worker.execute {
            val result = runCatching(job)
            main.execute {
                update { it.copy(busy = false) }
                onDone(result)
            }
        }
    }

    override fun onCleared() {
        (worker as? ExecutorService)?.shutdown()
    }

    private companion object {
        val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
