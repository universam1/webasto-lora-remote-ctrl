package dev.webasto.app

import android.Manifest
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import java.io.File
import kotlin.concurrent.thread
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

    private var ui by mutableStateOf(SetupState())
    private var forwarding by mutableStateOf(ForwardingForm())
    private var assocHandled = false
    private lateinit var themeStore: ThemeStore
    private var theme by mutableStateOf(ThemeChoice.System)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        themeStore = ThemeStore.of(this)
        theme = themeStore.load()
        // adb shell am start -n dev.webasto.app/.MainActivity --ez demo true --es scn heat (like ?demo=1&scn= of the PWA)
        if (intent.hasExtra("demo")) DemoStore.of(this).set(intent.getBooleanExtra("demo", false), DemoScenario.of(intent.getStringExtra("scn")))
        keyFile = KeyFile.forApp(noBackupFilesDir)
        uplinkStore = UplinkStore(SealedFile.forUplink(noBackupFilesDir))
        forwarding = ForwardingForm.of(uplinkStore.load())
        setContent {
            val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
                val info = if (r.resultCode == RESULT_OK)
                    r.data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java) else null
                // RESULT_OK without the extra: onAssociationCreated delivers the association.
                if (info != null) onAssociated(info) else if (r.resultCode != RESULT_OK) message(getString(R.string.settings_associate_failed))
            }
            val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh(); attachLink() }
            // Room returns a new Flow per call; collecting a new one on every recomposition would loop.
            val visit by remember { dao.lastVisit() }.collectAsState(null)
            val trips by remember { dao.currentTrips() }.collectAsState(emptyList())
            AppScreen(
                setup = ui,
                visit = visit,
                trips = trips.map { it.toTrip() },
                onSaveKey = ::saveKey,
                onPermissions = { perms.launch(permissions) },
                onAssociate = { associate { chooser.launch(IntentSenderRequest.Builder(it).build()) } },
                onExport = ::exportCsv,
                forwarding = forwarding,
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

    private fun message(text: String) {
        ui = ui.copy(message = text)
    }

    private fun refresh() {
        val assoc = runCatching { Pairing.current(this) }.getOrNull()
        ui = ui.copy(
            keyStored = keyFile.exists(),
            permissionsGranted = permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED },
            receiver = assoc?.let { Pairing.address(it) },
        )
    }

    // The passphrase is trimmed like in setPassphrase() of pwa/ble.js; only K is kept.
    private fun saveKey(passphrase: String) {
        val p = passphrase.trim()
        if (p.length < MIN_PASSPHRASE) {
            message(getString(R.string.settings_min_chars, MIN_PASSPHRASE))
            return
        }
        ui = ui.copy(busy = true)
        thread(name = "derive") {
            val result = runCatching {
                val k = deriveKey(p)
                try { keyFile.save(k) } finally { k.fill(0) }
                LoraKeyStore.of(this).savePassphrase(p)
                Links.of(this).resetAll()
            }
            runOnUiThread {
                ui = ui.copy(busy = false, message = if (result.isSuccess) getString(R.string.settings_key_stored) else result.exceptionOrNull()?.message ?: getString(R.string.shell_error))
                refresh()
                if (result.isSuccess) attachLink()
            }
        }
    }

    // A Nextcloud target that is new or changed starts without the old journeys, unless sendOld is set: the table
    // already holds what the Home Assistant logbook wrote. The marks are set before the config is saved.
    private fun saveForwarding(form: ForwardingForm, sendOld: Boolean) {
        val cfg = form.toConfig()
        if (cfg == null) {
            ui = ui.copy(forwardingMessage = getString(R.string.settings_forwarding_invalid))
            return
        }
        val before = uplinkStore.load().nextcloud
        val now = cfg.nextcloud
        val isNew = now != null && (before == null || before.root != now.root || before.tableId != now.tableId)
        ui = ui.copy(busy = true)
        thread(name = "forwarding") {
            val result = runCatching {
                // The records of the old target go, and the existing journeys are marked as sent unless the box is set.
                if (isNew) {
                    dao.clearUploads("nextcloud")
                    if (!sendOld) {
                        val store = RoomUploadStore(dao)
                        dao.receivers().forEach { markAllSent(store, "nextcloud", it, System.currentTimeMillis()) }
                    }
                }
                uplinkStore.save(cfg)
            }
            runOnUiThread {
                forwarding = ForwardingForm.of(cfg)
                ui = ui.copy(busy = false, forwardingMessage = if (result.isSuccess) getString(R.string.settings_forwarding_saved) else result.exceptionOrNull()?.message ?: getString(R.string.shell_error))
            }
        }
    }

    // Sends the journeys that are still open, outside a visit (there is no status then, so MQTT stays quiet).
    private fun sendNow() {
        ui = ui.copy(busy = true, forwardingMessage = getString(R.string.settings_sending))
        thread(name = "send") {
            val text = runCatching {
                val run = UplinkRunner(uplinkStore.load(), RoomUploadStore(dao), System::currentTimeMillis) { AppLog.add(this, it) }
                dao.receivers().map { run.run(it, null) }.filter { it.isNotEmpty() }.joinToString("; ")
            }
            runOnUiThread {
                ui = ui.copy(busy = false, forwardingMessage = text.getOrNull()?.ifEmpty { getString(R.string.settings_nothing_to_send) } ?: text.exceptionOrNull()?.message)
            }
        }
    }

    private fun associate(launch: (IntentSender) -> Unit) {
        try {
            assocHandled = false
            val cdm = getSystemService(CompanionDeviceManager::class.java)
            cdm.associate(Pairing.request(), mainExecutor, object : CompanionDeviceManager.Callback() {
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
        // The old association goes only now, so cancelling the chooser keeps the working one.
        runCatching { Pairing.associations(this).filter { it.id != info.id }.forEach { Pairing.forget(this, it) } }
        Pairing.store(this, info)
        AppLog.add(this, "ASSOCIATED id=${info.id} addr=${Pairing.address(info)}")
        try {
            Pairing.observe(this, info)
        } catch (e: Exception) {
            AppLog.add(this, "OBSERVE_FAIL ${e.javaClass.simpleName}: ${e.message}")
            message(getString(R.string.settings_associate_failed_why, e.message))
        }
        refresh()
    }

    // trips: newest first, as shown. The file is oldest first like the PWA export.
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
