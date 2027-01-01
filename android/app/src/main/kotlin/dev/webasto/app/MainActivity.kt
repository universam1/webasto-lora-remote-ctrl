package dev.webasto.app

import android.Manifest
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import android.view.WindowManager
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import webasto.logbook.TripCsv
import webasto.protocol.Trip
import webasto.protocol.deriveKey

// One activity: the tab shell (overview, climate, history, settings). The logic of a visit runs in VisitService.
class MainActivity : ComponentActivity() {
    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private lateinit var keyFile: KeyFile
    private lateinit var uplinkStore: UplinkStore
    private val dao by lazy { AppDb.get(this).log() }

    private val vm: AppViewModel by viewModels()
    private var assocHandled = false
    private lateinit var themeStore: ThemeStore
    private var theme by mutableStateOf(ThemeChoice.System)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        themeStore = ThemeStore.of(this)
        theme = themeStore.load()
        // Only the first start takes the extras; a recreation must not replay them over the user's choice.
        if (savedInstanceState == null) demoRequest(debuggable(), intent)?.let { DemoStore.of(this).set(it.enabled, it.scenario) }
        if (savedInstanceState == null) bulkRequest(debuggable(), intent)?.let(::startBulk)
        if (savedInstanceState == null) otaTestRequest(debuggable(), intent)?.let(::startOtaTest)
        keyFile = KeyFile.forApp(noBackupFilesDir)
        uplinkStore = UplinkStore(SealedFile.forUplink(noBackupFilesDir))
        vm.loadForm { ForwardingForm.of(uplinkStore.load()) }
        // A key stored in the background connects only while the screen is started; onStart covers the rest.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { vm.keyRev }.drop(1).collect { refresh(); attachLink() }
            }
        }
        // The screen stays on while an update over Bluetooth runs, whichever tab is open.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                OtaRunner.of(applicationContext).state.map { it.active }.distinctUntilChanged().collect { on ->
                    if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        setContent {
            val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
                val info = if (r.resultCode == RESULT_OK)
                    r.data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java) else null
                // RESULT_OK without the extra: onAssociationCreated delivers the association.
                if (info != null) onAssociated(info) else if (r.resultCode != RESULT_OK) message(getString(R.string.settings_associate_failed))
            }
            val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh(); attachIfStarted() }
            // Room returns a new Flow per call; collecting a new one on every recomposition would loop.
            val visit by remember { dao.lastVisit() }.collectAsState(null)
            val trips by remember { dao.currentTrips() }.collectAsState(emptyList())
            AppScreen(
                setup = vm.ui,
                visit = visit,
                trips = trips.map { it.toTrip() },
                onSaveKey = ::saveKey,
                onPermissions = { perms.launch(permissions) },
                onAssociate = { associate { chooser.launch(IntentSenderRequest.Builder(it).build()) } },
                onExport = ::exportCsv,
                draft = vm.draft(),
                onSaveForwarding = ::saveForwarding,
                onSendNow = ::sendNow,
                theme = theme,
                onTheme = { theme = it; themeStore.save(it) },
            )
        }
    }

    // The screen holds the shared link while it is visible (LinkOwner); a visit may hold it too.
    override fun onStart() {
        super.onStart()
        attachLink()
    }

    override fun onStop() {
        HistorySync.of(this).pause()
        Links.of(this).releaseAll()
        super.onStop()
    }

    // adb shell am start on a running debug build: the activity is on top already.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bulkRequest(debuggable(), intent)?.let(::startBulk)
        otaTestRequest(debuggable(), intent)?.let(::startOtaTest)
        val request = demoRequest(debuggable(), intent) ?: return
        if (shouldAttach(lifecycle.currentState)) SettingsController.of(this).setDemo(request.enabled, request.scenario)
        else DemoStore.of(this).set(request.enabled, request.scenario)
    }

    // The transfer test of the adb intent runs on the selected unit; the link of the screen is connecting meanwhile.
    private fun startBulk(r: BulkRequest) {
        val app = applicationContext
        val role = SettingsController.of(this).unit.value
        val owner = Links.of(app)
        // A hold like the visit's, so that a screen off or the background does not close the link 2 s into the matrix.
        val held = AtomicReference<String?>(null)
        BulkRunner.of(app).start(matrixOf(r), release = { held.getAndSet(null)?.let { owner.releaseVisit(it) } }) {
            val address = Assoc.addressOf(app, role)
            val s = address?.let { a -> withContext(Dispatchers.IO) { runCatching { owner.acquireVisit(a) }.getOrNull() }?.also { held.set(a) } }
            if (s == null) null else BulkRunner.connected { s }
        }
    }

    // The update test of the adb intent: the install flow of the Firmware page with the files of a directory, on the selected unit.
    private fun startOtaTest(r: OtaTestRequest) {
        val app = applicationContext
        val driver = OtaTestDriver.of(app)
        val dir = otaTestDir(filesDir, r.dir) ?: return driver.reject("bad-dir")
        val role = SettingsController.of(this).unit.value
        val owner = Links.of(app)
        val held = AtomicReference<String?>(null)
        driver.start(LocalOtaSource(dir, r.badHash), r.cancelAt, release = { held.getAndSet(null)?.let { owner.releaseVisit(it) } }) {
            val address = Assoc.addressOf(app, role)
            val s = address?.let { a -> withContext(Dispatchers.IO) { runCatching { owner.acquireVisit(a) }.getOrNull() }?.also { held.set(a) } }
            if (s == null) null else BulkRunner.connected(OtaTestDriver.SESSION_WAIT_MS) { s }
        }
    }

    private fun debuggable() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    // A callback that arrives after onStop or onDestroy must not take a hold nothing releases.
    private fun attachIfStarted() {
        if (shouldAttach(lifecycle.currentState)) attachLink()
    }

    private fun attachLink() {
        val owner = Links.of(this)
        val sync = HistorySync.of(this)
        if (DemoStore.of(this).active() != null) {
            sync.watch(null, demo = true)
            owner.connect(null)
            return
        }
        val address = Assoc.address(this)
        sync.watch(address, demo = false)
        if (address == null) return
        val granted = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (granted && keyFile.exists()) owner.connect(address)
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // Registering again is harmless and covers a restart of the Bluetooth stack or of the phone.
        runCatching { Pairing.current(this)?.let { Pairing.observe(this, it) } }
    }

    private fun message(text: String) = vm.message(text)

    private fun refresh() {
        val assoc = runCatching { Pairing.current(this) }.getOrNull()
        vm.update { it.copy(
            keyStored = keyFile.exists(),
            permissionsGranted = permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED },
            receiver = assoc?.let { Pairing.address(it) },
        ) }
    }

    // The passphrase is trimmed; only K is kept.
    private fun saveKey(passphrase: String) {
        val p = passphrase.trim()
        if (p.length < MIN_PASSPHRASE) {
            message(getString(R.string.settings_min_chars, MIN_PASSPHRASE))
            return
        }
        // The job and its result touch the app context and the ViewModel only: the activity may be gone by then.
        val app = applicationContext
        val file = keyFile
        vm.runBusy({
            val k = deriveKey(p)
            try { file.save(k) } finally { k.fill(0) }
            LoraKeyStore.of(app).savePassphrase(p)
            Links.of(app).resetAll()
        }) { r ->
            vm.message(if (r.isSuccess) app.getString(R.string.settings_key_stored) else r.exceptionOrNull()?.message ?: app.getString(R.string.shell_error))
            if (r.isSuccess) vm.keyChanged()
        }
    }

    // A Nextcloud target that is new or changed starts without the old journeys, unless sendOld is set: the table
    // already holds what the Home Assistant logbook wrote. The marks are set before the config is saved.
    private fun saveForwarding(form: ForwardingForm, sendOld: Boolean) {
        val cfg = form.toConfig()
        if (cfg == null) {
            vm.update { it.copy(forwardingMessage = getString(R.string.settings_forwarding_invalid)) }
            return
        }
        val before = uplinkStore.load().nextcloud
        val now = cfg.nextcloud
        val isNew = now != null && (before == null || before.root != now.root || before.tableId != now.tableId)
        val app = applicationContext
        val db = dao
        val store = uplinkStore
        vm.runBusy({
            // The records of the old target go, and the existing journeys are marked as sent unless the box is set.
            if (isNew) {
                db.clearUploads("nextcloud")
                if (!sendOld) {
                    val uploads = RoomUploadStore(db)
                    db.receivers().forEach { markAllSent(uploads, "nextcloud", it, System.currentTimeMillis()) }
                }
            }
            store.save(cfg)
        }) { r ->
            if (r.isSuccess) vm.saved(form, cfg)
            vm.update { it.copy(forwardingMessage = if (r.isSuccess) app.getString(R.string.settings_forwarding_saved) else r.exceptionOrNull()?.message ?: app.getString(R.string.shell_error)) }
        }
    }

    // Sends the journeys that are still open, outside a visit (there is no status then, so MQTT stays quiet).
    private fun sendNow() {
        val app = applicationContext
        val db = dao
        val store = uplinkStore
        vm.update { it.copy(forwardingMessage = getString(R.string.settings_sending)) }
        vm.runBusy({
            val run = UplinkRunner(store.load(), RoomUploadStore(db), System::currentTimeMillis) { AppLog.add(app, it) }
            db.receivers().map { run.run(it, null) }.filter { it.isNotEmpty() }.joinToString("; ")
        }) { r ->
            vm.update { it.copy(forwardingMessage = r.getOrNull()?.ifEmpty { app.getString(R.string.settings_nothing_to_send) } ?: r.exceptionOrNull()?.message) }
        }
    }

    private fun associate(launch: (IntentSender) -> Unit) {
        try {
            assocHandled = false
            val cdm = getSystemService(CompanionDeviceManager::class.java)
            cdm.associate(Pairing.request(UnitRole.RECEIVER), mainExecutor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)
                override fun onAssociationCreated(associationInfo: AssociationInfo) = onAssociated(associationInfo)
                override fun onFailure(error: CharSequence?) = message(getString(R.string.settings_associate_failed_why, error))
            })
        } catch (e: Exception) {
            message(getString(R.string.settings_associate_failed_why, e.message))
        }
    }

    // Reached from the callback and from the chooser result, whichever comes first.
    private fun onAssociated(info: AssociationInfo) {
        if (assocHandled) return
        assocHandled = true
        val old = Assoc.address(this)
        // The old association goes only now, so cancelling the chooser keeps the working one.
        runCatching { Pairing.associations(this).filter { it.id != info.id }.forEach { Pairing.forget(this, it) } }
        Pairing.store(this, info)
        // Another receiver: the hold on the old address ends; attachLink() below moves the history to the new one.
        if (old != null && old != Assoc.address(this)) Links.of(this).release(old)
        AppLog.add(this, "ASSOCIATED id=${info.id} addr=${Pairing.address(info)}")
        try {
            Pairing.observe(this, info)
        } catch (e: Exception) {
            AppLog.add(this, "OBSERVE_FAIL ${e.javaClass.simpleName}: ${e.message}")
            message(getString(R.string.settings_associate_failed_why, e.message))
        }
        SettingsController.of(this).associationChanged()
        refresh()
        attachIfStarted()
    }

    // trips: newest first, as shown. The file is oldest first.
    private fun exportCsv(trips: List<Trip>) {
        try {
            val dir = File(cacheDir, "export").apply { mkdirs() }
            val file = File(dir, "fahrten.csv")
            file.writeText(TripCsv.format(trips.asReversed()), Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/csv")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, getString(R.string.history_trips)))
        } catch (e: Exception) {
            message(getString(R.string.history_export_failed, e.message))
        }
    }

    companion object {
        private const val MIN_PASSPHRASE = webasto.protocol.Proto.MIN_PASSPHRASE
    }
}

