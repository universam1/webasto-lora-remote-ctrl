# Webasto app (Android)

Package `dev.webasto.app`, minSdk 33, targetSdk 36. It replaces the wake spike (`android/spike`). Concept and measurements: "Native Android app as the vehicle link" in `docs/ideas.md`. Nothing here has run on a device yet.

## What it does

- The phone is associated once with the receiver through the Companion Device Manager (one chooser tap, filter on the receiver service UUID). The system then reports the receiver's advertisement to `PresenceService`, also with the app process dead.
- `VisitPolicy` (`:logbook`) turns the repeated reports into visits. The first report of a visit starts `VisitService`, a foreground service of type `connectedDevice` (allowed from the background by the association, no battery optimization setting needed).
- The visit: connect GATT, MTU 247, handshake, first Status (odometer, ignition), `TimeSet` with the phone clock, `TripsGet`, merge into the stored trips of that receiver (`TripMerge`), visit row, disconnect, stop. `TimeSet` goes out on every visit because the Status carries no time-valid flag (the PWA does the same before each history download); NotAdopted is normal when the receiver has NTP time. The whole visit has a hard budget of 25 s. A failure is logged and shown in the status block, and is not retried.
- The screen has the setup block, the status of the last visit (time, odometer, ignition, result), the trip list newest first and the CSV export through the share sheet (`fahrten.csv`, same content as the PWA export).

## Build

Needs Docker (Colima) and no JDK on the host:

```
android/build-app.sh
```

It runs `:app:testDebugUnitTest` and `:app:assembleDebug` in `mingc/android-build-box` and copies the APK to `android/app/build/app-debug.apk`. The Docker volumes are those of `build-spike.sh`, so the debug signing key stays the same and a new APK installs over the old one. `-Pandroid.useAndroidX=true` is passed on the command line because the project has no `gradle.properties`. `:app` is only part of the Gradle build when `ANDROID_HOME` is set, so `android/build.sh` (protocol and logbook tests) does not need the SDK.

## First start

1. Install the APK (`adb install -r android/app/build/app-debug.apk`) and open the app.
2. Enter the passphrase of the receiver (at least 12 characters, blanks at the edges are removed) and tap Passphrase speichern. The app keeps only the derived key K, in `noBackupFilesDir/ble.key`, sealed with an AES-GCM key from the Android Keystore. The passphrase itself is not stored.
3. Tap Berechtigungen anfordern and allow Bluetooth (nearby devices) and notifications.
4. Tap Receiver zuordnen. The chooser lists devices that advertise the receiver service; the receiver advertises only in Active state, so switch the ignition on first. The sender has the same service UUID and can appear too, so pick the receiver (`Webasto-RX-...`; the app refuses a sender after the handshake). Pick it once.
5. From then on every ignition on (the receiver advertises while Active) starts a visit within seconds to about half a minute.

## Backup and restore

`allowBackup` is on. `data_extraction_rules.xml` and `backup_rules.xml` include only the Room database (`logbook.db`, trips and visits) and exclude shared preferences and files. The key file is in `noBackupFilesDir` and never leaves the phone; the association id and receiver address are in shared preferences and are not backed up either.

After a restore or a move to a new phone the logbook is back, but the CDM association does not exist any more and there is no key. Set the passphrase again and associate the receiver again (steps 2 to 4). The trip list shows the trips of the receiver of the newest visit, so it is visible before the new association.

## Known limits

- Single receiver; the trip list shows the receiver of the newest visit.
- `VisitPolicy` lives in the process. If the process dies inside the 2 minute gap, the next report counts as a new visit.
- The receiver keeps only its newest 128 trips; the app keeps what it has read. Trips with the same id and a different start time (ids restart after a receiver erase) are kept apart by `TripMerge`; the list is ordered by id, newest first.
- No home flag logic on the phone; the flags come from the receiver.
- Presence observing is registered again each time the app is opened. Whether it survives a reboot or a Bluetooth restart without opening the app is not tested.
- API 33 to 35 use the deprecated `startObservingDevicePresence(String)` and `onDeviceAppeared`, API 36 the `ObservingDevicePresenceRequest`; in the spike only the API 36 path ran, on one phone with Android 17; the other paths are untested.
- No MQTT relay, no OTA, no provisioning (stay in the PWA).
- Log: logcat tag `WEBASTO` and `files/app.log` (64 KB, `adb shell run-as dev.webasto.app cat files/app.log`).
