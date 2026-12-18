# Receiver power: states and measurements

The receiver runs on the vehicle's board battery or on its own cell, so idle current matters. It uses automatic light sleep on an ESP-IDF build (Arduino as an IDF component). There is no deep sleep. The firmware has no WiFi (see "Build without WiFi"), BLE and the OLED are off in Sleep, and LoRa listens continuously in Active and Passive but only scans in Sleep (CAD, see "LoRa scan in Sleep"). Logic is in `lib/webasto_core/power_policy.h` (native tests in `test/test_power_policy/`), applied by `src/receiver/power_task.cpp`. Both exist only in the receiver (`[env:receiver]`).

## Power states

What runs in each state:

| | Sleep | Passive | Active |
| --- | --- | --- | --- |
| CPU | automatic light sleep whenever all tasks wait and no driver holds a PM lock; frequency between 26 MHz (the crystal) and `RX_CPU_MAX_MHZ` (160) | awake (CAN driver installed, tasks at normal periods; measured 87 mA at 240 MHz) | `RX_CPU_MAX_MHZ` (160), no light sleep (BLE, see "BLE in Sleep"); between BLE events the clock drops while the BT controller is in modem sleep (`RX_BLE_MODEM_SLEEP`), otherwise it stays at the maximum (measured mean CPU 240.0 MHz with the former maximum of 240 and no modem sleep) |
| LoRa SX1276 | CAD scan once per 500 ms with the radio in sleep mode in between (`RX_LORA_CAD`, default 1); a hit switches to continuous RX and DIO0 wakes the CPU. With `RX_LORA_CAD=0`: continuous RX | continuous RX for `RX_LORA_CAD_ACTIVE_MS` (2 min) after the last sender packet, then the CAD scan as in Sleep | as in Passive |
| BLE | off (`NimBLEDevice::deinit`) | off | on, advertising every 1.0 s (receiver: 0.1 s for the first 60 s or until a connection, and again for 60 s after the ignition went off with no client connected), see [ble.md](ble.md) |
| WiFi and MQTT | not built, the radio is never started (see "Build without WiFi") | same | same |
| CAN (TWAI) | driver uninstalled, TX (GPIO32) held recessive, Rs high (standby, see "Rs pin wiring") | listen-only | listen-only while the bus is awake, parked (driver uninstalled) after 3 s of silence, normal mode only while sending; see "CAN parked while the bus sleeps" |
| Task periods | at least 500 ms each (`kSleepFloorMs`, `rt::setLoopFloorMs`), canTask 100 ms while suspended | normal (10 to 100 ms) | normal |
| OLED | off | off | on until `RX_OLED_IDLE_MS` without input, dimmed after `RX_OLED_DIM_MS`, see "OLED rule" |

Transitions. The firmware has no passive windows (`PowerParams::passiveWindows` false, see "Build without WiFi"): the rows of the timer, the MQTT wait, Listen and Publish never run, and a CAN RX wake is a peek. The logic stays in `power_policy.h` with its tests.

| From | Trigger | To | Notes |
| --- | --- | --- | --- |
| Boot | power on | Active | boot counts as activity; first passive window one `passiveIntervalMs` after boot |
| Active | no activity for `activeIdleMs` | Sleep | activity is a LoRa command, any button press or open menu, a routed command (BLE, LoRa, menu), a climate wake or a BLE connection; Heating, RunOn, Ventilating, a pending heater request and `vehicleOn` (trip logger: ignition on, engine running or not, from fresh 0x575 frames) hold Active. After `vehicleOn` drops with no BLE client connected, the receiver restarts the advertising burst and sleeps `vehicleOffBurstHoldMs` (90 s) later instead of after `activeIdleMs`; a build without BLE starts no burst and waits `vehicleOffHoldMs` (30 s). A connected BLE client counts as activity while it is connected and holds Active itself, but it does not end the short wait: after the client left, Active ends `vehicleOffHoldMs` (30 s, the burst is over) after the disconnect, if the ignition was on in this Active period and no other activity came. Other activity (button, LoRa, MQTT, heater) ends the short wait and `activeIdleMs` counts from it. A boot without ignition, and a Sleep wake by button or LoRa without ignition, sleep `activeIdleMs` (10 min) after the client left or the last activity. The serial `sleep` skips both |
| Sleep or Passive | LoRa packet from the sender, button, routed command, climate wake | Active | DIO0 high or GPIO0 low wakes the CPU |
| Sleep | timer: next passive time reached | Passive | `esp_sleep_enable_timer_wakeup` to that time |
| Sleep | CAN RX goes dominant inside the hold-off | Passive (peek) | only a look at the bus for `peekMs` (1.5 s), no WiFi and no publish. `vehicleOn` seen: Active; else Sleep, the next peek waits 10 s, doubling up to 60 s. The level wake is armed again when the peek is due |
| Sleep | CAN RX (GPIO33) goes dominant | Passive, without own wake frame | another unit woke the bus; ignored for `canWakeHoldoffMs` after a window; enabled by `RX_SLEEP_CAN_WAKE` (default 1) |
| Passive | no MQTT connection within `wifiWaitMs` | Sleep | bus is not woken, next try after `wifiRetryDelayMs()`, failure counter incremented |
| Passive | MQTT up | Listen | one wake frame (skipped after a CAN RX wake), listen for `listenMs` |
| Passive (Listen) | `listenMs` passed | Publish | forced state publish |
| Passive (Publish) | publish done | Sleep | next window after `passiveIntervalMs`, failure counter cleared |
| Passive (Publish) | no publish within `publishWaitMs` | Sleep | counted as failure, back-off |

Timeouts and intervals:

| Name | Default | Build flag | Where | Meaning |
| --- | --- | --- | --- | --- |
| `activeIdleMs` | 10 min | `RX_ACTIVE_IDLE_MS` | `PowerParams` | Active without activity, then Sleep |
| `vehicleOffBurstHoldMs` | 90 s (`kVehicleOffBurstHoldMs`) | `RX_VEHICLE_OFF_HOLD_MS` | `PowerParams` | Active after the last `vehicleOn` when the ignition went off with no client connected and the advertising burst started, then Sleep (replaces `activeIdleMs` once). Covers the wake latency of the phone |
| `vehicleOffHoldMs` | 30 s | `RX_VEHICLE_OFF_HOLD_MS` | `PowerParams` | the same wait when no burst started (`ignitionOffBurst` false, build without BLE). `RX_VEHICLE_OFF_HOLD_MS` sets both waits |
| `passiveIntervalMs` | 12 h | `RX_PASSIVE_INTERVAL_MS` | `PowerParams` | timer between passive windows |
| `wifiWaitMs` | 30 s | | `PowerParams` | Passive: wait for MQTT |
| `listenMs` | 6 s | | `PowerParams` | Passive: listen after the wake frame |
| `publishWaitMs` | 10 s | | `PowerParams` | Passive: wait for the publish |
| `wifiRetryDelayMs()` | 10, 20, 40, 80 min and so on, at most 12 h | | `power_policy.h` | delay after consecutive failed windows |
| `canWakeHoldoffMs` | 10 min | | `PowerParams` | CAN RX wake ignored after a window |
| `RX_LORA_CAD_ACTIVE_MS` | 2 min | `RX_LORA_CAD_ACTIVE_MS` | `project_config.h` | outside Sleep: continuous RX this long after the last valid sender packet (or none since boot), then CAD scans; 0 = continuous RX outside Sleep. See "LoRa scan in Sleep" |
| `kSleepFloorMs` | 500 ms | `RX_SLEEP_FLOOR_MS` | `project_config.h` | minimum task period in Sleep, also the CAD scan period |
| `RX_OLED_IDLE_MS` | 10 min | | `power_task.cpp` | OLED timeout inside Active |
| `RX_OLED_DIM_MS` | 60 s | | `power_task.cpp` | no activity for this long: contrast drops to `RX_OLED_DIM_CONTRAST`; 0 = never. No dimming while the heater reports an error |
| `RX_OLED_CONTRAST`, `RX_OLED_DIM_CONTRAST` | 0xCF, 32 | | `ui_task.cpp` | panel contrast 0..255 (command 0x81), normal and dimmed; the segment current rises with it, not linearly (SSD1306 datasheet table 12-1: 100 uA at 0xFF, 69 uA at 0xAF, 25 uA at 0x3F; not measured on the board) |
| `RX_OLED_PRECHARGE`, `RX_OLED_VCOMH` | 0x22, 0x20 | | `ui_task.cpp` | pre-charge period (0xD9) and VCOMH level (0xDB), the SSD1306 reset values; u8g2 starts with 0xF1 and 0x40 |
| `RX_OLED_CLOCK` | 0x81 | | `ui_task.cpp` | display clock (0xD5): divide ratio 2, about 54 Hz frame rate (Fosc / (D x K x 64), K = 54 with pre-charge 0x22); 0x80 gives about 107 Hz. Fewer row charges per second, current share not measured. If the panel flickers, build with 0x80 |
| `OLED_CHARGE_PUMP_ON` | 0x14 | | `oled_ui.cpp` | charge pump value when the display is on; 0x15 selects 6.0 V on an SSD1315 panel (test only, the panel type is not known) |
| `RX_CPU_MAX_MHZ` | 160 MHz | `RX_CPU_MAX_MHZ` | `power_task.cpp` | highest CPU clock of the power manager (`pm.max_freq_mhz`); 80, 160 or 240. The sender has no power manager and runs at the `sdkconfig.defaults` clock, also 160 MHz. BLE holds the maximum except while the BT controller is in modem sleep (`RX_BLE_MODEM_SLEEP`), so it is the Active clock. APB stays 80 MHz, so SPI, I2C and CAN timing do not change. Expected saving 10 to 20 mA against 240 MHz (datasheet, not measured); PBKDF2 at BLE start takes about 1.5 times as long |
| `RX_BLE_MODEM_SLEEP` | 1 | | `ble_task.cpp` | BT controller modem sleep (ORIG, main crystal) outside the advertising burst, outside a bulk transfer and from `kModemSleepHoldMs` (30 s) after a connect or disconnect (`lib/webasto_core/modem_sleep.h`); 0 = never. See "BLE in Sleep" |
| `LORA_SENDER_ACTIVE_MS` | 30 min | | `project_config.h` | LoRa status replies only this long after the last sender packet |
| `CAN_WAKE_INTERVAL_MS` | 60 s | | `project_config.h` | wake frames while heating |
| `kAuthTimeoutMs` | 5 s | | `ble_session.h` | unauthenticated BLE link dropped |

`passiveIntervalMs`, `wifiWaitMs`, `listenMs`, `publishWaitMs` and `wifiRetryDelayMs()` belong to the passive windows, which the firmware does not run.

With the ignition on and no time limit, a key left in the "on" position keeps the receiver Active (about 140 mA) until the key is turned.

`platformio.ini` sets no bench values. To skip the waiting on the bench, type `sleep` on the receiver console (Active to Sleep at once), or build with `-D RX_ACTIVE_IDLE_MS=60000`. `-D RX_POWER_STATS=1` prints sleep statistics every 10 s and keeps the CPU awake, so leave it off when measuring current.

### Bus wake frames

`CanMonitor::wantWake` sends a wake frame only while the heater is Heating or RunOn, the bus has been silent for more than 2 s (`kWakeBusAsleepMs`), the last wake is older than `CAN_WAKE_INTERVAL_MS`, and the roof unit's panel byte was seen within the last 40 min (`kPanelMaxAgeMs`) with a nonzero mode. In idle the receiver sends nothing on the bus. A wake without a mode change keeps the bus awake for about 5 s, see [webasto.md](can/webasto.md).

### LoRa status replies

The receiver sends LoRa status packets also in Sleep, but only inside the 30 min window after the last valid sender packet (`LORA_SENDER_ACTIVE_MS`, `lib/webasto_core/send_policy.h`): every 120 s idle, 30 s in climate mode, 15 s while heating, plus events at most every 5 s and an immediate reply to a command or query. Packet format: [protocol.md](protocol.md).

### Climate mode

An active climate session does not hold Active (`heaterBusy()` in `power_task.cpp` leaves out `climateActive`). ctrlTask keeps running in Sleep at the 500 ms floor, the DS18B20 is read every 5 s and the controller runs on each pass.

The controller starts the heater only with a trusted phase (`phaseTrusted`: a 0x3E5 status younger than 3 s). With the bus asleep that is never true. When the interior is too cold, nothing blocks and the phase is unknown or assumed, the controller sets `ClimateOutput::requestBusWake`. ctrlTask submits one heater `Wake` request (source Climate, result ignored by the router) and increments `Ctx::climateWakeCount`. powerTask treats that like a command: the receiver goes to Active, the next passes see a fresh 0x3E5 and start the heater. The wake is repeated no sooner than `busWakeRetryMs` (15 min, longer than `activeIdleMs` so a failed wake does not pin Active), at once if the heater mailbox was busy. Tests are in `test/test_climate`.

Status: this code is in the tree. The receiver firmware that was flashed and measured predates it, and there a climate session holds Active for its whole duration. Not verified, needs the car: that a Heat request on a sleeping bus works after the receiver's own Wake (`HeaterCan::startPending` makes the request wait up to 3 s for the wake), and the real current over a night.

### LoRa scan in Sleep

Status: flashed on the bench (2026-12-02), a sender query in Sleep gets one answer with one transmission. Not yet measured: sensitivity at range and a false hit rate over hours.

- In Sleep, `loraTask` runs `LoRaLink::cadService()` once per pass. The pass period is the sleep floor (`RX_SLEEP_FLOOR_MS`, 500 ms). A scan puts the SX1276 into standby, unmaps DIO0, clears the IRQ flags, starts CAD and polls the flags until CadDone. No hit: radio sleep mode. Hit (CadDetected): `LoRa.receive()` and a hold until the packet arrives or the longest command, with the long preamble, plus 500 ms has passed. During the hold `send()` and `setTxPowerDbm()` return false. A hold without a packet counts as a false hit.
- Outside Sleep the same scan runs once the sender has been quiet for `RX_LORA_CAD_ACTIVE_MS` (2 min after `lastSenderRequestMs`, or no sender packet since boot): powerTask sets `loraCad`. A packet caught by a scan sets `lastSenderRequestMs`, and the radio stays in continuous RX for the next 2 min, so the follow-up commands and retries of a session see no scan latency. loraTask runs every 10 ms there, so `cadService()` starts a scan only when the last one began at least 90 % of `RX_SLEEP_FLOOR_MS` (450 ms) ago; in Sleep each 500 ms pass still scans. Every sender packet (Command and Ping, the only types the sender sends) carries the long preamble, because the sender's preamble register always holds `lora::kCommandPreambleSyms`. Expected: about 9 mA less in Active between sessions (datasheet estimate, radio RX 11 mA), about 0.25 s more latency on the first packet of a session. Not measured.
- DIO0 stays unmapped during the scan. Mapped to CadDone it would trigger the LoRa library's ISR, which clears all IRQ flags and drops CadDetected.
- The sender's Command and Ping carry a longer preamble, `lora::wakePreambleSyms` (`lib/webasto_core/lora_airtime.h`): the scan period in symbols, plus 3 for the scan, 6 for the lock and 4 of margin. At SF12 and BW125 that is 16 + 13 = 29 symbols, 0.95 s. The receiver's Status and Pong keep 8 symbols, because the sender listens continuously while it is awake.
- Cost on air: a command takes 2.01 s instead of 1.32 s, the retry interval is 4.37 s instead of 3.68 s, see [radio.md](radio.md).
- Sender and receiver need the same `RX_LORA_CAD` and must be flashed together. A sender with the 8-symbol preamble is mostly missed in Sleep.
- The receiver's preamble register holds the same long value (`LoRaLink::begin()`). The register serves TX and RX, and a receiver whose register is shorter than the sender's preamble does not lock: with the register at 8, the receiver took 12 symbols but not 16 or 29, and logged nothing. The receiver sets 8 only while it sends its own packets (`send()`) and restores the long value in `restoreRx()`.
- The log prints `[lora] CAD scans=.. hits=.. false=.. timeouts=..` at most once per minute while scans run.
- Expected saving, an estimate from datasheet values: the radio drops from about 11 mA in continuous RX to about 1 mA, so Sleep goes from 20 mA to about 10 mA at about 0.5 s more latency on average. To measure it, build with and without `-D RX_LORA_CAD=0`, see [ideas.md](ideas.md).
- Measured on the bench (sender next to the receiver, RSSI -50 dBm): a query sent to the sleeping receiver was answered after 4.3 s from job start to status, one transmission, against 3.65 s in Active. The log after the first wake read `[lora] CAD scans=13 hits=1 false=0 timeouts=0`, so CAD op mode 0x07 and the DIO0 mapping 0xC0 work. A range test of 5 pings at the same distance returned 5 pongs, with the receiver in Active. CAD sensitivity compared with continuous RX at range is unknown.
- Sleep current, mean over 40 s, CP2102 not enumerated, with the former WiFi firmware connected at about -90 dBm: 35.6 and 32.9 mA with CAD (medians 15.7 and 11.6 mA), 67.8 and 66.6 mA with `-D RX_LORA_CAD=0` (medians 63.3 and 60.5 mA). The difference of about 32 mA is larger than the 10 mA estimate and the continuous RX value is higher than the 41 mA Sleep in the table above, so treat the difference as unconfirmed until it is repeated. Recordings: `~/h6022-recordings/2026-12-02-cad/`.