// The screen takes its link hold only while it is started; before that onStart does it, after that nothing should.
internal fun shouldAttach(state: Lifecycle.State) = state.isAtLeast(Lifecycle.State.STARTED)

class DemoRequest(val enabled: Boolean, val scenario: DemoScenario)

// adb shell am start -n dev.webasto.app/.MainActivity --ez demo true --es scn heat.
// Debug builds only: the activity is exported, and fake heater data must not be switchable from another app.
internal fun demoRequest(debuggable: Boolean, hasDemo: Boolean, demo: Boolean, scn: String?): DemoRequest? =
    if (debuggable && hasDemo) DemoRequest(demo, DemoScenario.of(scn)) else null

private fun demoRequest(debuggable: Boolean, intent: Intent?): DemoRequest? =
    intent?.let { demoRequest(debuggable, it.hasExtra("demo"), it.getBooleanExtra("demo", false), it.getStringExtra("scn")) }

private fun bulkRequest(debuggable: Boolean, intent: Intent?): BulkRequest? =
    intent?.let { bulkRequest(debuggable, it.hasExtra("bulktest"), it.getBooleanExtra("bulktest", false), it.getStringExtra("bulkmatrix")) }

private fun otaTestRequest(debuggable: Boolean, intent: Intent?): OtaTestRequest? =
    intent?.let { otaTestRequest(debuggable, it.getStringExtra("otatest"), if (it.hasExtra("otacancelat")) it.getIntExtra("otacancelat", 0) else null, it.getBooleanExtra("otabadhash", false)) }
