# BLE and the Android app

Receiver and sender expose the same GATT profile (profile v2) through `BleServer` (`lib/ble_gatt`). The Android app in `android/` is the client. Both ends authenticate with a shared passphrase in the application; there is no BLE pairing and no bond slot per phone. Host logic is in `lib/webasto_core/ble_profile.h`, `ble_session.h`, `ble_name.h`, `sender_ble_map.h` and `lib/ble_gatt/ble_cmd.h`.

Status: implemented. Handshake and connection work on the receiver (connect 2.8 s, handshake 0.35 s, measured with the `ble_auth` tool of `mcp-serial-debug` while BLE was kept on in Sleep, see [power](power.md)). The app has connected to a dummy receiver on a phone, but not yet to a real receiver or sender, and two phones at once have not been tested either.

## Authentication design

BLE pairing is off (`setSecurityAuth(false, false, false)`). The phone holds a passphrase, and authentication and encryption run in the application. There is no ECDH underneath, so whoever records a handshake can guess the passphrase offline. The passphrase must therefore be at least 12 characters and the key derivation is slow (PBKDF2, 20000 iterations).

Setup:

- The firmware holds no passphrase and no compiled-in key. At boot `secrets::bleKey()` reads K from NVS (namespace `sec`, key `ble`), written by the setup ([Provisioning](#provisioning)). The log says `[secrets] BLE key from NVS`.
- Without a valid record the device draws a random K with `esp_fill_random` at every boot and logs `[secrets] BLE key not set up (random until the setup)`. A normal handshake then fails; the setup window is the only way in. The device never runs PBKDF2.
- The app derives two keys from the passphrase entered once under Einstellungen, Zugang (a plain text field; a button generates a random one of 24 characters from the code alphabet, 120 bits): the BLE key K and the 16 byte LoRa key. It stores only the two keys, each in a file in `noBackupFilesDir` sealed with AES-GCM under an Android Keystore key, and not the passphrase. A generated passphrase stays in the field after saving, so it has to be written down: every further phone and every new device needs the same passphrase. "Schlüssel vergessen" deletes both keys. If only the BLE key is stored, the card says so and the passphrase has to be saved once more.

`K = PBKDF2-HMAC-SHA256(passphrase, salt "webasto-ble-v2", 20000 iterations, 32 bytes)`. Salt and iteration count come from `ble_session.h`.

The app derives the LoRa key from the same passphrase: `PBKDF2-HMAC-SHA256(passphrase, salt "webasto-lora-v1", 600000 iterations, 16 bytes)`. The device never derives it (it only stores the 16 bytes sent in the setup), so the high count costs the phone about a second. Radio packets can be recorded by anyone in range, so a short passphrase weakens the radio key more than the BLE key: use the generated one or at least 12 random characters. The setup code is not part of either key: every device draws its own code each time its window opens.

## GATT profile

Service `7e5a0001-4b1d-4c5e-9a3f-2f6d0c1b8a10`. The characteristic UUIDs differ in the 4th hex digit of the first group.

| UUID | Name | Properties | Content |
| --- | --- | --- | --- |
| `7e5a0002-...` | Info | read | one plain byte `02` (profile version). The full Info frame arrives sealed inside OK. |
| `7e5a0003-...` | Status | notify, sealed | 53 bytes, see below |
| `7e5a0004-...` | Command | write with response, sealed | `[op u8][cmdId u8][args]` |
| `7e5a0005-...` | Result | notify, sealed | `[cmdId][stage][result][detail]` |
| `7e5a0006-...` | History | notify, sealed | receiver only, see below |
| `7e5a0007-...` | Auth | write, notify, plain | handshake |
| `7e5a0008-...` | Log | notify, sealed (AAD 8) | log lines of the receiver (section Log and console) |
| `7e5a0009-...` | Bulk | write without response, notify, plain | data frames and ACK / NAK / DONE of a bulk transfer (section Bulk transfer) |

The service UUID is in the advertisement, the name in the scan response. The device offers ATT MTU 517, the phone's request decides. It asks for data length 251 at every connect. Advertising interval is 1600..1680 units of 0.625 ms (1.00 to 1.05 s). The receiver starts with 160..176 units (100 to 110 ms) each time BLE starts, and again when the ignition goes off with no client connected, and keeps it until the first connection or 60 s, so a phone scanning at a low duty cycle finds it within one scan window (`lib/webasto_core/adv_burst.h`, [power](power.md) for the ignition off case); the sender always uses the slow interval. UUIDs are fixed; changing them needs a change in `android/protocol` (`Proto.kt`).

Info (sealed, inside OK): `[ver u8 = 1][role u8: 0 receiver, 1 sender][transport u8: 0 CAN, 1 W-BUS, 2 none][fw: ASCII, up to 16 bytes]`.

### Connection parameters

The receiver asks the central for one of three parameter sets per link (`lib/webasto_core/conn_idle.h`, tests in `test/test_conn_idle`). Intervals are in units of 1.25 ms, timeouts in units of 10 ms.

| Set | Interval | Latency | Timeout | Used |
| --- | --- | --- | --- | --- |
| Normal | 30 to 50 ms (24..40) | 0 | 4 s (400) | at connect, after every command, after a transfer |
| Idle | 400 to 500 ms (320..400) | 0 | 6 s (600) | the link is authenticated and for 15 s no command was written, no bulk or firmware transfer was open and no history or trip download ran |
| Bulk | 7.5 to 15 ms (6..12) | 0 | 5 s (500) | while the link owns a bulk or firmware transfer |

- A new connection starts in Normal, asked at connect. The 15 s count starts when the handshake is done.
- A decrypted command steps back to Normal in the same tick, but the link does not follow at once. On an idle link the first command waits up to one idle interval (400 to 500 ms) until the central's next connection event carries it to the receiver, and the answer waits for the event after that. The central applies the Normal request only at an instant at least six connection events ahead (Core spec), which is 2.4 to 3 s at the idle interval, plus the time the central needs to answer. The return to 30 to 50 ms therefore takes seconds after the first write, and a second command in that time still runs at the idle interval (not measured on hardware).
- The transfer asks for Bulk when it opens. At its end the link gets Normal, not Idle, and the 15 s count starts there. A transfer started from an idle link starts slow: the OtaStart or Test command and the first data frames run at the idle interval until the Bulk set is applied, which takes the same several connection events as above (not measured).
- The status notification rate is unchanged (changes at most once per second, heartbeat every 5 s). At the idle interval a notification waits for the next connection event.
- The sender never steps down: it uses Normal, and Bulk during a transfer.
- A request counts as applied only when the stack took it (return code 0). One refused because an earlier update still runs is repeated every tick (100 ms, 10 ms during a transfer). Any other failure is repeated after 1 s, then 2, 4 and 8 s (`kConnRetryMinMs`, `kConnRetryMaxMs`), and the log line `[ble] conn params request failed rc=<n> conn=<handle>` appears each time; a link that no longer exists (`BLE_HS_ENOTCONN`) is not asked again. A change of the wanted mode (Idle to Normal on a command, Bulk at a transfer) cancels the back-off. After a Normal request the update event of the stack is checked: when Normal is wanted and the link reports an interval above 50 ms (40 units), the request did not take (the callback carries no status, a failed or refused update leaves the old interval), the Normal request is repeated with the same back-off, and an event within the Normal range resets it. The sender does not check events.
- Log lines on the receiver (serial and the BLE log). The handle tells links apart when a laptop and a phone are connected at once: `[ble] conn params idle conn=<handle>` and `[ble] conn params active conn=<handle>` when the stack took a request, and `[ble] conn update conn=<handle> interval=<units of 1.25 ms> latency=<n> timeout=<ms>` on every update event of the stack, with the values the link has then. A central that refused a request, or set its own values, shows in that line; after an accepted idle request it reads interval 320 to 400 and timeout 6000. Two events in the same 100 ms tick log only the last.
- Not verified on hardware: whether Android accepts 400 to 500 ms, how long the step back takes from the idle interval, and the current saved.

### Status layout (little endian)

Fields are only appended and the version byte stays 1. Readers accept 34, 35, 41, 43 and 53 bytes (34 without S_TX_DBM, 35 without the vehicle block 35..40, 41 without the body block 41..42, 43 without the solar block 43..52) and treat missing fields as unknown. Sentinels: temperatures INT16_MIN, voltage 0, odometer 0xFFFFFFFF, rpm and speed 0xFFFF, fuel level 0xFF, gear 0xFF, solar PV power and yield 0xFFFF, solar current INT16_MIN, solar state and error 0xFF.

| Byte | Field | Format |
| --- | --- | --- |
| 0 | version | u8 = 1 |
| 1 | flags | b0-2 phase, b3 bus awake, b4 climate active, b5 interior valid, b6 transport healthy, b7 ignition on (only while the 0x575 frame is younger than 2 s, `kIgnitionFreshMs`, like `vehicleOn`; an older "on" reads as off) |
| 2 | error | b0-3 error code, b4 stored, b5 kl30 lost, b6 assumed, b7 stale |
| 3 | climate state | `ClimateStatus` |
| 4 | heating power | u16, W |
| 6 | fuel used | u16, ml |
| 8 | fuel rate | u16, ml/h |
| 10 | interior | i16, 0.1 degC |
| 12 | outside | i16, 0.1 degC |
| 14 | heater coolant | i16, 0.1 degC |
| 16 | engine coolant | i16, 0.1 degC (0x35B) |
| 18 | starter battery voltage | u16, mV, CAN 0x571, 0 unknown |
| 20 | odometer | u32, km |
| 24 | target | u8, degC |
| 25 | duration (configured) | u16, min |
| 27 | remaining | u16, min |
| 29 | RSSI | i8, sender only (receiver 0) |
| 30 | SNR | i8, sender only |
| 31 | link age | u8, s, age of the last LoRa status on the sender, 255 saturates (receiver 0) |
| 32 | last command id | u8 |
| 33 | last command result | `CmdResult` |
| 34 | TX power | u8, dBm of this device (2..20), other values unknown |
| 35 | engine speed | u16, rpm (0x35B) |
| 37 | vehicle speed | u16, 0.1 km/h (0x359) |
| 39 | fuel level | u8, litres (0x621, scale unconfirmed) |
| 40 | vehicle | b0 engine running, b1 clutch pressed, b2 brake pressed, b4 engine-running known, b5 pedals known |
| 41 | body | b0 driver door open, b1 low beam on, b2 reverse gear, b3 cabin blower on, b4 auxiliary heater (Zuheizer) run, b5 door, low beam and reverse known (0x470), b6 blower known (0x5E1, ignition on), b7 TX power Auto is on |
| 42 | gear | u8: 0 none (standing, clutch pressed, no match), 1..3, 4 higher (4th or 5th), 0xFF unknown |
| 43 | board battery voltage | u16, mV, from the Victron charger (W-BUS build: the heater supply), 0 unknown |
| 45 | solar PV power | u16, W, 0xFFFF unknown |
| 47 | solar yield today | u16, Wh, 0xFFFF unknown |
| 49 | board battery current | i16, 0.1 A, negative = discharge, INT16_MIN unknown |
| 51 | solar charger state | u8, Victron device state (3 bulk, 4 absorption, 5 float, ...), 0xFF unknown |
| 52 | solar charger error | u8, 0 none, 0xFF unknown |

Phase values: 0 Unknown, 1 Off, 2 Heating, 3 RunOn, 4 Ventilating, 5 Error. Climate state values: 0 Off, 1 Idle, 2 Starting, 3 HeaterRunning, 4 Pause, 5 SensorFault, 6 LowBoardBattery, 7 Failed.

The vehicle, body and solar blocks exist only on the receiver, not over LoRa. The solar block holds the Victron record only while it is younger than `kSolarMaxAgeMs` (5 min); otherwise it is all unknown and the app shows no solar values. Gear is derived from rpm and speed (1st to 3rd measured, higher gears shown as "higher"). A heater run the vehicle started itself with the engine running (combustion bit without the control LED, roof unit off) stays phase Heating and sets body b4; the app and both OLEDs show it as "Zuheizer läuft". The same flag is in LoRa errClimate bit 6. LoRa packet layout: [protocol](protocol.md).

Status notification timing: a change of flags, error, climate state, target, last command id or result, engine start or stop, or any body byte goes out at once. Other changes go out at most every 1000 ms. A heartbeat goes out every 5000 ms while a client is subscribed.

### Commands and results

| Op | Name | Args |
| --- | --- | --- |
| 1 | Heat | none |
| 2 | Stop | none |
| 3 | ClimateSet | `[targetC u8 10..24][durationMin u16 LE 10..480]`, also enables the session |
| 4 | ClimateOff | none |
| 5 | Query | none |
| 6 | TxPower | `[dbm u8 2..20, 0 = Auto]`, sets the radio of the device the app is connected to, nothing goes over the air |
| 7 | HistoryGet | `[maxAgeMin u16 LE, 0 = everything]`, receiver only |
| 0x20 | TripsGet | `[]`, receiver only. The trip list arrives on History, see "Trip list" |
| 8 | TimeSet | `[epoch u32 LE]` seconds since 1970 UTC, receiver only. Ok sets the time for the history anchors; NotAdopted when NTP already set it; Unsupported for a value before 2023-11 or on the sender. The app sends it before every history download |
| 0x38 | Bulk | `[sub u8][args]`: sub 0 Abort, sub 1 Test `[mode u8][total u32 LE][window u16 LE]`, sub 2 OtaStart, sub 3 OtaFinish. Both roles, see "Bulk transfer" |

`cmdId` is non-zero. Ops 0x30 to 0x32 are the provisioning ops (section Provisioning), 0x33 (WLAN firmware update, section Firmware update) and 0x34 and 0x35 (WiFi and MQTT edits, section Provisioning) are answered FAILED with Unsupported, 0x36 sets the Victron key (section Victron SmartSolar), 0x37 runs a console command (section Log and console), 0x38 runs a bulk transfer test or a firmware update over BLE (section Bulk transfer), the others from 0x20 up are reserved. Result stages: 0 QUEUED, 1 SENT, 2 ACKED, 3 DONE, 4 FAILED. Result codes (`CmdResult`): 0 Pending, 1 Ok, 2 OkUnconfirmed, 3 NotAdopted, 4 Unsupported, 5 Busy, 6 NoBus, 7 BusOff, 8 Timeout, 9 LowMemory. The detail byte is 0. A command with an unknown op, bad length or out-of-range argument is answered FAILED with Unsupported when the cmdId is known. A full command queue answers Busy. Ventilation is not available over CAN.

### History download (receiver)

The app subscribes to History, then writes HistoryGet. Result shows QUEUED when the download starts and DONE with Ok at the end. FAILED reasons: Busy (a download runs), Unsupported (sender has no history), LowMemory (heap guard), Timeout (no chunk could be sent for 10 s). Chunks go only to the requesting connection. A chunk the stack cannot take is sealed again on the next tick with a new counter.

Each History notification is `[kind u8][seq u8][payload]`. `seq` starts at 0 with the header and counts up per notification, oldest sample first.

- kind 0 header: `[ver u8][cmdId u8][total u16][n1min u16][ageT1 u32][ageT2 u32][periodT1 u8 s][periodT2 u8 s][recBytes u8]`. `ver` is 3 and `recBytes` 16. `total` records follow, the first `n1min` come from the flash log (buckets of 120 s and markers), the rest are 10 s samples from RAM. `ageT1` is the ms since the newest tier-1 sample, `ageT2` the ms since the start of the newest flash bucket of the current run, `0xFFFFFFFF` if there is none. The app also accepts `ver` 1 and 2 with `recBytes` 8.
- kind 1 data: records of 16 bytes (`history_ring.h` `packRecord`), at most (MTU - 3 - 2) / 16 per notification. Bytes 0..7 as before (flags, power raw, fuel ml u16, interior i16, outside raw, weight), then starter battery mV u16 (0 unknown), board battery mV u16 (0 unknown), PV power W u16 (mean of a bucket, 0xFFFF unknown), yield Wh u16 (maximum of a bucket, 0xFFFF unknown).
- kind 2 end: `[chunks u16][records u16][status u8: 0 ok, 1 cut short]`.

Record age: tier 1 record j (0 = oldest) is `ageT1 + (n1 - 1 - j) * periodT1`. In the flash part the client walks backwards: the non-marker records after the last RunStart are the buckets of the current run, the newest has age `ageT2`, each earlier one `periodT2` more. The client subtracts the age from its receive time. Earlier runs are dated by their Anchor markers; a run without one is left out and the chart line breaks there.

Marker records have flags bit 5 set and are never valid. RunStart (flags `0x20`) marks a restart or resync, the time before it is unknown. Anchor (flags `0x60`, epoch u32 in bytes 2..5) gives the epoch of the start of the next bucket of that run.

`maxAgeMin` limits the flash part by an estimate of the bucket count; markers add a few records, so the app filters by real time. One download carries at most 65535 records (about 91 days of buckets).

### Trip list (receiver)

The app writes TripsGet (`[0x20][cmdId]`) after the history download. The answer comes on the History characteristic, oldest trip first, and is refused with Busy while a download runs: kind 3 data `[3][seq][trip * k]` with at most (MTU - 3 - 20 - 2) / 19 trips per notification, then kind 2 end `[chunks u16][trips u16][status u8]` as for the history. One trip is 19 bytes, little endian: `id u32`, `start epoch u32`, `end epoch u32`, `start km u24`, `end km u24`, `flags u8` (b0 open, b1 arrival lost or estimated, b2 dated, b3 departure at home, b4 arrival at home). An epoch of 0 and km `0xFFFFFF` mean unknown. The app asks once per connection, after the history download ended, whatever its result. On Busy it retries once after 1.5 s. The trips are merged into the logbook of the receiver. In the tab Verlauf the list shows the newest trip first with the CSV export through the share sheet; it reads "Fahrten werden geladen …" while loading, "Noch keine Fahrten" for an empty list and "Fahrten: Receiver-Firmware zu alt" when the firmware answers Unsupported. Old firmware answers Unsupported. The receiver keeps the newest 128 trips in RAM for this answer and every trip in flash until the flash wraps (years). `id` rises with every trip and is never reused. Flags b3 (start at home) and b4 (end at home) are always 0 in this firmware; the app is to set them from the phone ([firmware.md](firmware.md), section Trip logger). An arrival that was lost or guessed (restart in the car) has b1 set and may have no end km.

## Handshake (Auth characteristic, no BLE security)

| Step | Direction | Bytes |
| --- | --- | --- |
| HELLO | C -> S | `01` `cn[16]` |
| CHALLENGE | S -> C | `02` `sn[16]` `HMAC(K, "WBS2" cn sn)[0..16]` |
| PROOF | C -> S | `03` `HMAC(K, "WBC2" cn sn)[0..16]` |
| OK | S -> C | `04` followed by the sealed Info frame (AAD 2) |
| FAIL | S -> C | `05`, then the server disconnects |

The client checks the server MAC before it sends its proof, so a fake receiver gets no answer. Session key `SK = HMAC(K, "WBK2" cn sn)[0..16]`, AES-128. cn and sn come from `esp_random()` on the device and from a secure random generator on the client. The server drops a connection that is not authenticated within 5 s and drops it at once after a failed proof. The app waits 4 s for each handshake message. After OK the server notifies the current Status once when the client is subscribed.

## Sealed frames (Info, Status, Command, Result, History)

`[ctr u32 LE][AES-128-GCM ciphertext][tag 16]`, 20 bytes overhead.

- IV (12 bytes): `[dir][0 x 7][ctr u32 LE]`, dir `0x53` server to client, `0x43` client to server.
- AAD: one byte, the characteristic number (2 Info, 3 Status, 4 Command, 5 Result, 6 History), so a frame cannot be moved to another characteristic.
- One counter per direction and connection, starting at 1, shared by all characteristics. The receiver of a frame accepts only a counter above the last accepted one. Gaps are allowed.
- Notifications go to each authenticated connection separately (own SK and counter). Command frames from an unauthenticated, forged or replayed sender get no answer.
- The usable History chunk payload is the MTU minus 3 minus 20 bytes.

## Provisioning

Status: works on both boards. After the setup both log the keys from NVS, and a sender query works with one transmission.

A device takes new keys (LoRa key, BLE key K) only inside a provisioning window. The setup is the only source of secrets; the firmware has none compiled in.

- A device that is not set up (fresh flash, or after ProvClear) uses a random LoRa key and a random K, drawn at every boot. It matches no other device: its LoRa packets fail the MAC check and are dropped, and a normal BLE handshake fails. Boot log: `[secrets] LoRa key not set up (random until the setup)`, `[secrets] BLE key not set up (random until the setup)`. After a setup: `[secrets] LoRa key from NVS`, `[secrets] BLE key from NVS`.

- The menu item Einrichten (both devices, Active state) opens a window of 120 s and shows a 10 character code on the display, alphabet `ABCDEFGHJKLMNPQRSTUVWXYZ23456789`. The window closes after the time, after COMMIT, or when the display is left. Closing drops the provisioning connections.
- The serial console command `prov` (both devices) does the same without the menu and prints `[prov] setup code <code>, window open for 120 s` to the serial port. This is the way for a board without display or button. The code goes only to the serial port: the BLE console refuses `prov`, and the line does not reach the BLE log.
- During the window a new handshake uses `Kp = PBKDF2-HMAC-SHA256(code, "webasto-prov-v1", 4000 iterations, 32 bytes)` instead of K. The handshake and the sealed frames are unchanged. The code carries 50 bits, so a recorded handshake cannot be guessed offline, and a phone nearby cannot take over the device without seeing the display or the USB port. A connection that authenticated with K before the window stays a normal connection and cannot provision.
- Ops on the Command characteristic, accepted only on a provisioning connection, otherwise answered FAILED with Unsupported:

| Op | Name | Args |
| --- | --- | --- |
| 0x30 | ProvSet | `[type u8][payload]` |
| 0x31 | ProvClear | none: forget all stored secrets, the device is then not set up (random keys). It also erases the WiFi slots and MQTT values that a device kept from the former WiFi firmware |
| 0x32 | ProvCommit | none: write the values, close the window, restart after 1.5 s |

- The firmware has no WiFi and no MQTT ([firmware.md](firmware.md), section Build without WiFi). Op 0x34 NetSet and op 0x35 NetCommit, which edited them on a normal connection, are answered FAILED + Unsupported, and so is ProvSet of type 3 and 4. The keys (types 1 and 2) and ProvClear work. A device that ran the former WiFi firmware keeps its WiFi and MQTT values in the NVS; this firmware never reads them, and ProvClear erases them.

- ProvSet types: 1 LoRa key (16 bytes), 2 BLE key K (32 bytes, derived by the app from the passphrase, the device never sees it), 3 WiFi slot and 4 MQTT (both refused as Unsupported). Layout and checks of all types: `lib/webasto_core/prov.h`, native tests in `test/test_prov/`.
- Nothing is written before COMMIT. A rejected value leaves the pending state unchanged. A key of all zeros is refused. A COMMIT without a value answers FAILED.
- A wrong LoRa key stops the radio link. The way back is ProvClear (new window) or USB.
- App: the card "Gerät einrichten" in Einstellungen sends the BLE key and the LoRa key stored under Zugang (the card says whether they are stored; without them the keys on the device stay unchanged) The target is the unit selected at the top of Einstellungen, which has to be associated first. Every device gets the same two keys, so setting up sender and receiver one after the other needs no copying. Everything is filled in first and the setup code comes last, directly above the button, so the 2 minute window is spent on typing 10 characters only. The code ignores case, blanks and dashes; a wrong entry names the problem (missing, how many of 10 characters, which characters are not allowed). The app opens a separate provisioning connection with Kp from the code (the normal link of that unit is stopped first and started again afterwards), sends the filled parts as ProvSet, then ProvCommit. A setup that sends no keys says so in its result. The app sets up no WiFi and no MQTT on the device: the card has no such fields and the app sends no ProvSet of type 3 or 4 and no NetSet or NetCommit. The MQTT target of the app is a setting of the phone (Einstellungen, Weiterleitung, [mqtt-ha.md](mqtt-ha.md)). "Alles auf dem Gerät löschen" sends ProvClear and ProvCommit after a confirmation. The device refuses a setup with Busy while the heater runs or a setup window is open.
- Tested on a phone against both boards (2026-12-02): both log `LoRa key from NVS` and `BLE key from NVS` after the setup and a sender query works. Unverified: the setup from the app against a device and two phones. Whether the firmware discards uncommitted values when the link drops: the pending state is dropped when the window closes.

### Setup without a code (light)

The light has no display. Its window, opened with the button, takes a key exchange instead of a code. On the Auth characteristic the client writes `[6][65 bytes: P-256 public key, uncompressed]`, the device answers `[6][its public key]`. Both compute `Kp = SHA-256("webasto-prov-ecdh-v1" || shared x coordinate || client key || device key)` and continue with the normal handshake on the same connection, with `Kp` as the key. A listener learns nothing. An attacker in range who sits between phone and light during the window can take over the setup; the code of the other boards prevents that, which is why they keep it.

## Log and console

Receiver only. The sender has the characteristic but sends nothing. Without a subscriber nothing is queued.

- Source: `blelog::logf` and `logln` (`lib/common/blelog.*`) replace `Serial.printf` in the receiver tasks. Every line still goes to Serial. While a client is subscribed, lines whose tag is on the allow list (`[can]`, `[climate]`, `[ctrl]`, `[power]`, `[heater]`, `[status]`, `[ble]`, `[lora]`, `[diag]`, `[trip]`, `[hist]`, `[log]`) also go into a 4 KB ring (static, guarded by a critical section). Secrets, provisioning, Victron and update lines are not on the list.
- Transport: `bleTask` sends whole lines, each ended by `\n`, several per notification, up to the MTU payload. A line longer than 160 bytes is cut, a line longer than one notification is split. A full ring drops new lines and the next notification starts with `[log] dropped N`. A notification a client could not take is repeated on the next 100 ms tick.
- Sleep: a subscribed client keeps the receiver out of Sleep like any connection. Unsubscribing or leaving empties the ring. Lines logged in Sleep are not kept.
- Console: op `0x37`, `[ASCII line]`, accepted only on a normal (not setup) connection. It takes the serial console commands: `status`, `can`, `can wake` and `txpower <min|std|power|auto|2..20>`. Not `sleep` (a connected phone keeps the receiver awake). `bleTask` checks and normalises the line (`wh::logstream::parseConsole`), `uiTask` runs it through `handleSerialLine` like a serial line, and the output arrives in the log stream. DONE + Ok means handed over, Unsupported means not on the list or sender, Busy means the previous line is still pending. `can wake` transmits on the vehicle bus, with the same authority as a heat command. `update` is not accepted (there is no WLAN update).
- App: card "Log" in Einstellungen on a receiver connection with firmware 2.15 or newer, with start and stop, a console field for the commands above and a text filter. The last 500 lines are kept.

## Victron SmartSolar

The receiver reads a Victron SmartSolar MPPT from its Instant readout advertisement (manufacturer data, company id `0x02E1`), through a passive scan of the same NimBLE stack that serves the GATT profile. The values go to the OLED page SOLAR, the BLE status and the history, not over LoRa. `kMagicVersion` and the Status characteristic are unchanged.

- Key: the 16 byte "Instant readout" key of the charger (VictronConnect, product info). Op `0x36` on a normal connection, `[key 16 bytes]` stores it in NVS (namespace `sec`, key `vic`), no args clears it. Applied at once, no restart. FAILED with Unsupported for a wrong length, an all-zero key or on the sender, NotAdopted when the NVS write fails. `ProvClear` removes it too. App: card "Victron SmartSolar" in Einstellungen on a receiver connection; the key is not stored on the phone.
- No name or MAC is stored. The scan keeps only Victron solar records whose key check byte equals the first key byte, and a record counts only after decryption gives a plausible battery voltage. A second charger with another key is ignored; with a key whose first byte matches by chance (1 in 256) its records fail the voltage check most of the time.
- Layout (`lib/webasto_core/victron_adv.h`, offsets in the manufacturer data including the company id): 0..1 company id, 2 prefix `0x10`, 4..5 model, 6 record type (`0x01` solar charger), 7..8 IV, 9 first key byte, 10.. ciphertext. AES-128-CTR with the counter block of the IV as two bytes little endian and 14 zero bytes. The record is one block, so the keystream is one AES-ECB encryption. Fields (LSB first): state u8, error u8, battery voltage i16 0.01 V, battery current i16 0.1 A, yield today u16 10 Wh, PV power u16 W, load current 9 bit 0.1 A (bytes 10..11, mask `0x1FF`; read for the OLED Solar page only, not sent over BLE). Not available: `0x7FFF` (voltage, current), `0xFFFF` (yield, power) and `0x1FF` (load current, a charger without load output).
- Scan: passive, 100 ms interval, 50 ms window, duplicates reported. It runs while the BLE stack runs and a key is stored, also while a phone is connected, so the app sees live values. Scan and GATT connection share the radio; the effect on connection timing is not measured. The stack runs in Active and in the listen phase of a passive window ([power.md](power.md), BLE in Sleep), whose listen phase (`listenMs`, 6 s) is the time for the first record. A record that arrived by then is in the published state, a later one is not. Log line every 60 s: `[victron] records ok= bad= other_key= dropped=`.
- Data older than 5 minutes (`wh::kSolarMaxAgeMs`) is dropped from the OLED, BLE and history.
- Verified: the decoder against the published vector of keshavdv/victron-ble (`test/test_victron/`). Not verified: a real charger (the layout above follows the Python and Go decoders; Victron's own PDF omits the prefix and model bytes), the idle advertising interval of the charger, scan next to the GATT server (heap, reconnect times), the load current field.

## Firmware update

The firmware updates over BLE from the app (section Firmware update over BLE under Bulk transfer). The update over WLAN from GitHub is not built: op `0x33`, the console command `update` and the menu item FW aktualisieren answer Unsupported or are hidden ([firmware.md](firmware.md), section Build without WiFi). `lib/common/fw_update.cpp` keeps `fwu::markValid()` and, behind `#ifndef WEBASTO_NO_WIFI`, the WLAN client that no environment builds.

- Rollback: `CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE` (`sdkconfig.defaults`) makes the bootloader fall back to the old image when a new one resets before `fwu::markValid()`, which both devices call after 20 s of running, before a deep sleep and before the restart after a setup commit. After the install the restart waits while the heater runs. The bootloader is not part of an update, so each board needs one USB flash that includes the new bootloader (`pio run -t upload`) before updates are safe.
- Trust: the app downloads the release assets from GitHub. Images are not signed, so whoever can publish a release in the repository can flash the devices.
- The images of a release carry no secrets ([firmware.md](firmware.md), section Release images). An update leaves NVS alone, so the device keeps its keys.

## Bulk transfer

Status: the transfer test is measured on the dummy board (see Measured). The update over BLE (OtaStart, OtaFinish) is built for receiver, sender and dummy and host-tested, not run on a device.

The bulk transfer moves a stream of bytes from the phone to the device over the Bulk characteristic. Test mode measures the write throughput with the real stack. OtaStart and OtaFinish use the same frame and acknowledgement protocol to install a firmware image over BLE (section Firmware update over BLE below). Receiver and sender run the same code (`lib/common/bulk_task.cpp`). Data frames and notifications on the Bulk characteristic are plain, not sealed: the content is public, and the integrity of an update comes from its SHA-256. Only the connection that opened the transfer may write frames, and only while the transfer is open.

Op `0x38` on the sealed Command characteristic, `[0x38][cmdId][sub u8][args]`, normal connection only:

| Sub | Name | Args | Answer |
| --- | --- | --- | --- |
| 0 | Abort | none | closes the transfer, DONE + Ok. From a connection that does not own the open transfer it changes nothing and answers FAILED + Busy |
| 1 | Test | `[mode u8][total u32 LE][window u16 LE]` | QUEUED when ready for frames |
| 2 | OtaStart | `[role u8][flags u8][wireSize u32 LE][imageSize u32 LE][sha256 32 bytes][window u16 LE]` | QUEUED when ready for frames, see Firmware update over BLE |
| 3 | OtaFinish | none | QUEUED, then DONE + Ok when the image is installed. Only after the transfer's DONE notification, from the owning connection |

- Mode 0 sink counts the bytes, runs the CRC and discards them. Mode 1 flash writes them into the inactive OTA slot with `esp_ota_begin(OTA_WITH_SEQUENTIAL_WRITES)` and `esp_ota_write` in 4 KB sectors, never sets the slot as boot partition and ends with `esp_ota_abort`. `esp_ota_write` checks the first byte of an app image, so in mode 1 the first byte of the content must be `0xE9`, otherwise the transfer fails with Unsupported at the first sector. Mode 1 needs `total` not above the slot size.
- `window` is the number of bytes the client may have in flight beyond the last ACK (up to 65535).
- Result stages as for other ops: QUEUED (ready), DONE + Ok after `total` bytes arrived in order, FAILED + Busy (heater runs, setup window, or another transfer is open or still closing), Unsupported (bad mode, `total` or `window` 0, `total` above the slot size, a setup connection, mode 1 first byte not `0xE9`), LowMemory (ring or sector buffer not available, less than 24 KB heap would stay free, or a flash write failed), Timeout (10 s without an accepted in-order frame, counted from the Test; duplicate and gap frames do not restart the clock, or 5 s after the last byte without DONE reaching the client, for example because it is not subscribed to Bulk). Mode 1 also ends FAILED + Busy as soon as the heater, the climate controller or a setup window becomes active during the transfer.

Data frame (write without response on Bulk): `[offset u32 LE][payload]`. The device accepts a frame only when `offset` equals the number of bytes received in order; a longer last frame is cut at `total`. A frame is at most 512 bytes (the ATT value limit of the stack), so the payload is at most `min(MTU - 3, 512) - 4`.

Notifications on Bulk, first byte is the type, little endian:

| Type | Layout | Sent |
| --- | --- | --- |
| 1 ACK | `[1][offset u32][crc32 u32]` | when at least `window / 2` bytes were accepted since the last ACK, and at the end. `offset` = bytes received in order, `crc32` = running CRC-32 (IEEE, `java.util.zip.CRC32`) over all of them |
| 2 NAK | `[2][expected u32]` | on a gap or a duplicate, at most one per 100 ms; the client resumes from `expected` |
| 3 DONE | `[3][bytes u32][rxMs u32][flashMs u32]` | after the last byte, once the final sector is written. `rxMs` is the time from the first to the last frame on the device, `flashMs` the time spent inside `esp_ota_write` (0 in mode 0) |

Device rules:

- The NimBLE host callback only copies the frame into a single-producer ring (`wh::bulk::Ring`, `lib/webasto_core/bulk_rx.h`); it never notifies, does no CRC and no flash access. The task `bulkTask` (core 1, priority 2, stack 4096, 8192 for an update) takes frames out, checks the offset, runs the CRC, buffers 4 KB sectors and writes them (mode 1, update), and queues ACK, NAK and DONE for `bleTask`, which sends them (`BleServer::serviceBulk`, the only caller of notify). While a transfer is open `bleTask` runs every 10 ms instead of 100 ms, so ACKs do not wait for the slow tick. A notification the stack could not take is retried on the next tick.
- Memory, taken at Test and given back at the end: the ring of `window + window / 4 + 1024` bytes (21.5 KB for a window of 16 KB; a frame that finds no room is dropped, the client sees a gap and gets a NAK), 4 KB of sector buffer in mode 1 and the 4 KB task stack. The mbuf pool `CONFIG_BT_NIMBLE_MSYS_1_BLOCK_COUNT` is 40 blocks of 256 bytes (default 12, about 7 KB more RAM, permanent).
- The connection asks for data length 251 at connect. At Test it asks for the Bulk set (7.5 to 15 ms interval, latency 0, 5 s supervision timeout, [Connection parameters](#connection-parameters)), and logs `[bulk] mtu=<n> interval=<units of 1.25 ms> latency=<n> timeout=<ms> txoctets=<n>` (serial only). The parameter update takes a few connection events, so this line shows the values from before it. A second line, `[bulk] end mtu=...` with the same fields, comes at the end of the transfer and shows what the link had by then. The stack cannot read back the data length, so `txoctets` is the requested 251. Two more lines, at start and at end, give mode, size, window and heap, then bytes, `rxMs`, `flashMs` and dropped frames.
- Both roles run `bleTask` on the 10 ms tick while a transfer is open. A transfer and the WLAN update client (not built) exclude each other through `lib/common/transfer_guard.h`, because both want the inactive OTA slot.
- A connected client keeps the receiver out of Sleep ([power](power.md)). The transfer ends silently when the link drops or the stack stops. When a transfer closes (end, abort, link not authenticated any more) the connection gets the Normal set back: 30 to 50 ms interval, latency 0, 4 s supervision timeout. It does not go to the idle set at once; the 15 s idle count starts at the end.
- Mode 1 overwrites the inactive OTA slot, which then holds no valid image until the next update.
- The sender answers Test too (mode 0 and 1), so the throughput can be measured on both boards.
- Measured (2026-12-16, one phone against `receiver_dummy`, 262144 bytes, adb matrices `quick` and `tune`): 50 to 66 kB/s with no NAK and a matching CRC in every run. Android negotiates ATT MTU 517 whatever the app requests (247 or 512), so the MTU rows do not differ. A window of 4096 bytes gives 50 to 59 kB/s, 8192 to 32768 bytes give 60 to 66 kB/s, priority high or balanced makes no difference. Frames of 240 bytes were as fast as 505 bytes. Mode 1 (flash into the slot) is as fast as the sink: the 4 KB sector writes overlap with reception and only the last flush shows, `flashMs` about 1.1 s per 256 KB. A 1.63 MB image takes about 26 s at 63 kB/s. Not measured: a real receiver or sender, a second phone, the car environment, a requested MTU of 23.

### Firmware update over BLE

`OtaStart` and `OtaFinish` install a release image from the phone, on the receiver and on the sender. The phone downloads `receiver.bin` or `sender.bin` and `SHA256SUMS` from the GitHub release, checks the SHA-256, compresses the image itself to a zlib stream (level 9) and streams that. The device only inflates; it never sees the release files. Both devices need no WLAN for this. There is no resume: a cut link aborts the update, the running image is untouched and the client starts over (about 15 s for the compressed image at 63 kB/s).

OtaStart arguments: `role` 1 receiver, 2 sender (a device refuses the other role with FAILED + Unsupported); `flags` bit 0 means the stream is zlib (RFC 1950, 32 KB window), otherwise raw, all other bits must be 0; `wireSize` the bytes the client sends in the data frames (the compressed size with bit 0, otherwise equal to `imageSize`); `imageSize` the size of the decompressed image; `sha256` of the decompressed image (the value in `SHA256SUMS` for `receiver.bin` or `sender.bin`); `window` as in Test. Parsing and checks: `wh::ota::parseStart` (`lib/webasto_core/ota_xfer.h`).

Answers to OtaStart: QUEUED when ready; FAILED + Busy (heater or climate controller active, setup window, or another transfer is open or still closing), Unsupported (wrong role, bad flags, a size or the window 0, `imageSize` above the slot size, a setup connection), LowMemory (ring, sector buffer, inflate state or dictionary not available, or less than 24 KB plus the task stack would stay free).

Data phase, as in Test with `total = wireSize`: the DONE notification comes after the last wire byte arrived and every decompressed byte was written to flash (`flashMs` is the time inside `esp_ota_write`). When it went out, the OtaStart command also gets DONE + Ok, and the transfer stays open for OtaFinish.

Pipeline in `bulkTask`: ring, then for zlib the ROM function `tinfl_decompress` (ESP32 mask ROM, `miniz.h` of `esp_rom`, no malloc: the state and a 32 KB dictionary used as circular output buffer belong to the caller; `wh::ota::Inflater`), then a running SHA-256 over the decompressed bytes (PSA, `psa_hash_*`), a 4 KB sector buffer and `esp_ota_write` into the inactive slot opened with `OTA_WITH_SEQUENTIAL_WRITES`. The decompressed size must equal `imageSize` exactly and the stream must end with its zlib trailer exactly at the last wire byte. A zlib error, a size mismatch, output above `imageSize`, bytes after the end of the stream or a first image byte that is not `0xE9` end the update FAILED + Unsupported, and the reason is logged as `[ota] ...`. A flash write error ends it FAILED + LowMemory.

OtaFinish (only after the DONE notification, from the connection that owns the transfer; otherwise FAILED + Busy while data is still coming, Busy from another connection, Unsupported when no update is open): `bulkTask` compares the SHA-256 with the one of OtaStart (mismatch: `esp_ota_abort`, FAILED + Unsupported, log `[ota] hash mismatch`), runs `esp_ota_end` (image validation, reads the whole slot, about a second), compares the build name of the new image with the running one (role check, below), re-checks that the update was not aborted and that no heater or setup window became active, runs `esp_ota_set_boot_partition`, then answers DONE + Ok and restarts 2 s later. The restart waits while the heater or a setup window is active. On any failure the running slot is untouched. Rollback applies as in section Firmware update (`fwu::markValid()` after 20 s of running).

Role check: the role byte of OtaStart only says what the client intends. The image itself is checked after `esp_ota_end` through `esp_ota_get_partition_description`: the `project_name` of its app descriptor must equal the one of the running image (`wh::ota::sameBuild`). `CMakeLists.txt` sets it per environment: `webasto_receiver` (`receiver`, `receiver_dummy`), `webasto_receiver_wbus` (`receiver_wbus`) and `webasto_sender` (`sender`). There is one image per board, and a device that runs the former WiFi firmware carries the same name, so it accepts this image over BLE ([firmware.md](firmware.md), section Build without WiFi). A sender image on a receiver, a receiver image on a sender and a CAN receiver image on a W-BUS receiver end FAILED + Unsupported with the log line `[ota] role mismatch: running=... image=...`, and the boot partition stays. A device flashed with a build from before the names differed carries `webasto_receiver` whatever its role, so it accepts only a `webasto_receiver` image and needs one cable flash.

Abort and timeouts: Abort (sub 0), a dropped link, or a link that is not authenticated any more ends the update with `esp_ota_abort`. Until `esp_ota_set_boot_partition` has run, an abort, a dropped link or an active heater or setup window also stops the commit, even when it arrives during `esp_ota_end`: the boot partition is not set, the update ends FAILED + Busy (nothing is sent after an abort) and the running slot stays the boot slot. After `esp_ota_set_boot_partition` the restart is certain. The Test timeouts apply to the data phase (10 s without an in-order frame, 5 s for DONE to reach the client). If OtaFinish does not arrive within 60 s after DONE, the update ends FAILED + Timeout. The heater, the climate controller or a setup window becoming active at any time before OtaFinish ends it FAILED + Busy.

Measured (2026-12-17, `receiver_dummy`, release image 1,641,536 bytes, zlib 1,038,517 bytes): the whole update streams in 17 s at 59 to 60 kB/s (window 8192, frames of 240 bytes), the heap after the allocations is 38.6 KB with a largest block of 34.8 KB, the update task keeps 6.2 KB of its 8 KB stack free. A window of 16384 failed with LowMemory on this board (28 KB left, 32 KB needed). OtaFinish verifies, switches the boot partition and the board restarts into the other slot, `[fwu] image marked valid` follows after 20 s. A cancel at 50 % ends the transfer with no restart, a wrong SHA-256 ends with FAILED + Unsupported (`[ota] hash mismatch`) and no restart, and a reset in the middle of a transfer boots the old slot, after which a full update works. Not run: a real receiver or sender, the app with a GitHub release, a power loss during the final flash write, the heater running.

Memory, only while an update runs: the ring (11.3 KB for the window of 8192 the app uses; 16384 needs 21.5 KB), the 4 KB sector buffer, the inflate state (about 11 KB) with its 32 KB dictionary, and the 8 KB task stack. The ring, sector buffer and dictionary are freed when DONE went out, so the wait for OtaFinish holds the flash handle only. The start line `[bulk] start ... heap=<free> block=<largest block>` shows the heap at that moment; the end line `[bulk] end ... stackFree=<bytes>` shows the unused part of the 8 KB task stack.

Authenticity: the SHA-256 in OtaStart protects against a damaged transfer and against a wrong file, not against a hostile one. The images are not signed ([Firmware update](#firmware-update): Trust).

Host tests: `test/test_ota_xfer` (arguments, role and flag checks, phase, sector pipe, inflate driver with a fake step: partial input, more output, dictionary wrap, errors; the driver with the real `tinfl_decompress` of miniz (`test/test_ota_xfer/tinfl`, a vendored extract, not the ROM binary) on a Python `zlib.compress(level 9)` stream in 236 byte chunks, including damaged streams; the build name check), `test/test_bulk_rx` (frames, ACK, ring).

## Threading

NimBLE callbacks never notify and never do crypto. They claim or free a connection slot (atomic handle) and copy every incoming write (Auth, Command) and subscribe event into one single-producer ring of 8 entries (the Bulk data frames go straight into their own ring, see Bulk transfer); a full ring drops the write and the client times out. `service()` in `bleTask` (core 0, priority 2, 100 ms tick, 8192 byte stack) is the only caller of NimBLE notify. It owns all session state: it picks up connects and disconnects, runs the handshake, opens commands, seals and notifies, applies the 5 s auth timeout and sends the connection parameter requests. `CONFIG_BT_NIMBLE_MAX_CONNECTIONS` is 2; `BleServer` has 3 session slots. Advertising restarts after a connect while a connection is free, and after every disconnect.

## Device names and connecting

Each unit advertises a name from the last two bytes of its Bluetooth MAC (`lib/webasto_core/ble_name.h`): `Webasto-RX-XXXX` for the receiver and `Webasto-TX-XXXX` for the sender, XXXX in uppercase hex. The name is printed once in the serial log at start (`[setup] BLE name: ...`).

The app is associated with each unit once through the Companion Device Manager. "Receiver zuordnen" and "Sender zuordnen" in Einstellungen, Gerät open the system chooser, filtered on the service UUID, so it lists receiver and sender; pick `Webasto-RX-XXXX` for the receiver and `Webasto-TX-XXXX` for the sender. The receiver advertises only in Active state, so switch the ignition on first. After the ignition goes off it advertises the short burst again for 60 s while it stays Active for 90 s, so a phone that was not connected can wake the app and connect ([power](power.md), BLE in Sleep). After the association the app connects without a chooser, whichever unit is selected at the top of Einstellungen.

Auto-connect behavior:

- After a failed connect or a link drop the app retries with back-off 1, 2, 4, 8 and then 15 s, up to 8 attempts. "Erneut verbinden" connects at once.
- A wrong passphrase or an incompatible firmware stops the retries.
- The link closes when neither the open screen nor a visit needs it.

## Sender over BLE

`-D ENABLE_BLE=1` is set in `[env:sender]` and `[env:receiver]`; remove it to build without BLE. The sender uses the same GATT profile with role 1 and transport 2 (none) in Info. It has no heater transport and relays over LoRa. Authentication works as on the receiver with the same key K. Associate it as the sender (`Webasto-TX-XXXX`).

- Status: the last status the sender received over LoRa, with the sender's own RSSI and SNR and the age of that status in the link-age byte. Before the first LoRa status all values are unknown, the stale flag is set and the link age is 255. The stale flag is also set when the status is older than 3 receiver status intervals (30 s, `SENDER_STATUS_INTERVAL_MS` 10000). Vehicle and body blocks other than b4 come only from the receiver and are unknown on the sender.
- Commands: Heat becomes LoRa `Start` (with the sender's last run time), Stop `Stop`, ClimateSet `ClimateSet` (10..24 degC, 10..480 min), ClimateOff `ClimateOff`, Query `QueryWake` (the receiver wakes the vehicle bus and sends fresh values). Each goes over LoRa with the existing retry and ACK job. Result stages: queued, sent, acked, then done or failed (NotAdopted, Unsupported, NoBus and Timeout come from the receiver or the job timeout). While a job runs further commands get Busy. Commands without a LoRa equivalent (HistoryGet) get Unsupported; TxPower sets the sender's own radio.
- Update over BLE: the sender takes OtaStart with role 2 and OtaFinish like the receiver (section Bulk transfer). A running command job or range test counts as heater active (Busy). A connected client keeps the sender out of deep sleep.
- `bleTask` shares data with the main loop only through a snapshot buffer and two queues (`src/sender/sender_ble.h`), so LoRa timing is unaffected. BLE activity counts as user activity for the keep-alive. Host logic: `lib/webasto_core/sender_ble_map.h`.

## Android app

`android/protocol` holds the GATT layout, handshake, parsers and setup payloads, `android/logbook` the trip merge, and `android/app` the screens. Build, first start and limits: [android/app/README.md](../android/app/README.md).

The app shows status, history charts (temperatures, power, starter battery and board battery in one chart, solar yield, fuel), a climate dial and the control buttons. Tabs: Übersicht (connection card, heater state with the Heizen and Aus buttons, values, the result of the last command), Klima (target dial, presets, duration of the next session), Verlauf (charts with units, the trip list) and Einstellungen (Gerät, Zugang, Gerät einrichten, Victron, Log, Firmware, Sendeleistung, Anzeige, Daten, App). The solar values appear only with a fresh Victron record. Notes such as "Daten veraltet" stay visible.

Update over Bluetooth: Einstellungen, Firmware, card "Update über Bluetooth" on a connected unit. "Nach Update suchen" reads `releases/latest` of the repository from GitHub (no token) and compares its tag with the firmware of the unit; a build after the tag is not older than the tag. For a newer release and after a confirmation the app downloads `SHA256SUMS` and the `.bin` of the unit's role, checks the SHA-256 and that the first byte is 0xE9, keeps the raw image in the app cache by version and role and compresses it to the zlib stream (a short pause on the phone, not measured). It then sends OtaStart (role 1 receiver, 2 sender, flags 1, window 8192), the data in bulk frames with 236 bytes payload at high priority, and OtaFinish, and waits up to 90 s for the unit to reconnect with the new version. The card shows progress and a Cancel button that sends Abort; the button goes away once OtaFinish is sent. The button is off while the heater runs or the climate controller is on, and the app holds the link and keeps the screen on for the whole run. A lost link ends the run, the next try starts over. Run on the dummy board (2026-12-17, adb driver `otatest`): see the measured line in Bulk transfer.

Themes: Hell, Dunkel and Nachtlicht (dim amber without white, to keep eyes dark-adapted at night); System follows the phone for Hell and Dunkel. The language follows the phone (German or English) unless Einstellungen, Anzeige sets one.

Demo mode works without a device: the toggle under Einstellungen, Daten. Scenarios: Standard, Heizt, Lüftet, Fehler, Kein Innensensor, Daten veraltet, Sender, Zuheizer des Fahrzeugs. All values are sample data.

First connection: enter the passphrase once under Einstellungen, Zugang, set up the unit with it ([Provisioning](#provisioning)), then allow the permissions and associate the unit under Gerät. There is no Android pairing dialog. A phone that was once paired with a code can remove the old pairing in the Android Bluetooth settings. The phone keeps only K and the LoRa key.

## Compatibility

The Info characteristic holds the profile version. The app requires `02` and the Auth characteristic, otherwise it reports "Firmware inkompatibel" and stops retrying. An app built for version 1 rejects new firmware in the same way. Update phone and both devices together.

## Verification

The reference vector is checked in `android/protocol` (`CryptoTest.kt`) and in `mcp-serial-debug/tests/test_ble_logic.py` (values from Python `hashlib`). Passphrase `correct horse battery`, cn = 01..10, sn = a0..af:

| Value | Hex |
| --- | --- |
| K | `3e77ea5eed999cfda9a8ac73ed2c99903430a1e21042c1f4e67f34fae8fa3897` |
| server MAC | `f6a9ef0cb73debf78dabb721c0835a1c` |
| client MAC | `6a4ac6785d5f3db899ef3a94f42a17c9` |
| SK | `b56d4be6e014f52587193d7cc8dd89c4` |
| command `01 07`, counter 1 | `01000000dcb9380023ee0b32df63ba7c6190dceeac9d` |

Host tests for the firmware logic: `test/test_ble_session`, `test_ble_cmd`, `test_ble_name`, `test_sender_ble_map`, `test_bulk_rx`, `test_ota_xfer`, `test_conn_idle` (run with `tools/run_native_tests.sh`).

Open items: see [ideas](ideas.md).