## Wake sources

| Source | Pin or mechanism | How |
| --- | --- | --- |
| LoRa packet | DIO0, GPIO26 (RTC capable) | in Sleep only after a CAD hit has put the radio into RX; high-level GPIO wake; GPIO wake is level only, and the LoRa ISR clears the SX1276 IRQ flags, which drops DIO0, so the level does not repeat |
| Button | GPIO0 | low-level GPIO wake; the pin ISR counts the press and disables itself, powerTask re-arms it after release; any press wakes to Active |
| Timer | `esp_sleep_enable_timer_wakeup` | the 12 h timer; it only moves itself on, there is no passive window |
| CAN RX | GPIO33 (RTC capable) | low-level wake, armed only in Sleep and outside the hold-off; assumes RX stays quiet while the bus sleeps, unconfirmed in the car; `-D RX_SLEEP_CAN_WAKE=0` disables it |

The serial console does not work in Sleep: the PM lowers the APB clock, so the baud rate is wrong, output is garbled and input (`txpower ...`) is lost. Commands work only in Active. The receiver command `sleep` leaves Active at once instead of after `activeIdleMs` (bench shortcut). It is refused while the heater is busy and a button, LoRa or BLE wake overrides it. Wake the receiver with a sender query or the button, because the console is dead afterwards.

Each state change is logged with the wake reason (`lora= button= cmd= ble= canRx= timer=`). Tested: LoRa packet, timer, CAN RX (and MQTT command with the former WiFi firmware). On the bench no transceiver is connected, so GPIO33 floats and every Active to Sleep transition is followed at once by a CAN RX wake with `canRx=1` (a peek in this firmware, a passive window of 7 s at 87 mA in the former one). That does not occur with the transceiver connected. LoRa wake timing: RxDone wakes the CPU, about 0.4 s at 67 to 74 mA, then Active at about 157 mA settling to 143 mA; from packet to Active about 0.5 s. Both steps include about +14 mA of the 10 dBm status reply.

## WiFi connect and recovery

No environment builds this code any more (section Build without WiFi); the section describes `lib/common/wifi_manager.cpp` as it stays in the tree.


Framework: arduino-esp32 4.0.0 on ESP-IDF 6.1.1 (pioarduino platform 61.4.0). Code: `lib/common/wifi_manager.cpp`; pure logic and tests in `lib/webasto_core/wifi_select.h` and `test/test_wifi_select/`. At most 3 networks are known; index 0 is the WPA2-Enterprise (PEAP) network.

Connection behavior:

- `WiFi.status()` is a latched value set from the last disconnect event (`WiFiGeneric.cpp`: reasons 202 and 203 give `WL_CONNECT_FAILED`, 201 gives `WL_NO_SSID_AVAIL`). `WiFi.begin()` does not reset it. An attempt therefore ends only on a disconnect event of that attempt or on the timeout (PEAP 20 s, PSK 12 s). Reason 0 in a log line means no disconnect event has arrived yet.
- `esp_wifi_sta_enterprise_enable()` stays on after a PEAP attempt and makes the driver skip PSK access points in the connect scan ("AKM mismatch", reason 201 although the scan sees the AP). The manager calls `esp_wifi_sta_enterprise_disable()` before every PSK attempt.
- After every failed attempt the manager calls `esp_wifi_disconnect()`, `esp_wifi_sta_enterprise_disable()` and `esp_wifi_stop()`, waits at least 500 ms in a separate state (`kResetSettleMs`, no `delay()`) and until the next attempt is due, then `esp_wifi_start()`. STA_STOP and STA_START reset the latched status to `WL_DISCONNECTED`.
- After every failed attempt and after a scan without a known network the station stays stopped (`esp_wifi_stop()`, radio off) until the next attempt is due. A started station that is not connected keeps its receiver on and blocks light sleep (Espressif: modem sleep needs an association), about 100 mA (datasheet, not measured here).
- `WiFi.mode(WIFI_OFF)` and `WiFi.disconnect(true)` are not used: in this core mode(OFF) calls `esp_wifi_deinit()`, which produced "wifi:timeout when WiFi un-init". `WiFi.persistent(false)` keeps the driver config in RAM, so `WiFi.begin()` does not write SSID and password to NVS each time.

