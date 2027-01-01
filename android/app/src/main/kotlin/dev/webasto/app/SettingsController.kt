package dev.webasto.app

import android.Manifest
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import webasto.protocol.Setup
import webasto.protocol.SetupForm
import webasto.protocol.Stage

class UnitRef(val address: String?, val name: String?)

class Addresses(
    val receiver: UnitRef = UnitRef(null, null), val sender: UnitRef = UnitRef(null, null), val light: UnitRef = UnitRef(null, null),
) {
    fun of(role: UnitRole): UnitRef = when (role) {
        UnitRole.RECEIVER -> receiver
        UnitRole.SENDER -> sender
        UnitRole.LIGHT -> light
    }
}

class KeyState(val ble: Boolean, val lora: Boolean)

// State and actions of the tab Einstellungen. One per process: a run (setup window, firmware update over Bluetooth) must
// not end when the tab is left, and the typed values stay while the tab is switched. All state is read and written on the
// main thread.
class SettingsController private constructor(private val app: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val owner: LinkOwner get() = Links.of(app)
    private val keyFile = KeyFile.forApp(app.noBackupFilesDir)
    private val loraStore = LoraKeyStore.of(app)
    private val demoStore = DemoStore.of(app)

    // The open page of the tab (the list or one detail page).
    val nav = SettingsNav()

    // ---- unit and session ----

    private val unitFlow = MutableStateFlow(UnitRole.RECEIVER)
    private val addrFlow = MutableStateFlow(Addresses())
    private val demoFlow = MutableStateFlow(demoStore.enabled)
    val unit: StateFlow<UnitRole> get() = unitFlow
    val addresses: StateFlow<Addresses> get() = addrFlow
    val demo: StateFlow<Boolean> get() = demoFlow

    // The session of the selected unit (the demo session while demo mode is on).
    @OptIn(ExperimentalCoroutinesApi::class)
    val session: StateFlow<DeviceSession?> = combine(unitFlow, addrFlow, demoFlow) { u, a, _ -> a.of(u).address }
        .flatMapLatest { owner.session(it) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    var scenario by mutableStateOf(demoStore.scenario)
        private set
    var language by mutableStateOf(AppLanguage.get(app))
        private set
    var keyRev by mutableIntStateOf(0)
        private set

    // The receiver was paired again (MainActivity): the screen follows the new address.
    fun associationChanged() = refreshUnits()

    fun keyState() = KeyState(keyFile.exists(), loraStore.exists())

    private fun refreshUnits() {
        fun ref(role: UnitRole): UnitRef {
            val address = Assoc.addressOf(app, role) ?: return UnitRef(null, null)
            val name = runCatching { Pairing.currentOf(app, role)?.displayName?.toString() }.getOrNull()
            return UnitRef(address, name)
        }
        addrFlow.value = Addresses(ref(UnitRole.RECEIVER), ref(UnitRole.SENDER), ref(UnitRole.LIGHT))
        if (unitFlow.value != UnitRole.RECEIVER && addrFlow.value.of(unitFlow.value).address == null) unitFlow.value = UnitRole.RECEIVER
    }

    private fun canConnect() = keyFile.exists() &&
        app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun connectUnit(role: UnitRole) {
        if (demoFlow.value) return
        val address = addrFlow.value.of(role).address ?: return
        if (canConnect()) owner.connect(address)
    }

    // The tab comes into view.
    fun enter() {
        demoFlow.value = demoStore.enabled
        scenario = demoStore.scenario
        language = AppLanguage.get(app)
        refreshUnits()
        keyRev++
        if (unitFlow.value != UnitRole.RECEIVER) connectUnit(unitFlow.value)
    }

    // The tab leaves the view: the log subscription keeps the receiver awake, so it ends here.
    fun leave() {
        logReset()
        releaseOther()
    }

    // The receiver link belongs to MainActivity; the link of another unit is held only while this tab shows.
    private fun releaseOther() {
        if (unitFlow.value != UnitRole.RECEIVER && !demoFlow.value) addrFlow.value.of(unitFlow.value).address?.let { owner.release(it) }
    }

    fun select(role: UnitRole) {
        if (role == unitFlow.value) return
        logReset()
        txPending = null
        txLine = Line.NONE
        lightLine = Line.NONE
        releaseOther()
        unitFlow.value = role
        if (role != UnitRole.RECEIVER) connectUnit(role)
    }

    // The light page acts on the light: select it, or connect again if it is selected already.
    fun openLight() {
        if (unitFlow.value == UnitRole.LIGHT) connectUnit(UnitRole.LIGHT) else select(UnitRole.LIGHT)
    }

    // ---- light ----

    var lightLine by mutableStateOf(Line.NONE)
        private set

    fun sendLight(cmd: Cmd) {
        val s = session.value
        if (s == null || s.state.value !is ConnState.Ready || s.role != webasto.protocol.Role.LIGHT) return
        if (s.busy.value) return
        lightLine = Line.NONE
        scope.launch {
            val o = try {
                s.command(cmd)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CommandOutcome.failed(CommandFailure.SEND_FAILED, e.message)
            }
            if (!o.ok) lightLine = Line.of(failureSay(o), Tone.ERR)
        }
    }

    // The unit gives up or lost the link: connect again.
    fun reconnect() {
        if (demoFlow.value) return
        session.value?.start(retry = true) ?: connectUnit(unitFlow.value)
    }

    // ---- association of the sender and the light (the receiver is associated by MainActivity) ----

    var assocLine by mutableStateOf(Line.NONE)
        private set
    // The role of the running or last chooser; it decides which card shows assocLine.
    var assocRole by mutableStateOf(UnitRole.SENDER)
        private set
    private var assocHandled = false

    fun associateUnit(role: UnitRole, activity: Context, executor: Executor, launch: (IntentSender) -> Unit) {
        try {
            assocHandled = false
            assocRole = role
            assocLine = Line.NONE
            val cdm = activity.getSystemService(CompanionDeviceManager::class.java)
            cdm.associate(Pairing.request(role), executor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)
                override fun onAssociationCreated(associationInfo: AssociationInfo) = onUnitAssociated(associationInfo)
                override fun onFailure(error: CharSequence?) { assocLine = Line.of(say(Msg.ASSOC_FAILED, error?.toString() ?: ""), Tone.ERR) }
            })
        } catch (e: Exception) {
            assocLine = Line.of(say(Msg.ASSOC_FAILED, e.message ?: ""), Tone.ERR)
        }
    }

    // Reached from the callback and from the chooser result, whichever comes first.
    fun onUnitAssociated(info: AssociationInfo) {
        if (assocHandled) return
        assocHandled = true
        val sender = assocRole == UnitRole.SENDER
        if (Pairing.storeOther(app, assocRole, info)) {
            AppLog.add(app, "ASSOCIATED_${assocRole.name} id=${info.id}")
            assocLine = Line.of(say(if (sender) Msg.ASSOC_SENDER_DONE else Msg.ASSOC_LIGHT_DONE), Tone.OK)
        } else {
            assocLine = Line.of(say(if (sender) Msg.ASSOC_IS_RECEIVER else Msg.ASSOC_NOT_LIGHT), Tone.ERR)
        }
        refreshUnits()
    }

    fun forgetUnit(role: UnitRole) {
        val old = addrFlow.value.of(role).address
        if (unitFlow.value == role) select(UnitRole.RECEIVER)
        runCatching { Pairing.currentOf(app, role)?.let { Pairing.forget(app, it) } }
        if (role == UnitRole.SENDER) Assoc.clearSender(app) else Assoc.clearLight(app)
        if (old != null && !demoFlow.value) owner.release(old)
        assocLine = Line.NONE
        refreshUnits()
    }

    // ---- access ----

    var generated by mutableStateOf(false)
        private set
    var accessLine by mutableStateOf(Line.NONE)
        private set

    fun markGenerated(on: Boolean) { generated = on }

    // The keys go; the links close because they hold the old key.
    fun forgetKeys() {
        keyFile.delete()
        loraStore.delete()
        owner.resetAll()
        generated = false
        keyRev++
        accessLine = Line.of(say(Msg.KEYS_FORGOTTEN))
    }

    // ---- setup, clear ----

    // The setup code as typed. Memory only (no saved state), cleared after a successful run.
    var setupCode by mutableStateOf("")
    var errorField by mutableStateOf<String?>(null)
        private set
    var setupLine by mutableStateOf(Line.NONE)
        private set
    var setupBusy by mutableStateOf(false)
        private set
    var victronKey by mutableStateOf("")
    var victronLine by mutableStateOf(Line.NONE)
        private set
    var victronBusy by mutableStateOf(false)
        private set

    val anyRun: Boolean get() = setupBusy || victronBusy || otaActive

    private fun form(): SetupForm = SetupForm(code = setupCode, bleKey = keyFile.load(), loraKey = loraStore.load())

    private fun wipe(f: SetupForm) {
        f.bleKey?.fill(0)
        f.loraKey?.fill(0)
    }

    // Setup of a new unit (clearAll false) or "delete everything" through the provisioning window of the selected unit.
    fun startSetup(clearAll: Boolean) {
        if (anyRun) return
        val address = addrFlow.value.of(unitFlow.value).address
        if (address == null) { setupLine = Line.of(say(Msg.NO_UNIT), Tone.ERR); return }
        val light = unitFlow.value == UnitRole.LIGHT || session.value?.role == webasto.protocol.Role.LIGHT
        // The light has no code; runLightSetup checks for its key itself.
        val errs = if (light) emptyList() else if (clearAll) Setup.codeErrors(setupCode) else form().let { f -> try { Setup.validate(f) } finally { wipe(f) } }
        if (errs.isNotEmpty()) {
            errorField = errs[0].field
            setupLine = Line.of(setupErrorSay(errs[0]), Tone.ERR)
            return
        }
        // A visit holds the unit: its link must not be taken away.
        if (VisitService.running.get()) { setupLine = Line.of(say(Msg.DEVICE_BUSY), Tone.ERR); return }
        errorField = null
        setupBusy = true
        setupLine = Line.of(say(Msg.CONNECTING))
        scope.launch {
            var f: SetupForm? = null
            val res = try {
                f = form()
                // The normal link ends before the setup connection opens (stop() returns when it is closed): two clients
                // of one LE link, and the firmware would see a connection that authenticated with K before the window.
                owner.current(address)?.stop()?.join()
                val connect: suspend (String?) -> ProvOutcome = { code -> ProvLink.connect(app, address, code) { AppLog.add(app, it) } }
                val progress = { s: Say -> setupLine = Line.of(s) }
                when {
                    light && clearAll -> runLightClear({ connect(null) }, progress)
                    light -> runLightSetup(f, { connect(null) }, progress)
                    clearAll -> runClear(setupCode, { connect(it) }, progress)
                    else -> runSetup(f, { connect(it) }, progress)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FlowResult(false, listOf(say(Msg.PLAIN, e.message ?: e.javaClass.simpleName)))
            } finally {
                f?.let(::wipe)
                // Only while the screen still holds the link; after onStop the entry is gone and nothing restarts.
                owner.current(address)?.takeIf { owner.holds(address) > 0 }?.start(retry = true)
                setupBusy = false
            }
            finish(res)
        }
    }

    private fun finish(res: FlowResult) {
        errorField = if (res.invalid) res.invalidField else null
        if (res.cancelled) { setupLine = Line.NONE; return }
        if (res.ok) setupCode = ""
        setupLine = res.line()
    }

    // ---- Victron ----

    fun sendVictron(clear: Boolean) {
        if (anyRun) return
        val s = session.value
        if (s == null || s.state.value !is ConnState.Ready) { victronLine = Line.of(say(Msg.CONNECT_FIRST_SEND), Tone.ERR); return }
        if (s.busy.value) return
        victronBusy = true
        scope.launch {
            val res = try {
                runVictron(victronKey, clear, s.frames()) { victronLine = Line.of(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FlowResult(false, listOf(say(Msg.SEND_FAILED, e.message ?: "")))
            }
            victronBusy = false
            if (res.ok) victronKey = ""
            victronLine = res.line()
        }
    }

    // ---- log and console ----

    var logOn by mutableStateOf(false)
        private set
    var logLines by mutableStateOf<List<String>>(emptyList())
        private set
    var logFilter by mutableStateOf("")
    var consoleText by mutableStateOf("")
    var consoleLine by mutableStateOf(Line.NONE)
        private set
    private var logJob: Job? = null

    fun toggleLog() {
        val s = session.value ?: return
        if (logOn) { logReset(); return }
        scope.launch {
            logLines = s.logSnapshot()
            logJob = launch {
                s.logLines.collect { l -> logLines = (logLines + l).takeLast(webasto.protocol.LogStream.LOG_MAX) }
            }
            if (s.logStart()) {
                logOn = true
                consoleLine = Line.NONE
            } else {
                logJob?.cancel()
                consoleLine = Line.of(say(Msg.LOG_UNAVAILABLE), Tone.ERR)
            }
        }
    }

    // Ends the subscription (also when the link is gone or the session was replaced).
    fun logReset() {
        logJob?.cancel()
        logJob = null
        if (!logOn) return
        logOn = false
        val s = session.value ?: return
        scope.launch { runCatching { s.logStop() } }
    }

    fun sendConsole(text: String) {
        val s = session.value
        if (s == null || !logOn) return
        val line = consoleCommand(text)
        if (line == null) { consoleLine = Line.of(say(Msg.CONSOLE_REFUSED), Tone.ERR); return }
        consoleLine = Line.NONE
        scope.launch {
            val o = s.console(line)
            if (!o.ok) consoleLine = Line.of(failureSay(o), Tone.ERR)
        }
    }

    // ---- firmware ----

    private val otaRunner = OtaRunner.of(app)
    val ota: StateFlow<OtaState> get() = otaRunner.state
    var otaActive by mutableStateOf(false)
        private set

    init { scope.launch { otaRunner.state.collect { otaActive = it.active } } }

    fun checkOta() {
        val i = session.value?.info?.value
        otaRunner.check(i?.fw, i?.role)
    }

    // The link stays held (like a visit) until the run ends, also when the tab or the screen is left meanwhile.
    fun startOta() {
        if (anyRun || demoFlow.value) return
        val i = session.value?.info?.value
        val address = addrFlow.value.of(unitFlow.value).address ?: return
        val held = AtomicReference<String?>(null)
        otaRunner.install(i?.fw, i?.role, release = { held.getAndSet(null)?.let { owner.releaseVisit(it) } }) {
            // Not cancellable: a hold taken after a cancel would never be given back.
            withContext(Dispatchers.IO + NonCancellable) { runCatching { owner.acquireVisit(address) }.getOrNull()?.also { held.set(address) } }
        }
    }

    fun cancelOta() = otaRunner.cancel()

    // ---- TX power ----

    var txPending by mutableStateOf<Int?>(null)
    var txLine by mutableStateOf(Line.NONE)
        private set
    var txBusy by mutableStateOf(false)
        private set

    // dbm 0 is Auto.
    fun sendTx(dbm: Int) {
        val s = session.value
        if (s == null || s.state.value !is ConnState.Ready || txBusy) return
        txPending = if (dbm == 0) null else dbm
        txBusy = true
        txLine = Line.of(if (dbm == 0) say(Msg.TX_AUTO_SENDING) else say(Msg.TX_SENDING, dbm))
        scope.launch {
            val o = try {
                s.command(if (dbm == 0) Cmd.txPowerAuto() else Cmd.txPower(dbm)) { r ->
                    txLine = Line(commandSay(r), if (r.stage == Stage.FAILED) Tone.ERR else Tone.NEUTRAL)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CommandOutcome.failed(CommandFailure.SEND_FAILED, e.message)
            }
            txBusy = false
            if (o.result == null) txLine = Line.of(failureSay(o), Tone.ERR)
        }
    }

    // ---- display and data ----

    fun chooseLanguage(l: AppLanguage) {
        language = l
        AppLanguage.set(app, l)
    }

    // Demo mode: the screens get the demo session. Turning it off connects the real unit again.
    fun setDemo(enabled: Boolean, sc: DemoScenario = scenario) {
        logReset()
        demoStore.set(enabled, sc)
        scenario = sc
        demoFlow.value = enabled
        val o = owner
        if (enabled) {
            o.releaseAll()
            o.connect(null)
        } else {
            o.releaseAll()
            connectAddress(Assoc.address(app))
        }
    }

    private fun connectAddress(address: String?) {
        if (address != null && canConnect()) owner.connect(address)
    }

    companion object {
        @Volatile private var instance: SettingsController? = null

        fun of(ctx: Context): SettingsController =
            instance ?: synchronized(this) { instance ?: SettingsController(ctx.applicationContext).also { instance = it } }
    }
}
