# Webasto app (Android)

Package `dev.webasto.app`, minSdk 33, targetSdk 36. It replaces the wake spike (`android/spike`). Concept and measurements: "Native Android app as the vehicle link" in `docs/ideas.md`.

## What it does

- The phone is associated once with the receiver through the Companion Device Manager (one chooser tap, filter on the receiver service UUID). The system then reports the receiver's advertisement to `PresenceService`, also with the app process dead.
- `VisitPolicy` (`:logbook`) turns the repeated reports into visits. The first report of a visit starts `VisitService`, a foreground service of type `connectedDevice` (allowed from the background by the association, no battery optimization setting needed).
- The visit: take the session of the receiver (the open screen's, or a new one that connects once), first Status (odometer, ignition), `TimeSet` with the phone clock, `TripsGet`, merge into the stored trips of that receiver (`TripMerge`), visit row, give the session back (the link closes unless the screen holds it), stop. `TimeSet` goes out on every visit because the Status carries no time-valid flag (the PWA does the same before each history download); NotAdopted is normal when the receiver has NTP time. The whole visit has a hard budget of 25 s. When the open screen's session is busy (its history download, a command) for more than 3 s, the visit skips `TimeSet` and `TripsGet`, because `HistorySync` does both and merges the trips with the same `mergeTrips`; it still forwards the Status and records the visit as ok with the text "Verlauf und Fahrten lädt der geöffnete Bildschirm". A failure is logged and shown in the status block, and is not retried.
- After the link is closed the visit forwards data (`UplinkRunner`, see Forwarding). The result is appended to the visit message.
- The screen has four tabs like the PWA (state-based, no navigation library). Übersicht: connection card, heater state tile with Heizen and Aus, values, the last command and the status of the last visit. Klima: target dial, presets and duration. Verlauf: range chips, the five charts of the PWA on a Compose Canvas (see History), then the trip list newest first with its CSV export through the share sheet (`fahrten.csv`), the history CSV and Verlauf löschen. Einstellungen: see the section Einstellungen.
- Look: `WebastoTheme` (`Theme.kt`) has the three palettes of `pwa/styles.css` (Hell, Dunkel, Nachtlicht); System follows the phone for Hell and Dunkel, the stored choice (SharedPreferences `ui`, key `theme`) overrides it. The colors that Material3 has no slot for are in `WebastoColors.current`. Texts are in `res/values` (German) and `res/values-en`, one file per screen area; `StringResourcesTest` fails when an English string is missing. Visit messages and trip lines stay German (`Texts.kt`, `TripFormat`), because they are stored or covered by tests.

## Connection layer

- `GattTransport` is the GATT interface without Android types; `GattLink` implements it on `BluetoothGatt` (one operation in flight, a new handle per connect). `GattSession` (interface `DeviceSession`) is one authenticated connection with the semantics of `pwa/ble.js`: handshake, sealed frames opened in arrival order, one command at a time with its stages, history and trip downloads (while one streams, other commands get Busy; the wait for the next frame is 6 s, restarted by every frame, and a download ends after 180 s at most), log stream, setup frames, reconnect with the back-off 1, 2, 4, 8, 15 s (8 retries; a `start` during the wait connects at once), no retry after a wrong passphrase or an incompatible firmware. `FakeSession` is the demo unit of `pwa/demo.js` behind the same interface.
- `LinkOwner` (one per process, `Links.of(context)`) holds one session per unit address. The open screen (`connect`, `release`) and the visit (`acquireVisit`, `releaseVisit`) share it; the link closes when neither holds it, the screen's release after 2 s so a rotation does not reconnect. `connect` never loads the key on the caller's thread: a session that does not exist yet is made in the background (`real()` reads and decrypts the key file, outside the lock) and appears in `session(address)`; `acquireVisit` loads on the visit thread. A screen collects `owner.session(address)` and follows the session with `flatMapLatest`.
- Demo mode: SharedPreferences `ui`, keys `demo` and `demoScenario` (`heat`, `vent`, `err`, `nosensor`, `stale`, `sender`, `aux`, empty for the default). `adb shell am start -n dev.webasto.app/.MainActivity --ez demo true --es scn heat` sets them, on a debuggable build only, at the first start and on a new intent of the running activity (not after a rotation). Only the screen gets the demo session; a visit always uses the real unit.
- Tests: `FakeReceiver` (test sources) plays the unit with the protocol module's `Session`; the session tests run in virtual time.

## History

`HistorySync` (process level, started by `MainActivity.attachLink`) records whichever tab is open. Per connection: every status becomes a sample (`HistoryRecorder`, 5 s or on a change of phase, climate or error), and after the first fresh status of a receiver it sends `TimeSet`, downloads the history for the minutes the cache misses (`Commands.historyMaxAgeMin`), fills only the holes of the own recording (`HistoryLog.fill`, `compact`: 2 h full resolution, 1 min buckets up to 30 days, at most 50000 samples) and then reads the trips into the logbook. A failed download (also malformed data) shows its reason above the charts and keeps what is cached. The stored rows are replaced from memory only after they were read successfully. `pause()` (screen stopped) acts after 2 s and a `watch()` before that cancels it, so a rotation restarts no download.

The cache is the Room table `history_samples` (key receiver and time; migration 2 to 3). Live samples are appended every 30 s, a download replaces the rows of the receiver, so the table stays below about 50000 rows per receiver, a few MB inside the backup. The demo unit stays in memory. `app/schemas/dev.webasto.app.AppDb/3.json` is exported by Room (`room.schemaLocation`); `HistoryCacheTest` compares the migration SQL with it, so after a schema change export the new version and add its migration. The charts are laid out by `ChartGeometry.kt` (pure, tested in pixels) and drawn by `ChartView.kt`.

## Einstellungen

`SettingsScreen.kt` holds the cards. `SettingsController.kt` holds state and runs; there is one per process, so a run survives a tab change. The flows are plain Kotlin in `SettingsFlows.kt` and return message ids (`Msg`) with arguments, which `SettingsText.kt` turns into text. `SettingsFlowsTest` mirrors `pwa/test/setup.test.js`.

- Gerät: shows the selected unit (the receiver, or the sender once it is associated) with name, role, transport, firmware, BLE profile, address, TX power and connection state. Permissions and both associations are here. The sender association is a second CDM association (`Assoc` keys `senderId`, `senderAddress`). It is never observed, so it never starts a visit. The chooser lists every device with the service UUID: pick `Webasto-TX-...` for the sender. The receiver is refused.
- Zugang: the passphrase becomes K and the LoRa key (`lora.key` in `noBackupFilesDir`, sealed like K). A generated passphrase stays in the field after saving, because the app does not keep it. The typed passphrase, the forwarding form and the busy and message state live in `AppViewModel` (memory only, never in a saved-state Bundle), so a rotation or a language change keeps them; the process ending drops them. Schlüssel vergessen deletes both keys.
- Gerät einrichten: the selected unit is the target (associate a new unit first). The setup opens its own provisioning connection (`ProvLink`, key Kp from the code, outside `LinkOwner`); the normal link of that unit is stopped first and started again afterwards. A running visit blocks the setup. The form has WLAN 1 (PEAP), WLAN 2 and 3, MQTT (receiver only) and the code last. All fields are plain text, like in the PWA. "WLAN und MQTT übernehmen" uses the normal connection (NetSet, NetCommit), "Alles auf dem Gerät löschen" ProvClear and ProvCommit. The app sends the WLAN and MQTT values without storing them. They stay in memory while the app runs and are cleared after a successful run.
- Victron, Log, Firmware: as in the PWA. Victron and Log are for the receiver only. The console takes only lines the firmware accepts (`Commands.normalizeConsole`). Setup, Victron, Log and Firmware are hidden in demo mode.
- Sendeleistung: slider, quick choices and Set. Above 10 dBm a confirmation appears, as in the PWA; Auto needs none.
- Anzeige: color scheme and language (`LocaleManager`, system by default). Daten: demo mode and scenario. App: version and a link to the repository.

## Forwarding

Both targets are optional and set in the tab Einstellungen (card "Weiterleitung"). The values are sealed like the key (`SealedFile`, AES-GCM with an Android Keystore key, file `uplink.cfg` in `noBackupFilesDir`) and are not part of the backup. The two targets are independent: a failure of one does not stop the other, and nothing is retried inside the visit. The next visit, or the button "Jetzt senden", tries again.

- Nextcloud Tables: `JourneyUploader` merges the stored trips into journeys (`Journeys`: a pause below 30 min joins, a trip that arrives or departs at home splits; open, undated and arrival-less trips are left out) and sends every journey that is final and not yet sent, oldest first, as a row of the table (API v1, `POST /index.php/apps/tables/api/1/tables/<id>/rows`, app password as basic auth). A journey is final when it ends at home or its last arrival is 30 min old, and no open trip started within 30 min after it (that trip would join it when it closes). One upload run at a time per process. The row uses the column ids of the former Home Assistant logbook (`JourneyRow`): 1 start in epoch seconds, 2 and 3 start and end as `yyyy-MM-dd HH:mm` in the phone's time zone, 4 and 5 odometer at start and end, 6 km, 7 and 8 start and arrival at home as `true` or `false`, 9 constant `false`. A sent journey is recorded in table `uploads` only after the server answered 200 or 201. The API has no idempotency key, so a lost answer after a stored row gives a duplicate on the retry. A new or changed Nextcloud target (other address or table) forgets the records of the old one and starts without the existing journeys, because the table already holds them; the box "Vorhandene Fahrten auch senden" sends them instead. Redirects are not followed, so a redirect counts as a failure.
- MQTT: after a visit with a Status, `MqttRelay` publishes `state`, `mode/state`, `temperature/state` and `power/state` below the topic base (default `webasto/receiver`), retained, QoS 1, with the same JSON fields as the receiver (`StateJson`, docs/mqtt-ha.md). Discovery stays with the receiver firmware, so the Home Assistant entities exist once the receiver has published them. The client is `MqttSession` (MQTT 3.1.1, CONNECT, PUBLISH, DISCONNECT over a plain or TLS socket with host name check, 8 s timeouts); it has no will and no availability topic.

## Build

Needs Docker (Colima) and no JDK on the host:

```
android/build-app.sh
```

It runs `:app:testDebugUnitTest` and `:app:assembleDebug` in `mingc/android-build-box` and copies the APK to `android/app/build/app-debug.apk`. Other Gradle tasks can be passed as arguments (`android/build-app.sh :app:assembleRelease`). The version comes from the git tag like `FW_VERSION` (`-PappVersion`, `versionCode` = major * 1000000 + minor * 1000 + patch). The Docker volumes are those of `build-spike.sh`, so the debug signing key stays the same and a new APK installs over the old one. `-Pandroid.useAndroidX=true` is passed on the command line because the project has no `gradle.properties`. `:app` is only part of the Gradle build when `ANDROID_HOME` is set, so `android/build.sh` (protocol and logbook tests) does not need the SDK.

## Release

A tag `vX.Y.Z` makes `.github/workflows/release.yml` build the firmware and, in the job `android`, the signed APK `webasto-app.apk` (with `SHA256SUMS-app`) on the same GitHub release. The signing key lives in four repository secrets (`ANDROID_KEYSTORE_B64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`); `android/release-key.sh <directory>` creates the key and sets them. Without the key variables `assembleRelease` gives an unsigned APK. The release APK is signed with another key than the debug APK, so a phone with the debug build must uninstall it first (the logbook is then restored from the Android backup or lost). `.github/workflows/android.yml` runs the tests and the debug build on every change below `android/`.

## First start

1. Install the APK (`adb install -r android/app/build/app-debug.apk`) and open the app.
2. Enter the passphrase of the receiver (at least 12 characters, blanks at the edges are removed) and tap Passphrase speichern. The app keeps only the derived key K, in `noBackupFilesDir/ble.key`, sealed with an AES-GCM key from the Android Keystore. The passphrase itself is not stored.
3. Tap Berechtigungen anfordern and allow Bluetooth (nearby devices) and notifications.
4. Tap Receiver zuordnen. The chooser lists devices that advertise the receiver service; the receiver advertises only in Active state, so switch the ignition on first. The sender has the same service UUID and can appear too, so pick the receiver (`Webasto-RX-...`; the app refuses a sender after the handshake). Pick it once.
5. From then on every ignition on (the receiver advertises while Active) starts a visit within seconds to about half a minute.

## Backup and restore

`allowBackup` is on. `data_extraction_rules.xml` and `backup_rules.xml` include only the Room database (`logbook.db`: trips, visits, uploads and the history of each receiver) and exclude shared preferences and files. The key file is in `noBackupFilesDir` and never leaves the phone; the association id and receiver address are in shared preferences and are not backed up either.

After a restore or a move to a new phone the logbook is back, including the record of the journeys already sent, but the CDM association does not exist any more, and there is no key and no forwarding setup. Set the passphrase again, associate the receiver again (steps 2 to 4) and enter the forwarding values again. The trip list shows the trips of the receiver of the newest visit, so it is visible before the new association.

## Known limits

- Single receiver; the trip list shows the receiver of the newest visit.
- `VisitPolicy` lives in the process. If the process dies inside the 2 minute gap, the next report counts as a new visit.
- The receiver keeps only its newest 128 trips; the app keeps what it has read. Trips with the same id and a different start time (ids restart after a receiver erase) are kept apart by `TripMerge`; the list is ordered by id, newest first.
- No home flag logic on the phone; the flags come from the receiver.
- Presence observing is registered again each time the app is opened. Whether it survives a reboot or a Bluetooth restart without opening the app is not tested.
- API 33 to 35 use the deprecated `startObservingDevicePresence(String)` and `onDeviceAppeared`, API 36 the `ObservingDevicePresenceRequest`; in the spike only the API 36 path ran, on one phone with Android 17; the other paths are untested.
- Einstellungen has no fuel unit, 24 hour clock or keep-screen-on setting and no button that deletes the stored trips or history.
- No retry between visits except the next visit and the button. A journey that ends while the phone has no network goes out with the next visit.
- The release build is not minified and has not been installed on a phone.
- Log: logcat tag `WEBASTO` and `files/app.log` (64 KB, `adb shell run-as dev.webasto.app cat files/app.log`).