Reason codes ([ESP-IDF 6.1 Wi-Fi guide](https://docs.espressif.com/projects/esp-idf/en/v6.1.1/esp32/api-guides/wifi.html)):

| Code | Name | Meaning with PEAP |
| --- | --- | --- |
| 1 | UNSPECIFIED | generic; the core also maps reason 0 to 1 |
| 2 | AUTH_EXPIRE | no 802.11 auth response (AP busy or out of range) |
| 15 | 4WAY_HANDSHAKE_TIMEOUT | EAP succeeded, but no key handshake (wrong PMK) |
| 23 | 802_1X_AUTH_FAILED | RADIUS rejected the credentials |
| 39 | TIMEOUT | sent by the AP: the EAP exchange timed out (RADIUS slow or unreachable, client not answering, or the AP or RADIUS ignores a blocked client) |
| 201 | NO_AP_FOUND | the target AP was not found in the connect scan |
| 202, 203 | AUTH_FAIL, ASSOC_FAIL | AP refused authentication or association |
| 204 | HANDSHAKE_TIMEOUT | key handshake timeout |
| 205 | CONNECTION_FAIL | ESP-specific, connection failed |

Enterprise controllers exclude a client MAC after repeated 802.1X failures. A Cisco WLC does so after 3 to 4 failures, by default for 60 s (180 s from AireOS 8.5, often configured up to 300 s or longer) ([Cisco](https://www.cisco.com/c/en/us/support/docs/lan-switching/8021x/214466-802-1x-client-exclusion-on-an-aireos-wlc.html)). RADIUS servers may also lock the account after several failed logins. The firmware therefore backs off between attempts.

Back-off per network after consecutive failed attempts, reset on success:

| Network type | Back-off after failure 1, 2, 3, 4, 5 and later |
| --- | --- |
| PEAP | 10 s, 30 s, 60 s, 120 s, 300 s |
| PSK | 5 s, 15 s, 30 s, 60 s (last value repeats) |

While one network is in back-off, another visible one is tried at once.

A scan that sees no known network waits 15 s, 1 min, 5 min, then 10 min (`wsel::emptyScanWaitMs`, last value repeats) with the radio off. A scan that sees a known network resets the count.

### WiFi search

powerTask allows the search (`netTaskSetWifiSearch`, `WiFiManager::setSearchAllowed`) only in Active and in a passive window, not in a peek, and not while `vehicleOn` is set, except during a firmware update. Without permission the manager starts no scan and no connect attempt and keeps the radio off. An attempt that is running finishes, and an existing connection stays. A connection lost in Sleep is therefore restored at the next Active or passive window. When the search is allowed again (wake from Sleep, start of a passive window, ignition off) the next attempt starts at once, unless every network is in its failure back-off, and the empty-scan count starts over. After ignition off the receiver stays Active for `vehicleOffBurstHoldMs` (90 s), which leaves time for the fast path (1.2 s) or one scan and connect. A network that is only reachable while driving (phone hotspot) is not joined while `vehicleOn` is set.

Fast reconnect: the AP that worked last (network index, BSSID, channel) is kept in `RTC_NOINIT` memory (survives `esp_restart`, watchdog, panic and deep sleep, not power-on or an EN-pin reset) and in NVS (namespace `wifi`, key `ap`, written only when it changes). Each copy carries magic, version, CRC-32 and a hash of the SSID; anything else is ignored. On boot the cached AP is tried directly without a scan. If that fails the cache is dropped and the normal scan path follows without a back-off. `WiFi.begin(ssid, WPA2_AUTH_PEAP, ..., channel, bssid)` in this core ignores channel and BSSID, so the manager makes the `esp_wifi_sta_wpa2_ent_*` calls itself and then calls `WiFi.begin(ssid, nullptr, channel, bssid)`. Caching BSSID and channel saves the 2 to 4 s scan. Measured: fast path 1.2 s from `WiFi.begin` to IP on the PEAP network.

WiFi in Sleep: the receiver stays associated because automatic light sleep keeps the WiFi driver's modem sleep running. Manual `esp_light_sleep_start()` drops the association, hence the IDF build with `CONFIG_PM_ENABLE` and tickless idle (the precompiled arduino-esp32 libraries do not enable them). `esp_wifi_set_ps(WIFI_PS_MAX_MODEM)` is set on GOT_IP in `wifi_manager.cpp`. The default `WIFI_PS_MIN_MODEM` wakes for every DTIM beacon (about every 0.1 s). `MAX_MODEM` wakes every third beacon, about every 307 ms (3 x 102.4 ms), for about 6 ms at about 150 mA, which is 0.9 mC per wake and 2 to 3 mA on average. Typical ESP32 figures: about 80 to 145 mA without power save, 15 to 20 mA in modem sleep, 2 to 3 mA with automatic light sleep ([Espressif NimBLE power_save README](https://github.com/espressif/esp-idf/blob/v6.0.1/examples/bluetooth/nimble/power_save/README.md)). MQTT state publishing (on change at most every 10 s, else every 60 s, `lib/common/net_task.cpp`) is unchanged, because with WiFi associated publishing less saves little.

## Build without WiFi

No image starts the WiFi radio: `sender`, `receiver`, `receiver_wbus` and `receiver_dummy` set `-D WEBASTO_NO_WIFI=1` ([firmware.md](firmware.md), section Build without WiFi). The WiFi driver stays uninitialised, so there is no WiFi connect, scan or modem sleep. What the flag does:

- No code calls `esp_wifi_init`, `WiFi.begin` or `WiFi.mode`; `netTask` is not created; there is no SNTP, MQTT or HTTP client. The Arduino `WiFi` and `Network` libraries are not built (`lib_ignore`).
- `sdkconfig.defaults` switches off the WiFi NVS use, the WiFi power-save hook and the software coexistence of WiFi and BT. PM and tickless idle stay on for the light sleep. `CONFIG_ESP_WIFI_ENABLED` is a hidden option that is always on for the ESP32 in IDF 6, so the WiFi component stays in the build and its driver is not linked into the image instead.
- The power state machine runs without passive windows (`PowerParams::passiveWindows` false, set in `power_task.cpp`): a passive window would wait 30 s for a WiFi that never comes and retry every 10 to 40 minutes. The 12 h timer only moves itself on, and a CAN RX wake in Sleep is a peek (listen for `peekMs`, `vehicleOn` brings Active, else back to Sleep with the peek back-off). A peek lasts 1.5 s where a passive window listens up to 30 s, so after a night of bus activity with the back-off at 60 s an ignition can be noticed up to 60 s late. `test_power_policy` covers it. With BLE off in Sleep there is no Victron scan between the Active periods.
- BLE (NimBLE on the BT controller), LoRa (SPI and DIO0) and CAN (TWAI) call no WiFi API. `esp_phy`, which the BT controller needs, references `wifi_init.c` of `libesp_wifi`, and that pulls parts of `libnet80211` into the image; this is why `esp_wifi_get_mode` is linked. It is expected to answer `ESP_ERR_WIFI_NOT_INIT` as long as nothing calls `esp_wifi_init`. The boot line `[radio] WiFi off (WEBASTO_NO_WIFI), esp_wifi_get_mode=<error name>` shows it.

Verified in the images (`xtensa-esp32-elf-nm`, 2026-12-17): the four images (`receiver`, `receiver_wbus`, `sender`, `receiver_dummy`) contain none of `esp_wifi_init`, `esp_netif_init`, `tcpip_init`, `esp_http_client_init`, `esp_https_ota_begin`, `esp_sntp_init`, `sntp_init` and no MQTT or PubSubClient symbol. Image sizes: `receiver` 812,576 bytes (25.8 % of its 3 MB slot), `receiver_wbus` 802,336 (25.5 %), `sender` 767,392 (24.4 %), `receiver_dummy` 812,176 (45.9 % of its 1.77 MB slot). The former WiFi images were 1,668,000 (`receiver`), 1,552,288 (`sender`) and 1,642,144 (`receiver_dummy`, 92.8 %). Not verified: the boot line and the free heap on a board, BLE and LoRa running together, and the current in Sleep and Active. The expected gain is the WiFi search (about 100 mA while it scans, see "WiFi search") and the modem sleep of an associated link; no figure for the firmware without WiFi exists.

## BLE in Sleep

BLE is off in Sleep and Passive. A test build with `bleWanted` kept on in Sleep (CP2102 suspended) drew 135 to 142 mA with no step at the Active to Sleep transition. The BT controller holds the PM lock, so the CPU stays at 240 MHz (`mean CPU 240.0 MHz` in Sleep). The board has no 32 kHz crystal (README, "Pinout defaults"; `CONFIG_RTC_CLK_SRC_INT_RC=y`), and BLE and automatic light sleep exclude each other on this build (measured). Espressif's table explains it: it gives 14.1 mA for BLE modem sleep on the main crystal against 1.9 mA with a 32 kHz crystal. The IDF 6 controller source agrees: without the 32 kHz crystal it holds an `ESP_PM_NO_LIGHT_SLEEP` lock ("btLS") for as long as BT is enabled, and without modem sleep also its APB lock, so the CPU stays at the maximum. The light-sleep power-down options of IDF 6 (CPU, peripherals) are not available on the ESP32. The test ran with `CONFIG_BTDM_CTRL_MODEM_SLEEP=n`.

Modem sleep in Active: `sdkconfig.defaults` builds the controller with ORIG modem sleep on the main crystal (`CONFIG_BTDM_CTRL_MODEM_SLEEP=y`). `BleServer` switches it off at every stack start (`esp_bt_sleep_disable()`); the receiver's `service()` switches it on with `esp_bt_sleep_enable()` only while `ble::modemSleepAllowed()` holds: no advertising burst, no bulk transfer and at least `kModemSleepHoldMs` (30 s) since the last connect, disconnect or stack start. Modem sleep always on made about 1 in 4 quick laptop reconnects fail (ATT 0x0E "Unlikely Error" during the handshake), and the hold keeps it off around those. In modem sleep the controller releases its APB lock between radio events, so the power manager can lower the CPU clock; light sleep stays blocked. The legacy TWAI driver holds an `ESP_PM_APB_FREQ_MAX` lock for as long as it is installed (IDF 6.1.1 `twai.c`, APB clock source), so in Active the floor is 80 MHz while the driver is installed; it is parked while the bus is silent ("CAN parked while the bus sleeps"). The log prints `[ble] modem sleep on` and `[ble] modem sleep off`. The sender never enables it. Not measured yet: the current saved, and whether reconnects after the hold still work, see [ideas.md](ideas.md).

With a Victron key stored ([ble.md](ble.md), Victron SmartSolar) the scan runs while BLE is on, that is in Active. A passive window would start BLE for the scan in its listen phase (`PowerOutputs::scanOn`, `bleWanted`, `listenMs` 6 s), but the firmware has no passive windows, and a peek never scans, so there is no scan between Active periods.

In that state the receiver advertised as `Webasto-RX-89CA` at -46 dBm, and a connection with handshake worked (connect 2.8 s, handshake 0.35 s), after which the receiver went Active. In normal firmware the phone has to wake the receiver first: the button or a sender command over LoRa. Connection and handshake details: [ble.md](ble.md).

Ignition off: when `vehicleOn` drops with no client connected, `PowerOutputs::advBurst` makes `bleTask` start the short advertising burst again (100 to 110 ms for 60 s, `lib/webasto_core/adv_burst.h`), and Active lasts `vehicleOffBurstHoldMs` (90 s) after the last `vehicleOn` instead of 30 s. A phone that was not connected can then wake its app and connect. In the wake test the app started 3.5 to 33 s after the receiver reset (median 5 to 20 s depending on screen and Doze state, about 1.5 s of that is receiver boot, [ideas.md](ideas.md), Wake gate), and the handshake finished 1.8 to 2.8 s after the wake. A connected client keeps Active by itself and counts as activity (`userWake`). After the app released the link, the receiver stays Active for `vehicleOffHoldMs` (30 s) from the disconnect when the ignition was on in this Active period, so a reconnect inside that time keeps the receiver up. Without ignition in the period (boot, or a wake by button or LoRa) the wait after the last client activity is `activeIdleMs` (10 min). Any button, LoRa, MQTT or heater activity also puts it back to `activeIdleMs`. The cost is one 90 s Active tail per ignition off instead of 30 s, plus the advertising of the burst, and an Active tail of 30 s (or 10 min without ignition, or after other activity) after every client that left. No current is measured for any of these.

## CAN parked while the bus sleeps

The TWAI controller takes its bit clock from APB, so the driver holds an `ESP_PM_APB_FREQ_MAX` lock for as long as it is installed. In Active `canTask` (`lib/heater/heater_can.cpp`, `CAN_PARK_WHEN_SILENT`, default 1) uninstalls it when the bus has been silent for `kParkSilentMs` (3 s), the last install is as long ago, the driver is in listen-only mode and no request, retry or own wake runs. TX is then held recessive by GPIO and Rs stays high. While parked, canTask reads CAN RX (GPIO33) every tick (10 ms) and installs the listen-only driver again at the first dominant level; a request, a retry or the wake poll (`CanMonitor::wantWake`) does the same, and the command FSM switches to normal mode itself when it sends. A waking bus sends continuously (gateway and control units within about 3 ms, about 330 frames/s with the ignition on), so the sampling sees it within tens of milliseconds; the frames before the install are lost, 0x3E5 repeats every 200 ms. An edge interrupt on GPIO33 is not used: powerTask calls `gpio_wakeup_disable()` on that pin in every Active pass, which resets its interrupt type. A parked driver counts as healthy. The log prints `[can] driver parked (bus silent)` and `[can] driver unparked (RX dominant)`; the `can` console shows `parked=1`. The parked cases are the Active periods with a sleeping bus: a connected app or a LoRa wake while parked, and a heating or climate session between the 60 s wake frames. Not measured yet.

The canTask period is 10 ms; the RX queue of 256 frames holds about 0.8 s at 330 frames/s.

## OLED rule

The OLED is on only in Active, and only until `RX_OLED_IDLE_MS` (10 min) after the last activity. After `RX_OLED_DIM_MS` (60 s) without activity it dims to `RX_OLED_DIM_CONTRAST` (32 of 255) and returns to `RX_OLED_CONTRAST` (0xCF) with the next activity; an active heater error keeps it bright. powerTask sets `displayDim`, uiTask writes the contrast (`OledUi::setContrast`). The log prints `[power] display dim` and `[power] display bright`. At boot uiTask also sets pre-charge and VCOMH (`OledUi::setTiming`) and the display clock (`OledUi::setClock`, `RX_OLED_CLOCK`). uiTask draws every 100 ms, but `oled::flush()` (`lib/common/oled_flush.cpp`, diff in `lib/webasto_core/oled_diff.h`) sends only the 8-pixel rows that changed since the last frame, and nothing for an unchanged frame. The SSD1306 refreshes the panel from its own RAM, so the I2C traffic does not change the panel current; it saves CPU and I2C time (a full frame is about 1 KB, about 25 ms at 400 kHz), which matters once modem sleep lets the clock drop. Activity is a button press, a routed command, a LoRa request, or the transition into Active (so a wake from Sleep lights it, including a climate wake). The display is off in Sleep and Passive. A button press lights it again; a press that only lights the display does not step the page. A running climate session or heater does not by itself keep the display lit. The log prints `[power] display on` and `[power] display off`; checked on the bench with a 20 s timeout build, where a sender query lit the display again.

`OledUi::setPowerSave` sends display off (0xAE) and then switches the SSD1306 charge pump off (`0x8D 0x10`); waking switches the pump on (`0x8D 0x14`) before 0xAF. The charge pump saves 1 to 2 mA at most (18.6 mA against 19 to 20 mA in Sleep, at the resolution limit of the setup).

## Hardware facts that matter for power

- The board (TTGO LoRa32 SX1276 OLED) has no 32 kHz crystal, so the RTC clock source is the internal RC. BLE and automatic light sleep exclude each other on this build (see "BLE in Sleep"). Pins and board: [hw/README.md](hw/README.md).
- The XTAL is 26 MHz and detected automatically (`CONFIG_XTAL_FREQ_AUTO=y`); a fixed 40 MHz runs every clock at 65 % and gives UART garbage and no WiFi or BLE.
- SX1276 in continuous RX draws about 11 mA at 3.3 V (datasheet); the ESP32 draws about 0.8 mA in light sleep and 0.01 mA in deep sleep (datasheet).
- DIO0 is wired to GPIO26 (`LORA_DIO0`). GPIO26, GPIO33 (CAN RX) and GPIO25 (Rs) are RTC capable. See "Rs pin wiring" for the CAN transceiver.

## Rs pin wiring

The CAN transceiver is a WCMCU-230 module (SN65HVD230). Rs (pin 8) goes to GND through R1 = 10 kOhm on the module (`docs/hw/wcmcu-230-schematic.png`, see [hw/README.md](hw/README.md)), so the transceiver is in normal mode whenever the firmware does not drive Rs.

Datasheet figures ([TI SLOS346O](https://www.ti.com/lit/ds/symlink/sn65hvd230.pdf)):

| Mode | Supply current | Rs level |
| --- | --- | --- |
| Normal | 10 mA typical, 17 mA max | below 1.2 V; the driver transmits |
| Standby | 370 uA typical, 600 uA max, receiver still active | above 0.75 x VCC; driver off, listen only |

The saving is about 9.6 mA at 3.3 V. Driving Rs HIGH into the 10 kOhm pull-down costs 3.3 V / 10 kOhm = 0.33 mA, so the net saving is about 9.3 mA. These are datasheet values and were not measured here. Standby keeps listening, so the CAN RX wake on GPIO33 still works. The pin must be low whenever the node transmits.

Firmware: `HeaterCan::begin()` first holds TX recessive and drives Rs HIGH (standby, listen-only). `HeaterCan::install(normal)` sets Rs LOW before the TWAI driver goes to normal mode to send and HIGH again afterwards. `include/project_config.h` sets `CAN_RS_PIN` 25 and `CAN_RX_PIN` 33. GPIO25 is no strapping pin and is RTC capable, and light sleep keeps output levels. CAN RX sits on GPIO33, labelled XTAL32 on the board (the 32 kHz crystal pin, unused because no crystal is fitted). Without firmware (boot, reset, crash) the pull-down keeps Rs low, the driver is on and TXD is held recessive.

Status: hardware and firmware.

The wire from pin 8 (or its pad) to GPIO25 is soldered. A 1 kOhm series resistor in the wire is optional protection. R2 = 120 Ohm between CANH and CANL is removed on our module, see [webasto.md](can/webasto.md).

With the wire, the transceiver sits in standby in Sleep and draws about 0.7 mA (datasheet, not measured), which is the 21 mA estimate row in "Battery life". The saving of about 9.3 mA against normal mode is not measured yet. The firmware for climate in Sleep is not flashed yet (see "Climate mode").

## Current measurement

All figures in this section, in Light-sleep share and in Battery life come from the former WiFi firmware (WiFi associated and MQTT connected in Sleep and Active, passive windows on). The firmware without WiFi is not measured, see [ideas.md](ideas.md).

Setup: receiver powered from the PC USB port (CP2102 enumerated, serial port open), 1.5 Ohm shunt in the 5 V line. Hantek 6022BE, CH1 before and CH2 after the shunt, both against the common ground (the receiver shares the PC ground, so the probe ground cannot sit on the shunt). Probes x10, 1 V range (+-10 V at the tip), 100 kS/s, gapless captures up to 160 s from the h6022 app (`tools/current_profile.py grab/stats`). I = (CH1 - CH2 - 75 mV) / 1.5 Ohm; the 75 mV come from a calibration with both tips on the same node. Probes x1 do not work because 5.2 V clips the +-5 V range. The CAN transceiver and the DS18B20 were not connected. Recordings are in `~/h6022-recordings/2026-12-01-receiver/*.npz` (ch1, ch2, fs), `2026-12-02-receiver/` and `2026-12-02-ble-sleep/`; plots in `docs/img/power/`.

Accuracy: one ADC code is 79 mV at the tip, which is 53 mA through the shunt. Noise of about 0.3 codes dithers, so means over seconds are usable, but CH1 sits 90 to 97 % of the time on one code at low current and the offset is about one code. Absolute values below 60 mA: about +-15 mA. Differences inside one capture at the same supply level: about +-3 mA. The firmware build had the bench timers (`RX_ACTIVE_IDLE_MS` 60 s, `RX_PASSIVE_INTERVAL_MS` 120 s); a build with `RX_POWER_STATS` and the per-second `gpio: GPIO[35]` log line read 44.6 mA against 43.8 mA for the clean build, within the error.

### Receiver, 5 V input

| State | Current | Power | Notes |
| --- | --- | --- | --- |
| Active, bench | 138 to 150 mA | 0.70 to 0.75 W | OLED lit, BLE advertising, WiFi, LoRa RX, CPU at 240 MHz, no light sleep; the serial port was open, so the CP2102 (about 18 mA) is included |
| Active, car | about 120 to 130 mA | | derived: bench Active minus the CP2102 share; not measured directly, see "Active current" |
| Sleep, bench | 41 to 42 mA | 0.21 W | CP2102 active; 1 ms floor 32 to 38 mA; 3.4 % of the time above 100 mA |
| Sleep, CP2102 suspended | 19 to 20 mA | | same capture as the 37 mA Sleep before the port was closed; the car has no USB host, so this is the car figure |
| Sleep, ESP32 held in reset (EN low via RTS) | 36 to 40 mA | | four runs; 37.8 mA against 40.9 mA Sleep in the same capture. The ESP32 including WiFi is 0 to 8 mA of Sleep (the SX1276 and OLED reset pins float while EN is low, so their state is not certain) |
| Passive window | 87 mA for 6 to 7 s | | CAN driver on, CPU awake; about 0.3 C per window, negligible at 2 per day |
| Boot | about 2 s to Active | | bootloader 80 to 90 mA for 1.5 s, WiFi/PEAP peaks up to 390 mA (1 ms mean) |
| BLE kept on in Sleep (test build) | 135 to 142 mA | | CP2102 suspended, see "BLE in Sleep" |
| LoRa status reply, TX auto (low power, RSSI -35) | +7 mA for 1.81 s | | SF12, 31 bytes; about 13 mC. Currents in these rows were measured with the 27 byte status (1.65 s); the times and charges are computed for 31 bytes |
| LoRa status reply, TX 2 dBm (`txpower min`) | below +5 mA | | not resolvable against the Active noise |
| LoRa status reply, TX 10 dBm | +14 mA for 1.81 s | | about 25 mC (0.0070 mAh); sender query to reply measured 3 s with 27 byte packets (1.16 s + 1.65 s airtime + 80 ms turnaround), about 3.2 s computed for 17 and 31 bytes with the 8 symbol preamble |
| LoRa status reply, TX 20 dBm (`txpower power`) | +84 mA for 1.81 s | | 225 mA total in Active, about 150 mC per reply (`docs/img/power/tx20.png`) |

### Sleep composition

- WiFi `WIFI_PS_MAX_MODEM`: about 2 to 3 mA average, most of the ESP32 share (`docs/img/power/sleep_clean_160s.png`).
- CP2102: with `power/control = auto` and the port closed the CP2102 suspends (`runtime_status suspended`) and Sleep drops from 37 to 19 to 20 mA in the same capture; opening the port resumes it. The CP2102 therefore draws about 18 mA (datasheet 20 mA typical enumerated, 26 mA max, 80 uA suspended, CP2102/9 datasheet rev 1.8, table 3).
- The remaining 19 to 20 mA of Sleep are not separated by measurement. Datasheet candidates: SX1276 in continuous RX about 11 mA, the ESP32 share above, the 3.3 V regulator.
- Transceiver and DS18B20 are not in these figures. With Rs unwired the transceiver adds about 10 mA (datasheet), with Rs wired and HIGH about 0.7 mA (370 uA standby plus 0.33 mA through the pull-down).
- Unexplained: about 9 mA less for 1.8 s right before a LoRa packet arrived (`docs/img/power/wake_tx10_zoom.png`, t = 7.9 to 9.8 s), and once a 1.5 s dip to about 10 mA in a quiet Sleep.

### Active current

Every Active measurement ran with the CP2102 enumerated. The Active figure for the car is the bench value minus about 18 mA, roughly 120 to 130 mA. The figures disagree. The test with BLE kept on in Sleep (CP2102 suspended, OLED off, CPU at 240 MHz) read 135 to 142 mA, which is above the derived car Active. Battery rows below therefore use both 120 mA and 140 mA for Active.

OLED: the SSD1306 costs between 5 and about 39 mA, depending on the page. The Sleep test (temporary build cycling the display, CP2102 suspended, same capture) read off 19 to 20 mA, on with the last frame (large-font page) 55.6 mA (+36 mA) and on all white 58.5 mA (+39 mA). In Active, a capture with a 20 s OLED timeout (port open) read 139 mA before Sleep (display already off), 121 mA 15 to 30 s after a LoRa wake (display off again) and 147 mA in the first 5 s after the wake, which also contains the LoRa reply, the BLE start and the lit display. The panel share inside Active is 5 to 25 mA at the resolution of this setup.

### Light-sleep share

Measured with `RX_POWER_STATS` (10 s windows; the CPU cycle counter stops in light sleep while `esp_timer` does not, and `CONFIG_PM_PROFILING=y` plus run-time statistics print the PM lock table and task times):

| Setting | Asleep | Other |
| --- | --- | --- |
| Task floor 100 ms | 67 % | `rtos0` held CPU_MAX 22 % |
| Task floor 500 ms, `WIFI_PS_MIN_MODEM` | 76 % | CPU_MAX 14 %, APB_MAX 10 % (the WiFi lock), mean CPU clock 37 to 44 MHz |
| Task floor 500 ms, `WIFI_PS_MAX_MODEM` | 82 % | WiFi lock held 4 % (17 % with `MIN_MODEM`), mean CPU clock 14 MHz |

Per 10 s the WiFi task ran 305 ms, the BLE task 237 ms, powerTask 141 ms (mostly the statistics print), netTask 34 ms and everything else under 10 ms. The remainder is interrupts: WiFi beacons (DTIM 1, beacon interval 102.4 ms) and the UART output of the statistics. With the task floor at 100 ms and `WIFI_PS_MIN_MODEM`, the mean CPU clock in Sleep was 27 to 30 MHz over 10 s windows (awake: 240 MHz). `esp_pm_configure` needs `min_freq_mhz` equal to the crystal (`rtc_clk_xtal_freq_get()`, 26 MHz on the TTGO); a fixed 40 returned `ESP_ERR_INVALID_ARG`.

### Measurement notes

- Opening the receiver port without the debug server (pyserial, `stty`) resets the board (DTR/RTS).
- LoRa stimulus: the sender sends a query on boot, so a sender reset is the simplest way to wake the receiver. The sender goes to deep sleep about 35 s after boot with the bench timer and then ignores serial commands.
- Sender boot to BLE advertising takes 2 s.

### Sender

Bench timer `SENDER_DEEP_SLEEP_MS` 30 s (default 3 min = 180 s, `src/sender/main.cpp`; the serial command `sleep` skips the wait), shunt in the sender's USB line. Plot: `docs/img/power/sender_cycle_suspend_90s.png`; recordings `~/h6022-recordings/2026-12-01-sender/`.

| State | Current (5 V) | Notes |
| --- | --- | --- |
| Boot | about 1.5 s at 70 to 100 mA | peak about 300 mA (1 ms mean) when the radio and BLE start |
| Active (after a wake, until deep sleep) | 145 to 160 mA for about 34 s | OLED lit, BLE advertising, LoRa RX, CPU at 240 MHz; about 5.4 C = 1.5 mAh per use with the 30 s timer; measured over USB, so up to about 18 mA of CP2102 may be included |
| Deep sleep, CP2102 active | 15 to 30 mA | the CP2102 (about 18 mA) dominates |
| Deep sleep, CP2102 suspended | below the resolution (reads 3 to 10 mA, +-15 mA) | both channels sit 95 to 100 % on one code; the steps in the plot follow CH1 code changes (supply drift), not the load |

The real deep-sleep current (ESP32 deep sleep, SX1276 sleep, OLED off, regulator, CP2102 suspended; datasheet sum well below 1 mA) is unmeasured; it needs a microamp meter in series or a larger shunt, because the 8-bit scope with 1.5 Ohm cannot see it. Opening the sender's serial port wakes it from deep sleep without a reset (DTR/RTS glitch on GPIO0, the wake pin).

## Battery life

Inputs:

| Input | Value | Source |
| --- | --- | --- |
| 18650 capacity | 2.5 Ah, 85 % usable = 2125 mAh | assumption: 3.7 V nominal cell, cut-off before full discharge |
| Direct supply | cell current = board current | assumption: the board runs from the cell through its linear regulator, no converter |
| Boost supply | cell current = board current x 5 V / (3.7 V x 0.85) = 1.59 x board current | assumption: 5 V step-up at 85 %, cell at 3.7 V (the factor rises as the cell empties) |
| Vehicle supply | 12 V current = board current x 5 V / (12.6 V x 0.85) = 0.467 x board current | assumption: 5 V buck at 85 %, 12.6 V battery; converter quiescent current not included |
| Capacity of the battery that feeds the receiver | not known (starter or board battery, not decided) | results are given as Ah per day and days per 10 Ah usable (example capacity) |
| Sleep, car | 20 mA | measured, CP2102 suspended, +-15 mA absolute |
| Sleep, bench | 41 mA | measured, CP2102 active |
| Sleep, CAN transceiver in standby | 21 mA | estimate: 20 mA + 0.7 mA datasheet, Rs wired |
| Active | 120 mA and 140 mA | derived car estimate and bench value, see "Active current" |
| BLE kept on in Sleep | 135 to 142 mA | measured, test build only |
| LoRa status reply at 10 dBm | +14 mA x 1.81 s = 25 mC = 0.0070 mAh | current measured, time computed for 31 bytes; at most 15 replies fit in the 30 min window at 120 s, about 0.1 mAh per use |
| Heater run | adds (A - 20 mA) x run hours | Heating and RunOn hold Active; a 30 min run adds 50 to 60 mAh at 5 V |
| Day | 24 h | |

Q per day at 5 V is the sum of current x hours over the state mix. The use, climate and BLE rows take 20 mA for Sleep and do not include the transceiver; add 0.7 mA x hours in Sleep for the transceiver in standby. Rows are based on the firmware that was flashed, where an active climate session holds Active. The climate-in-Sleep row depends on firmware that is not flashed.

Receiver, per day (18650 days = 2125 mAh / Q; boost days = 2125 mAh / (1.59 x Q); the vehicle column multiplies Q by 0.467 and divides the 10 Ah example capacity by the result):

| Scenario | Q at 5 V (formula) | 18650 direct | 18650 with boost | Vehicle 12 V |
| --- | --- | --- | --- | --- |
| Parked, Sleep only, 20 mA (measured, no transceiver, no DS18B20) | 24 x 20 = 480 mAh | 4.4 days | 763 mAh per day, 2.8 days | 0.224 Ah per day (9.3 mA average), 45 days per 10 Ah |
| Parked, Sleep only, bench (41 mA, CP2102 active) | 24 x 41 = 984 mAh | 2.2 days | 1564 mAh per day, 1.4 days | 0.459 Ah per day (19.1 mA), 22 days per 10 Ah |
| Parked, Sleep only, 21 mA (estimate: transceiver in standby, Rs wired) | 24 x 21 = 504 mAh | 4.2 days | 801 mAh per day, 2.7 days | 0.235 Ah per day (9.8 mA), 42 days per 10 Ah |
| 2 uses per day, 10 min Active each, Active 120 mA to 140 mA | 20 x (24 - 1/3) + A x 1/3 = 513 to 520 mAh | 4.1 days | 816 to 827 mAh per day, 2.6 days | 0.240 to 0.243 Ah per day (10.0 to 10.1 mA), 41 to 42 days per 10 Ah |
| Climate session 8 h per night (flashed firmware, Active held), Active 120 mA to 140 mA | 8 x A + 16 x 20 = 1280 to 1440 mAh | 1.7 to 1.5 days | 2035 to 2289 mAh per day, 1.04 to 0.93 days | 0.598 to 0.672 Ah per day (24.9 to 28.0 mA), 16.7 to 14.9 days per 10 Ah |
| BLE kept on in Sleep (test build, not a product state) | 24 x 135 to 142 = 3240 to 3408 mAh | 15.7 to 15.0 hours | 5151 to 5418 mAh per day, 9.9 to 9.4 hours | 1.51 to 1.59 Ah per day (63 to 66 mA), 6.6 to 6.3 days per 10 Ah |
| Climate session in Sleep, unverified, firmware not flashed; assumes the heater holds Active 2 h of the 8 h, Active 120 mA to 140 mA | 2 x A + 22 x 20 = 680 to 720 mAh | 3.1 to 3.0 days | 1081 to 1145 mAh per day, 2.0 to 1.9 days | 0.317 to 0.336 Ah per day (13.2 to 14.0 mA), 31.5 to 29.7 days per 10 Ah |

Notes on the rows: the 20 mA Sleep value has about +-15 mA absolute uncertainty, so every Sleep-dominated row carries that error (a floating supply measurement would resolve it). A LoRa status reply at 10 dBm costs 0.0070 mAh, which is negligible in these rows. A passive window costs about 0.1 mAh and happens twice per day at most. The heater and its fan draw far more than the receiver at night; not measured here. A cheap buck module draws 3 to 10 mA itself (general figure, not measured) and would raise the parked vehicle figure by that much; a converter with a low quiescent current matters most.

Sender: the Active phase was measured at about 155 mA for 34 s. The life depends mainly on the unmeasured deep-sleep current, so the table is parametric. Five uses per day, direct supply, 2125 mAh usable. Active charge per use is t x I with I = 145 to 160 mA; Q per day = 5 x (t x I) + I_ds x (24 h - 5 x t).

| Active timer | Charge per use | I_ds 0.05 mA | I_ds 1 mA | I_ds 5 mA |
| --- | --- | --- | --- | --- |
| 34 s (bench timer 30 s) | 1.37 to 1.51 mAh | 8.0 to 8.8 mAh per day, 243 to 264 days | 30.8 to 31.5 mAh per day, 67 to 69 days | 126.6 to 127.3 mAh per day, 17 days |
| 184 s (default timer 180 s; extrapolated: 34 s measured with the 30 s timer, plus 150 s) | 7.41 to 8.18 mAh | 38.2 to 42.1 mAh per day, 51 to 56 days | 60.8 to 64.6 mAh per day, 33 to 35 days | 155.8 to 159.6 mAh per day, 13.3 to 13.6 days |

A board with an AMS1117 regulator draws about 5 mA in deep sleep (general figure, not checked on this board).

## ESP-IDF build

Sender and receiver are ESP-IDF builds (`framework = arduino, espidf`, Arduino 4.0.0 on IDF 6.1.1, pioarduino platform 61.4.0 for all environments except `loratest`). A clean build takes about 5 min per environment, about 2 min with ccache (`brew install ccache`, `IDF_CCACHE_ENABLE=1`). Build sender and receiver in one `pio run` call: two parallel calls in one worktree collide in `managed_components/`. Items beyond a plain Arduino build:

| Item | Why |
| --- | --- |
| `sdkconfig.defaults` | `CONFIG_PM_ENABLE` and tickless idle (`CONFIG_FREERTOS_USE_TICKLESS_IDLE`, `CONFIG_FREERTOS_IDLE_TIME_BEFORE_SLEEP=3`); BT with NimBLE as peripheral plus observer (Victron scan; the observer needs the central role compiled in for `ble_gap_disc()`, the firmware never connects as central), `CONFIG_BT_NIMBLE_MAX_CONNECTIONS=2`; `CONFIG_BTDM_CTRL_MODEM_SLEEP=y` with ORIG mode on the main crystal (switched at run time, see "BLE in Sleep"); `CONFIG_TWAI_ISR_IN_IRAM=y` (the CAN receive interrupt keeps running while flash writes switch the cache off; `HeaterCan::install` passes `ESP_INTR_FLAG_IRAM`); `CONFIG_ARDUINO_VARIANT="ttgo-lora32-v1"` (IDF ignores the board variant, `LED_BUILTIN` was missing); WiFi IRAM optimisations off (IRAM overflowed by 7 KB on IDF 4.4); WiFi NVS use, WiFi power-save hook and WiFi/BT software coexistence off (`WEBASTO_NO_WIFI`); Arduino selective compilation without the Arduino BLE library (esp-nimble-cpp replaces it); `CONFIG_PM_PROFILING` and run-time statistics for `RX_POWER_STATS`; CPU default 160 MHz (sender fixed, receiver boot clock); XTAL auto; mbedTLS as TLS client only without self test, error strings, renegotiation, session cache, CRL parsing, CFB/OFB/XTS and the secp521r1, secp256k1 and Brainpool curves, WPA3 (SAE, OWE) and GMAC off (WPA2-PSK and PEAP only), together about 29 KB less flash per firmware |
| `CMakeLists.txt`, `src/CMakeLists.txt` | IDF project files; the sources come from there (role from the build directory name), `build_src_filter` is ignored by IDF; `-Wno-error=switch` for `mqtt_client.cpp` (not built) |
| `partitions_16mb.csv` in the repo root | the IDF build looks for the partition table in the project. 16 MB flash: nvs 20 KB at 0x9000 and otadata at 0xE000 (same offsets as the former 4 MB table, so a USB flash keeps the NVS), app0 and app1 3 MB each, `history` 9.9 MB (raw data, subtype 0x40, the bucket log of the receiver, see firmware.md). A board that was updated over the air from a 4 MB table has no such partition and runs with tier 1 only, coredump 64 KB. `CONFIG_ESPTOOLPY_FLASHSIZE_16MB` in `sdkconfig.defaults`. |
| esp-nimble-cpp 2.6.0 instead of NimBLE-Arduino (`lib_ignore`) | NimBLE-Arduino brings its own NimBLE host, which clashes with the IDF one at link time; same C++ API, so `lib/ble_gatt` is unchanged |
| `-Wno-int-in-bool-context`, `-Wno-error=int-in-bool-context` | `BLE_HS_HCI_ERR` trips this warning as an error |

Generated and ignored by git: `sdkconfig.receiver`, `sdkconfig.sender` and one per other environment, `managed_components/`, `dependencies.lock`. In the generated sdkconfig `CONFIG_RTC_CLK_SRC_INT_RC=y`. PlatformIO does not read `sdkconfig.defaults` again once `sdkconfig.<env>` exists: after a change to `sdkconfig.defaults`, delete the generated file of that environment.

## Decisions

| Decision | Value | Reason |
| --- | --- | --- |
| Power source | own board battery | sleep current matters; target in Ah per day not set |
| Light sleep or deep sleep | automatic light sleep | RAM stays (tier 1 of the history, climate session, LoRa ACK tracker; RTC RAM is 8 KB); no reboot (0.5 to 1 s) and no LoRa re-init (`LoRa.begin()` resets the chip through RST and would lose a packet that just arrived); the extra 0.8 mA of light sleep is small next to 11 mA of radio |
| WiFi | none | the firmware has no WiFi, see "Build without WiFi" |
| BLE in Sleep | off | 135 to 142 mA otherwise |
| Radio in Sleep | continuous RX | DIO0 wakes the CPU on a packet |
| Passive wake times | none, a CAN RX wake is a peek | passive windows exist to publish over MQTT |
| CPU clock | maximum 160 MHz (`RX_CPU_MAX_MHZ`), power manager lowers it in idle | 80 MHz: see "Disproved, do not retry". 160 MHz is not measured yet, see [ideas.md](ideas.md) |
| Climate session | does not hold Active; the controller wakes the bus before a start | see "Climate mode"; firmware not flashed |
| Framework | ESP-IDF with Arduino as a component | needed for automatic light sleep (the precompiled arduino-esp32 libraries do not enable it) |

## Disproved, do not retry

| Claim | Test | Result |
| --- | --- | --- |
| An 80 MHz CPU clock saves power | tried as a build option | stretches PBKDF2 at BLE start and the PEAP handshake and adds timing risk; with automatic light sleep the power manager lowers the clock in idle itself, so the CPU stays at 240 MHz |
| BLE can stay on in Sleep at 30 to 35 mA | test build with `bleWanted` kept on in Sleep, CP2102 suspended | 135 to 142 mA, CPU stays at 240 MHz, no step at the Active to Sleep transition |
| A ULP program can watch the wake pins for powerTask | cost estimate | powerTask costs about 14 ms per second in Sleep including the statistics print; the ULP (8 KB RTC memory, no WiFi or SPI access) could only watch GPIO or ADC levels, and the real wake sources are already level or interrupt wakes; it pays only in deep sleep, which the receiver cannot use while WiFi and MQTT stay associated |
| PEAP session resumption or PMK caching shortens reconnects | IDF 6 header check | `esp_supplicant_disable_pmk_caching()` exists in IDF 6 but is not tried, a PMKSA would not survive a reboot; the fast path with cached BSSID and channel already connects in about 1.2 s |

Open items: see [ideas](ideas.md).
