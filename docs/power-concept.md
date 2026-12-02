# Power saving concept for the receiver (draft, not implemented)

Status 2026-12-01: first current measurement on the bench, see "Current measurement 2026-12-01"
at the end (Sleep 41 mA, Active 140-150 mA at the 5 V USB input). The figures in the older
sections below are datasheet estimates from 2026-11-30.

## Where we stand

- **The receiver never sleeps.** `src/receiver/main.cpp` says so explicitly (Phase D removed
  deep sleep), and `platformio.ini` builds with `-D DISABLE_SLEEP=1`. The constants
  `RX_IDLE_SLEEP_MS`, `RX_IDLE_LISTEN_WINDOW_MS` and `RX_OFF_EXTENDED_WAKE_MS` in
  `include/project_config.h` are left over from the old deep-sleep design and are unused.
- **Always on:** WiFi + MQTT (state every 10–60 s, `lib/common/net_task.cpp`), BLE advertising
  every 500 ms, OLED, seven tasks (2–100 ms), the TWAI driver, LoRa in continuous receive.
  Estimated load 60–120 mA at 5 V, roughly 1 Ah per day on the 12 V side.
- **CAN is already woken rarely.** `CanMonitor::wantWake` sends a wake frame only while the
  heater is heating or running on, the bus has been silent for 2 s and the roof unit sent
  within the last 40 min, then at most every `CAN_WAKE_INTERVAL_MS` (60 s). In idle the
  receiver sends nothing on the bus. A wake without a mode change keeps the bus awake for only
  about 5 s (measured, see `can-t5-webasto.md`, "Bus behaviour").
- **LoRa status sending** (`lib/webasto_core/send_policy.h`): only inside the 30 min window
  after the last sender packet; every 30 s in climate mode, 15 s while heating, 120 s idle.

## Can the LoRa chip wake the ESP32?

Yes. DIO0 is wired to GPIO26 on the TTGO LoRa32 (`LORA_DIO0`), an RTC-capable pin, so it can
wake the ESP32 from light sleep and deep sleep when a packet has been received (RxDone). The
SX1276 must stay in continuous receive for that.

- SX1276 continuous RX is about 11 mA at 3.3 V. That becomes the dominant consumer; the ESP32
  itself is about 0.8 mA in light sleep and 0.01 mA in deep sleep.
- **Light sleep is preferred over deep sleep:**
  - RAM stays: the 24 h history, the climate session and the LoRa ACK tracker survive. RTC RAM
    is only 8 KB.
  - No reboot (0.5–1 s) and no LoRa re-init: `LoRa.begin()` resets the chip through the RST
    pin, which would lose a packet that just arrived.
  - The extra 0.8 mA is irrelevant next to the 11 mA of the radio.
- **Later option:** duty-cycled receive (channel activity detection) with a long preamble
  from the sender. It would cut the radio to below 1 mA at the price of about 1 s more latency.
  Decide after measuring.

## Proposed states

1. **Sleep (default).** Light sleep; WiFi, BLE, OLED and the TWAI driver are off; LoRa in
   continuous RX. Wake sources: DIO0 (LoRa packet), the button (GPIO0), a timer.
2. **Passive wake (about 2× per day).**
   1. Connect WiFi first. If that fails, go back to sleep immediately **without waking the CAN
      bus** (there is nobody to report to), with a back-off before the next try.
   2. If WiFi works: wake the bus once, listen for about 6 s, publish over MQTT, go to sleep.
3. **Active.** A LoRa command, the button or an MQTT command switches everything on as today.
   After about 10 min without activity (and after run + run-on) fall back to sleep.

**Climate mode (decision 2026-11-30).** An active climate session keeps the receiver in Active
(no timer-driven measuring in Sleep). The DS18B20 is on the receiver, so the CAN bus is needed
only to start the heater; the bus may sleep while the receiver stays awake. While the heater
runs, wake the bus after the start, shortly before the expected end and after the stop, instead
of every 60 s.

**Free data.** If another unit wakes the bus (door, ignition), the CAN RX pin (GPIO25, RTC
capable) can wake the ESP32, which then reads voltage, outside temperature, odometer and fuel
without waking the bus itself. To test: does the RX pin stay quiet while the bus sleeps?

## Power states, triggers and timeouts (overview)

Status 2026-11-30: logic in `lib/webasto_core/power_policy.h` (native tests in
`test/test_power_policy/`), applied by `src/receiver/power_task.cpp`. It is only active in
the receiver (`[env:receiver]`, IDF only since 2026-11-30). Bench-tested 2026-11-30 (Active -> Sleep after 60 s, LoRa query answered from Sleep, no current measurement yet); not tested in a
device yet.

**What runs in each state**

| | Sleep | Passive | Active |
| --- | --- | --- | --- |
| CPU | automatic light sleep whenever all tasks wait; 40 MHz between, 240 MHz when busy | as Sleep, but CAN driver on | as today (240 MHz) |
| LoRa SX1276 | continuous RX, DIO0 wakes the CPU | continuous RX | continuous RX |
| BLE | off (`NimBLEDevice::deinit`), no 32 kHz crystal | off | on, advertising every 1.0 s |
| WiFi / MQTT | stays associated (modem sleep at DTIM) | connected, publishes once | connected |
| CAN (TWAI) | driver uninstalled, TX recessive, Rs high (standby) | listen-only, one wake frame after WiFi is up | as today |
| Task periods | at least 100 ms each (`rt::setLoopFloorMs`) | normal (2–100 ms) | normal |
| OLED | off | off | on (follows the power state, no own timeout since 2026-11-30) |

**Transitions**

| From | Trigger | To | Notes |
| --- | --- | --- | --- |
| Boot | power on | Active | first passive window 12 h after boot |
| Active | no activity for 10 min | Sleep | activity: LoRa command, routed command, menu open, BLE connection; Heating, RunOn, Ventilating, an active climate session or a pending heater request hold Active |
| Sleep | valid LoRa command from the sender | Active | DIO0 high wakes the CPU, loraTask reads the packet |
| Sleep | menu opened (long press GPIO0) | Active | GPIO0 low wakes the CPU; a short press only wakes the CPU and does not count |
| Sleep | MQTT command | Active | arrives over the associated WiFi |
| Sleep | timer: next passive time reached | Passive | `esp_sleep_enable_timer_wakeup` to that time |
| Sleep | CAN RX (GPIO25) goes dominant, i.e. another unit woke the bus | Passive, without own wake frame | level wake source armed only in Sleep and outside the 30 min hold-off after a window; assumes RX stays quiet while the bus sleeps (`RX_SLEEP_CAN_WAKE`), to confirm in the car |
| Passive | no MQTT connection within 30 s | Sleep | bus is **not** woken; retry after the back-off below |
| Passive | MQTT up | (Listen) | one wake frame (skipped after a CAN RX wake), listen 6 s |
| Passive (Listen) | 6 s passed | (Publish) | forced state publish |
| Passive (Publish) | publish done | Sleep | next window in 12 h, failure counter cleared |
| Passive (Publish) | no publish within 10 s | Sleep | counted as failure, back-off |
| Passive | LoRa, menu, MQTT or BLE | Active | |

**Timeouts and intervals**

| Name | Value | Where | Meaning |
| --- | --- | --- | --- |
| `activeIdleMs` | 10 min | `PowerParams` | Active without activity, then Sleep |
| `passiveIntervalMs` | 12 h | `PowerParams` | timer between passive windows |
| `wifiWaitMs` | 30 s | `PowerParams` | Passive: wait for MQTT |
| `listenMs` | 6 s | `PowerParams` | Passive: listen after the wake frame |
| `publishWaitMs` | 10 s | `PowerParams` | Passive: wait for the publish |
| `wifiRetryDelayMs()` | 10, 20, 40, 80 … min, at most 12 h | `power_policy.h` | back-off after failed windows |
| `canWakeHoldoffMs` | 30 min | `PowerParams` | CAN RX wake ignored after a window |
| sleep floor | 100 ms | `power_task.cpp` | minimum task period in Sleep |
| `LORA_SENDER_ACTIVE_MS` | 30 min | `project_config.h` | LoRa status window (unchanged) |
| `CAN_WAKE_INTERVAL_MS` | 60 s | `project_config.h` | wake frames while heating (unchanged, Active only) |
| BLE auth timeout | 5 s | `ble_session.h` | unauthenticated link dropped |

**Open in this design**

- Climate mode: an active climate session holds Active (decided, implemented in `power_task.cpp`).
  The idea of a measuring timer in Sleep was dropped.
- CAN RX wake: assumed quiet while the bus sleeps (decision 2026-11-30); confirm in the installed state. If it is not quiet, build with `-D RX_SLEEP_CAN_WAKE=0`.
- DIO0 wake uses a high-level interrupt (GPIO wake is level only). The LoRa ISR clears the IRQ
  flags, so the level drops at once; to check on the device, including TxDone.
- BLE restart after Sleep: `BleServer::start()` reuses the derived key; heap after several
  stop/start cycles to check.

## Open questions (to answer before building)

1. MQTT / Home Assistant control: with WiFi off in sleep, a command waits for the next wake-up
   (up to 12 h, and `MQTT_CMD_MAX_AGE_SEC` discards commands after 1 h). Is "refresh passively,
   control through the sender and the PWA" enough, or must WiFi stay connected during sleep
   (light sleep with DTIM, about 2–5 mA more, commands within 1–2 s)?
2. BLE / PWA at the receiver: BLE is off in sleep; the phone would have to wake the receiver
   first (button, or through the sender). Continuous low-power advertising in sleep probably
   needs a 32 kHz crystal; not checked whether this TTGO has one. Is "wake first" acceptable?
3. Power source: starter or board battery, target in Ah per day, and can the current be
   measured at the 12 V input (now and later in sleep)?
4. Passive wake times: fixed (about every 12 h) or event driven (for example once after
   ignition off)?
5. Hardware: the CAN transceiver Rs pin is not wired. On a GPIO it could put the transceiver
   into standby. This needs a solder joint. Wanted?

## Suggested order

1. **Measure** the current at the 12 V input: as is, with the OLED off, idle.
2. **Quick wins without a redesign:** OLED off after 60 s, BLE advertising interval 1 s
   (done 2026-11-30; 80 MHz and a relaxed MQTT cadence were dropped, see below). Low risk.
3. **Light-sleep prototype:** sleep with the LoRa wake source first, then the passive windows,
   then the climate logic.

Measurements and results go into this file.

## Decisions and findings 2026-11-30

**Decisions (user):**

- Power source is an own battery (board battery), so sleep matters. Target in Ah per day: still
  to be set after the first measurement.
- WiFi should stay connected in sleep if that is technically possible with WPA2-Enterprise.
- BLE low-power advertising in sleep should be checked.
- Passive wake times: both a fixed timer (fallback) and events (for example ignition off).
- Move to ESP-IDF (Arduino as a component) if feasible; the quick wins are done in any case.
- The board (TTGO LoRa32 SX1276 OLED, see README "Pinout defaults") has **no 32 kHz crystal**.
- The CAN transceiver is a WCMCU-230 (SN65HVD230) with Rs hard-wired to GND; wiring Rs to a
  GPIO needs a manual solder joint. Research below.

**WiFi connected in sleep (PEAP).** Modem sleep (radio wakes at DTIM beacons) is a driver
feature and independent of the authentication method; no PEAP-specific blocker was found, but
the combination is not confirmed. Typical ESP32 figures: about 80-145 mA without power save,
15-20 mA in modem sleep, 2-3 mA with automatic light sleep
([Espressif NimBLE power_save README](https://github.com/espressif/esp-idf/blob/v6.0.1/examples/bluetooth/nimble/power_save/README.md),
[Mischianti](https://mischianti.org/esp32-practical-power-saving-manage-wifi-and-cpu-1)).
Manual `esp_light_sleep_start()` drops the association, so staying connected needs automatic
light sleep (`CONFIG_PM_ENABLE` + tickless idle). The precompiled arduino-esp32 libs do not
enable it ([PlatformIO forum](https://community.platformio.org/t/esp32-auto-light-sleep-arduino-idf/13676)),
hence the IDF build. The repo calls `esp_wifi_set_ps` nowhere; the current setting was not
checked. The LoRa radio in continuous receive (about 11 mA) stays the largest consumer anyway.

**BLE advertising in sleep.** The advertising interval is 475-500 ms (`kAdvMin`/`kAdvMax` =
760/800 in `lib/ble_gatt/ble_server.cpp`). On the classic ESP32, light sleep with BLE needs a
32 kHz crystal; the main XTAL only allows modem sleep (14.1 mA vs 1.9 mA with crystal per
Espressif's table). Without the crystal, BLE and light sleep exclude each other on this board.
So in sleep BLE is off and the receiver is woken first (button, sender, LoRa), or BLE stays on
in modem sleep at about 14 mA.

**BLE without a bonded connection (side question).** Status as an encrypted advertising
broadcast is possible only with a shortened status (43 B does not fit 31+31 B) or extended
advertising, which the classic ESP32 probably lacks (not verified). Commands and history need a
GATT connection because a web page cannot send advertising packets. Option: a connection
without BLE bonding, with an application-level challenge-response (nonce from the
receiver, key from the passphrase via PBKDF2 in WebCrypto, AES-GCM and a counter per command).
Cost: a recorded handshake allows offline guessing of a weak passphrase; LE Secure Connections
"Just Works" without bonding underneath still gives ECDH against eavesdroppers (not tested with
Chrome on Android). `watchAdvertisements()` exists only in Chrome. **Decided and implemented
2026-11-30:** application-level authentication only, no BLE pairing; see `docs/ble-app-auth.md`.

**CAN transceiver Rs pin.** SN65HVD230 supply current is 10 mA typical (17 mA max) in normal
mode and 370 uA (600 uA max) in standby, with the receiver still active
([TI datasheet SLOS346O](https://www.ti.com/lit/ds/symlink/sn65hvd230.pdf)). Rs above
0.75 x VCC selects standby (driver off, listen only); below 1.2 V it transmits. Saving is about
9.6 mA at 3.3 V, close to the LoRa receive current. Rs should get a 1-10 kOhm pull-down so it
does not float, and the pin must be low whenever the node transmits. Standby keeps listening, so
a CAN RX wake (GPIO25) still works.

**Rs pin wiring (decided 2026-11-30, GPIO33).** The firmware already drives Rs: HIGH in
listen-only mode, LOW before it switches the TWAI driver to normal mode to send, HIGH again
afterwards (`HeaterCan::install`). `[env:receiver]` now sets `-D CAN_RS_PIN=33`. GPIO33 is no
strapping pin and RTC capable, so `rtc_gpio_hold_en` could keep the level in deep sleep too;
light sleep keeps output levels anyway. The pull-down on the module stays: without firmware
(boot, reset, crash) Rs is low, the driver is on and TXD is held recessive from the first line
of `HeaterCan::begin()`.

1. **WCMCU-230 schematic (user, 2026-11-30):** Rs (pin 8) goes to GND through R1 = 10 kOhm, so
   no trace needs cutting; GPIO33 HIGH costs 3.3 V / 10 kOhm = 0.33 mA. A quick check of
   about 10 kOhm from pin 8 to GND on your module (unpowered) is still worth it. The same
   schematic shows R2 = 120 Ohm between CANH and CANL; it is removed on our module, the
   vehicle bus is already terminated (`docs/hw/wcmcu-230-schematic.png`).
2. Solder a wire from pin 8 (or its pad) to GPIO33 on the TTGO. GPIO33 is on the left header,
   between GPIO32 and GPIO25 (`docs/hw/ttgo-lora32-sx1276-oled-pinout.png`, labelled XTAL32: the 32 kHz crystal pin,
   unused because no crystal is fitted). A 1 kOhm series resistor is optional protection.
3. Flash the receiver. Check in the log and with a scope or multimeter: pin 8 at about 3.3 V
   while idle, near 0 V during a wake frame or a heater command; the command still works.
4. Measure the supply current with the bus asleep, with `CAN_RS_PIN=33` and with `-1`. Expected
   difference about 9.6 mA at 3.3 V minus 0.33 mA for HIGH against the 10 kOhm pull-down
   (datasheet values, not measured).

Until the wire is soldered GPIO33 drives nothing, so flashing earlier is harmless.

**IDF build (`pio run -e receiver`, 2026-11-30).** The only build of sender and receiver since
2026-11-30; flashed and bench-tested (see "Bench results"). Receiver as Arduino 2.0.17 on IDF 4.4.7 (`framework = arduino, espidf`, platform pinned
to espressif32 6.12.0 for all environments). Static RAM 16.5 % (54 028 B; Arduino build 18.5 %),
flash 65.8 % (1 294 069 B of 1 966 080; Arduino build 67.9 %). A clean build takes 7-9 min.

What it needs compared to `[env:receiver]`:

| Item | Why |
| --- | --- |
| `sdkconfig.defaults` | `CONFIG_PM_ENABLE` + tickless idle; BT with NimBLE; `CONFIG_ARDUINO_VARIANT="ttgo-lora32-v1"` (IDF ignores the board variant, `LED_BUILTIN` was missing); WiFi IRAM optimisations off and FreeRTOS in flash (IRAM overflowed by 7 KB); CPU default 240 MHz |
| `CMakeLists.txt`, `src/CMakeLists.txt` | IDF project files; the sources come from there, `build_src_filter` is ignored by IDF |
| `min_spiffs.csv` in the repo root | the IDF build looks for the partition table in the project |
| esp-nimble-cpp 2.6.0 instead of NimBLE-Arduino | NimBLE-Arduino brings its own NimBLE host, which clashes with the IDF one at link time; same C++ API, so `lib/ble_gatt` is unchanged |
| `tools/nimble_cpp_filter.py` | drops `NimBLEStream.cpp` (needs the NimBLE port of IDF >= 5; unused here) |
| `-D CONFIG_NIMBLE_CPP_IDF=1` | esp-nimble-cpp as a PIO library does not see its Kconfig default (2.3.4 failed without it) |
| `-Wno-int-in-bool-context`, `-Wno-error=switch` | warnings that this build treats as errors |

Generated and ignored by git: `sdkconfig.receiver`, `sdkconfig.sender`, `managed_components/`, `dependencies.lock`.

Facts from the generated sdkconfig: `CONFIG_ESP32_RTC_CLK_SRC_INT_RC=y` and
`CONFIG_BTDM_CTRL_LPCLK_SEL_MAIN_XTAL=y`, so automatic light sleep is only possible while BLE is
off (`NimBLEDevice::deinit`). The latest platform (Arduino 3.x / IDF 5.5.5) does not build the
project (`rt::Source::Serial0` conflict).

Next steps on the device: boot log, free heap after PEAP + MQTT (the own sdkconfig changes buffer
sizes), BLE with esp-nimble-cpp (handshake, two phones), then `esp_pm_configure()` with
`light_sleep_enable` and BLE off in the sleep state, and a current measurement against
`[env:receiver]`.

**Quick wins (implemented 2026-11-30, not measured).**

- OLED off with the power state (was: 10 min without input); `OledUi::setPowerSave`
  existed but was never called. The first button press opens the menu and turns the display
  on; there is no "wake only" press.
- CPU at 80 MHz: tried and **dropped** 2026-11-30. The receiver is meant to sleep most of the
  time, so a lower clock saves little there, while it stretches PBKDF2 at BLE start and the
  PEAP handshake and adds timing risk. With automatic light sleep (IDF build) the power manager
  lowers the clock in idle by itself. The CPU stays at 240 MHz.
- BLE advertising 1.0-1.05 s (was 475-500 ms). The PWA waits up to 8 s for an advertisement.
- WiFi modem sleep: already on. arduino-esp32 2.0.17 sets `WIFI_PS_MIN_MODEM` by default and
  BLE coexistence requires it; no change.
- MQTT cadence: left as is (on change at most every 10 s, else 60 s). WiFi stays connected, so
  publishing less saves little; revisit with a sleep design.
- Build (espressif32 6.12.0): receiver RAM 18.4 %, image 1 339 296 bytes (68.1 % of the app
  slot); native tests pass.

## WiFi connect and recovery

Status 2026-11-29. Framework: arduino-esp32 2.0.17 (PlatformIO package
`framework-arduinoespressif32` 3.20017, platform espressif32 6.12.0) on ESP-IDF 4.4.7. Code:
`lib/common/wifi_manager.cpp`, pure logic and tests in `lib/webasto_core/wifi_select.h` and
`test/test_wifi_select/`.

**What went wrong before.** After the first failed PEAP attempt every further attempt ended
after about 0.2 s with `status 4, reason 0`. These were not real attempts: `WiFi.status()`
is a latched value that the core sets from the last disconnect event (`WiFiGeneric.cpp`,
`_eventCallback`: reason 202 or 203 → `WL_CONNECT_FAILED`, 201 → `WL_NO_SSID_AVAIL`). It is
not reset by `WiFi.begin()`, so the state machine saw the old `WL_CONNECT_FAILED` at once and
gave up. "reason 0" only meant that no disconnect event had arrived yet for the new attempt.
A second problem: `esp_wifi_sta_wpa2_ent_enable()` stays on after a PEAP attempt and makes the
driver skip PSK APs in the connect scan ("AKM mismatch"), so PSK networks then fail with 201
although the scan sees them ([esp32.com t=27639](https://esp32.com/viewtopic.php?t=27639),
[esp-idf #14636](https://github.com/espressif/esp-idf/issues/14636)).

**Reason codes** ([ESP-IDF 4.4 Wi-Fi guide, reason codes](https://docs.espressif.com/projects/esp-idf/en/v4.4.8/esp32/api-guides/wifi.html)):

| Code | Name | Meaning with PEAP |
| --- | --- | --- |
| 1 | UNSPECIFIED | generic; the core also maps reason 0 to 1 |
| 2 | AUTH_EXPIRE | no 802.11 auth response (AP busy or out of range) |
| 15 | 4WAY_HANDSHAKE_TIMEOUT | EAP succeeded, but no key handshake (wrong PMK) |
| 23 | 802_1X_AUTH_FAILED | RADIUS rejected the credentials |
| 39 | TIMEOUT | sent by the AP: the EAP exchange timed out (RADIUS slow or unreachable, client not answering, or the AP/RADIUS ignores a client it has blocked) |
| 201 | NO_AP_FOUND | the target AP was not found in the connect scan |
| 202 / 203 | AUTH_FAIL / ASSOC_FAIL | AP refused authentication / association |
| 204 | HANDSHAKE_TIMEOUT | key handshake timeout |
| 205 | CONNECTION_FAIL | ESP-specific, connection failed |

Enterprise controllers exclude a client MAC after repeated 802.1X failures: Cisco WLC "client
exclusion" after 3–4 failures, by default for 60 s (180 s from AireOS 8.5, often configured up
to 300 s or longer) ([Cisco](https://www.cisco.com/c/en/us/support/docs/lan-switching/8021x/214466-802-1x-client-exclusion-on-an-aireos-wlc.html)).
RADIUS servers may additionally lock the account after several failed logins. The firmware therefore backs off instead of retrying every few seconds.

**Clean reset between attempts.** After every failed attempt the manager calls
`esp_wifi_disconnect()`, `esp_wifi_sta_wpa2_ent_disable()` and `esp_wifi_stop()`, waits 500 ms
in a separate state (no `delay()`), then `esp_wifi_start()`. STA_STOP/STA_START reset the
latched status to `WL_DISCONNECTED`. An attempt ends only on a disconnect event of that attempt
or the timeout (PEAP 20 s, PSK 12 s). `WiFi.mode(WIFI_OFF)` and `WiFi.disconnect(true)` are not
used: in this core mode(OFF) calls `esp_wifi_deinit()` (`espWiFiStop` → `wifiLowLevelDeinit`),
which produced "wifi:timeout when WiFi un-init" earlier. `WiFi.persistent(false)` keeps the
driver config in RAM, so `WiFi.begin()` no longer writes SSID and password to NVS each time.

**Back-off** per network after consecutive failed attempts (reset on success): PEAP 10, 30,
60, 120, then 300 s; PSK 5, 15, 30, 60 s. While one network is in back-off another visible one
is tried at once (the ESP-IDF guide recommends a reconnect counter with growing delays, see
"Wi-Fi Reconnect" in the guide above).

**Fast reconnect.** The AP that worked last (network index, BSSID, channel) is kept in RAM, in
`RTC_NOINIT` memory (survives `esp_restart`, watchdog, panic and deep sleep; not power-on or an
EN-pin reset) and in NVS (namespace `wifi`, key `ap`, written only when it changes). Each copy
carries magic, version, CRC-32 and a hash of the SSID; anything else is ignored. On boot the
cached AP is tried directly without a scan; on failure the cache is dropped and the normal scan
path follows without a back-off. Note: `WiFi.begin(ssid, WPA2_AUTH_PEAP, ..., channel, bssid)`
in this core ignores channel and BSSID (it ends in `WiFi.begin(ssid)`), so the manager makes the
`esp_wifi_sta_wpa2_ent_*` calls itself and then `WiFi.begin(ssid, nullptr, channel, bssid)`.
Caching BSSID and channel saves the 2–4 s scan
([example](https://www.wavtron.in/blog/esp32-deep-sleep-battery-life)); measured here: fast
path 1.2 s from `WiFi.begin` to IP on HomeNet.

**PEAP session resumption / PMK caching.** IDF 4.4 has no API to switch enterprise PMK caching
(`esp_supplicant_disable_pmk_caching()` exists only in IDF 5.x,
[esp_wpa.h](https://sourcevu.sysprogs.com/espressif/esp-idf/files/components/wpa_supplicant/esp_supplicant/include/esp_wpa.h)),
and a PMKSA would not survive a reboot anyway. Not worth pursuing on this core; the full EAP
exchange with the fast path already takes about 1 s.


## Bench results (2026-11-30, TTGO receiver, IDF 4.4.7, no current measurement yet)

- `esp_pm_configure` needs `min_freq_mhz` equal to the crystal (`rtc_clk_xtal_freq_get()`, 26 MHz on
  the TTGO); a fixed 40 returned `ESP_ERR_INVALID_ARG`.
- Proof of sleep: the CPU cycle counter stops in light sleep, `esp_timer` does not. In Sleep the mean
  CPU clock is 27 to 30 MHz over 10 s windows (awake: 240 MHz), so the CPU sleeps most of the time.
  `CONFIG_PM_PROFILING=y` and the power task print the PM lock table and mode times.
- Task load in Sleep (per-task run time, `CONFIG_FREERTOS_GENERATE_RUN_TIME_STATS`, printed every 10 s):
  with the task floor at 100 ms the CPU slept 67 % of the time, `rtos0` held CPU_MAX 22 %. Floor 500 ms:
  76 % asleep, CPU_MAX 14 %, APB_MAX 10 % (the WiFi lock). The tasks themselves use little: per 10 s the
  WiFi task 305 ms, BLE task 237 ms, powerTask 141 ms (mostly the statistics print itself), netTask 34 ms,
  everything else under 10 ms. The rest is interrupts: WiFi beacons (DTIM 1, AP beacon interval
  102.4 ms, so a wake every 100 ms) and the UART output of the statistics.
- WiFi `WIFI_PS_MAX_MODEM` (set on GOT_IP in `wifi_manager.cpp`; the default `MIN_MODEM` wakes for every
  DTIM beacon, about every 0.1 s): 82 % of the time in light sleep (was 76 %), WiFi lock held 4 %
  (was 17 %), mean CPU clock 14 MHz over 10 s (was 37 to 44 MHz). An MQTT command still woke the
  receiver within about a second.
- The statistics are behind `RX_POWER_STATS` (bench flag in `platformio.ini`): the print itself costs
  wake time, so leave it off when measuring current. `RX_POWER_STATS` and the three bench timers
  must come out of `platformio.ini` for normal use.
- **ULP:** not worth it for `powerTask`. In Sleep it costs about 14 ms per second including the
  statistics print. The ULP (ESP32, an FSM/RISC-V-less coprocessor, 8 KB RTC memory, no WiFi or SPI
  access) could only watch GPIO or ADC levels; the real wake sources (LoRa DIO0, button, CAN RX, the
  WiFi/MQTT link) are already level or interrupt wakes of the light sleep. A ULP only pays off in deep
  sleep, which the receiver cannot use (WiFi/MQTT must stay associated, decision 2026-11-30).
- Wake sources tested: LoRa packet (DIO0), MQTT command (over the associated WiFi), timer (passive
  window, `RX_PASSIVE_INTERVAL_MS` shortened for the bench), CAN RX (a passive window starts at the first
  dominant bit; seen right after boot, source not confirmed). The wake reason is logged with every
  state change (`lora= button= cmd= ble= canRx= timer=`).
- Build-time BLE key: `tools/ble_key.py` derives K from `BLE_PASSPHRASE` (same salt and iterations as
  `ble_session.h`), the device skips PBKDF2. Sender boot to BLE advertising: 2 s (was 12 s).


## Current measurement 2026-12-01 (bench, 5 V USB)

**Setup.** Receiver powered from the PC USB port (CP2102 enumerated, serial open), 1.5 Ohm shunt
in the 5 V line. Hantek 6022BE, CH1 before and CH2 after the shunt, both against the common ground
(the receiver shares the PC ground, so the probe ground cannot sit on the shunt). Probes x10, 1 V
range (+-10 V at the tip), 100 kS/s, gapless captures up to 160 s from the h6022 app
(`tools/current_profile.py grab/stats`; I = (CH1 - CH2 - 75 mV) / 1.5 Ohm, the 75 mV come from a
calibration with both tips on the same node). x1 does not work: 5.2 V clips the +-5 V range.
On the bench the CAN transceiver (WCMCU-230) and the DS18B20 are **not connected**; their share is
still to be measured.

**Accuracy.** One ADC code is 79 mV at the tip, 53 mA through the shunt. The noise (about 0.3
codes) dithers, so means over seconds are usable, but CH1 sits 90-97 % of the time on one code at
low current and the offset itself is about one code. Absolute values below 60 mA: about +-15 mA. Differences inside one capture (same
supply level): about +-3 mA. Recordings: `~/h6022-recordings/2026-12-01-receiver/*.npz`
(ch1, ch2, fs), plots in `docs/img/power/`.

Firmware: first the as-found build (version not read, with `RX_POWER_STATS`), then HEAD aeec07a
plus the `gpio` log level fix without `RX_POWER_STATS`; bench timers (`RX_ACTIVE_IDLE_MS` 60 s,
`RX_PASSIVE_INTERVAL_MS` 120 s).

| State | Current (5 V) | Power | Notes |
| --- | --- | --- | --- |
| Active | 138-150 mA | 0.70-0.75 W | OLED on, BLE advertising, WiFi, LoRa RX; CPU stays at 240 MHz, no light sleep at all (`[power] awake: mean CPU 240.0 MHz`) |
| Sleep | 41-42 mA | 0.21 W | 1 ms floor 32-38 mA; 3.4 % of the time above 100 mA |
| Sleep, ESP32 held in reset (EN low via RTS) | 36-40 mA | | four runs; in the run that started from Sleep 37.8 mA against 40.9 mA Sleep in the same capture. The ESP32 incl. WiFi is a small part of Sleep, about 0-8 mA (SX1276 and OLED reset pins float while EN is low, so their state is not certain) |
| Passive window | 87 mA for 6-7 s | | CAN driver on, CPU awake; about 0.3 C per window, negligible at 2 per day |
| Boot | about 2 s to Active | | bootloader 80-90 mA for 1.5 s, WiFi/PEAP peaks up to 390 mA (1 ms mean) |
| LoRa status reply, TX auto (low power, rssi -35) | +7 mA for 1.65 s | | SF12, 27 bytes; about 12 mC |
| LoRa status reply, TX 2 dBm (`txpower min`) | below +5 mA | | not resolvable against the Active noise |
| LoRa status reply, TX 20 dBm (`txpower power`) | +84 mA for 1.65 s | | 225 mA total in Active, about 140 mC per reply (`docs/img/power/tx20.png`) |
| LoRa status reply, TX 10 dBm | +14 mA for 1.65 s | | about 23 mC; 3 s from sender query to reply = 1.16 s + 1.65 s airtime + 80 ms turnaround |

As-found build with `RX_POWER_STATS` and the per-second `gpio: GPIO[35]` INFO line (each
`analogReadMilliVolts`) against the clean build: 44.6 vs 43.8 mA with one passive window in 160 s,
within the error (two builds, not one flag).

**Sleep in detail** (`docs/img/power/sleep_clean_160s.png`):

- WiFi `WIFI_PS_MAX_MODEM` wakes every 307 ms (3 x 102.4 ms beacon interval) for about 6 ms at
  about 150 mA: 0.9 mC each, about 2-3 mA on average. That is most of the ESP32 share.
- **CP2102 measured:** with `power/control = auto` and the port closed the CP2102 suspends
  (`runtime_status suspended`): Sleep drops from 37 to **19-20 mA** in the same capture (resume by
  opening the port). So about 18 mA are the CP2102 (datasheet 20 mA typ). In the car (no USB host)
  Sleep is therefore about 19-20 mA.
- **OLED** (temporary test build cycling the SSD1306 in Sleep, CP2102 suspended, same capture):
  off as today (`0xAE`, charge pump on) 19-20 mA, off with charge pump off (`0x8D 0x10`) 18.6 mA,
  on with the last frame 55.6 mA, on all white 58.5 mA. The standby works; the charge pump costs at
  most about 1-2 mA (at the resolution limit). Since 2026-12-01 `OledUi::setPowerSave` also switches the charge pump off
  (and on before 0xAF); checked: Active after a LoRa wake is back at 142 mA, so the display lights. A lit OLED costs **about 35 mA**, a quarter of Active.
- The other about 38 mA (CP2102 active) are drawn with the ESP32 off. Not separated by measurement; datasheet
  candidates: CP2102 enumerated 20 mA typ, 26 mA max, suspended 80 uA (CP2102/9 datasheet rev 1.8,
  table 3), SX1276 continuous RX about 11 mA, the 3.3 V regulator. In the car the CP2102 sees no
  USB host and should be suspended, so Sleep there is expected around 20 mA (estimate, to verify).
- After every Active -> Sleep the receiver enters a passive window at once with `canRx=1`: on the
  bench no transceiver is connected, so the CAN RX pin (GPIO25) floats and the level wake fires.
  30 min hold-off afterwards; 7 s at 87 mA after each Active phase. Not expected in the car.
- Unexplained: about 9 mA less for 1.8 s right before a LoRa packet arrived
  (`docs/img/power/wake_tx10_zoom.png`, t = 7.9-9.8 s), and once a 1.5 s dip to about 10 mA in a
  quiet Sleep. Possibly the SX1276 state around TX/RX; not resolved.

**Wake by LoRa** (sender boot query, `docs/img/power/wake_tx10_zoom.png`): RxDone wakes the CPU,
about 0.4 s at 67-74 mA, then Active at about 157 mA settling to 143 mA. The status reply (10 dBm)
is on air from RxDone for 1.65 s, so both steps include about +14 mA TX. From packet to Active
about 0.5 s.

**Other findings**

- The serial console does not work in Sleep: when the PM lowers the APB clock the UART baud rate
  is wrong, output is garbled and input (`txpower ...`) is lost. Commands only in Active.
- Opening the receiver port without the debug server (pyserial, `stty`) resets the board (DTR/RTS).
- The sender goes to deep sleep about 35 s after boot and then ignores serial commands; its boot
  sends a query, so a sender reset is the simplest LoRa stimulus.

**Per day** (Sleep 41 mA plus one Active phase of 10 min per use, at 12.6 V with a buck converter
of 85 %): Sleep 208 mW -> about 19 mA at 12 V, 0.47 Ah per day; each use adds about 17 mAh at 5 V
(about 8 mAh at 12 V). With the CP2102 suspended (car) Sleep is 19-20 mA, roughly 0.23 Ah per
day at 12 V. Estimates from bench
values; the 12 V side was not measured.

**Levers, by size**

1. Active (140 mA) is 7 x Sleep in the car and the CPU never sleeps there; about 35 mA of it is the
   lit OLED. A display timeout inside Active (for example 30-60 s after the last input) would cut
   Active to about 105 mA. 10 min Active after every use
   costs as much as about 34 min of Sleep (bench) or about 70 min (car, 20 mA). Shorter `activeIdleMs` or light sleep in Active (BLE without 32 kHz
   crystal prevents it) would pay off most for frequent use.
2. The board, not the ESP32, dominates Sleep: SX1276 continuous RX (about 11 mA) is the largest
   car-relevant part; duty-cycled RX (CAD, long preamble) is the remaining big step.
3. (Bench only) the floating CAN RX pin wakes a passive window after each Active phase.
4. The ESP32 share in Sleep is small (about 0-8 mA); further WiFi tuning probably brings little.
5. Still to measure: the CAN transceiver (Rs standby vs. normal) and the DS18B20 once connected.

**Next measurements:** a floating supply without USB to the PC (probe ground on the shunt, x1,
0.5 V range: a few mA per code) to resolve Sleep properly and the CP2102 share; the 12 V input in the car;
CAN transceiver and DS18B20 once connected.

### Sender (2026-12-01, same setup, shunt in the sender's USB line)

Bench timer `SENDER_DEEP_SLEEP_MS` 30 s (default 3 min). Plot: `docs/img/power/sender_cycle_suspend_90s.png`,
recordings `~/h6022-recordings/2026-12-01-sender/`.

| State | Current (5 V) | Notes |
| --- | --- | --- |
| Boot | about 1.5 s at 70-100 mA | peak about 300 mA (1 ms mean) when the radio/BLE start |
| Active (after a wake, until deep sleep) | 145-160 mA for about 34 s | OLED on, BLE advertising, LoRa RX, CPU at 240 MHz; about 5.4 C = 1.5 mAh at 5 V per use |
| Deep sleep, CP2102 active | 15-30 mA | the CP2102 (about 18 mA) dominates |
| Deep sleep, CP2102 suspended | below the resolution (reads 3-10 mA, +-15 mA) | both channels sit 95-100 % on one code; the steps in the plot follow CH1 code changes (supply drift), not the load |

- The real deep sleep current of the sender (ESP32 deep sleep, SX1276 sleep, OLED off, regulator,
  CP2102 suspended: datasheet sum well below 1 mA) needs a uA/mA meter in series or a larger shunt;
  the 8-bit scope with 1.5 Ohm cannot see it.
- Opening the sender's serial port wakes it from deep sleep, even without a reset (DTR/RTS glitch on
  GPIO0, the wake pin).
- For a battery-powered sender the active phase dominates: 34 s at about 155 mA per use. Shorter
  idle-to-sleep and the OLED (about 35 mA lit, see the receiver) are the levers.

### Battery life: 18650 (2.5 Ah) and vehicle battery, 2026-12-02

Basis: the measurements above, car values (CP2102 suspended): Sleep 20 mA, Active 140 mA with the OLED
lit, 105 mA with the OLED off, all at 5 V. "Direct": the cell feeds the 5 V board through the linear
regulator, so cell current = board current. "Boost": a 5 V step-up converter at 85 %, cell current
about 1.6 x. 85 % of 2.5 Ah (9.25 Wh nominal) is usable. CAN transceiver and DS18B20 are not connected on
the bench and not included; expect at most about 1 mA more in Sleep. An active climate session holds
the receiver in Active the whole time (`heaterBusy`), so the 8 h are Active.

**Receiver**

| Scenario | Per day (5 V) | 18650 direct | 18650 with boost |
| --- | --- | --- | --- |
| Car parked, not used (Sleep) | 480 mAh | 4.4 days (nominal 5.2) | 2.8 days (nominal 3.3) |
| Climate mode 8 h per night, OLED lit (before 2026-12-02) | 1440 mAh | 1.5 days (1.7) | 0.9 days (1.1) |
| Climate mode 8 h per night, OLED off after 30 min | 1160 mAh | 1.8 days (2.2) | 1.1 days (1.35) |
| Climate mode, receiver sleeping between events (estimate, ~35 mA, not built) | about 600 mAh | 3.5 days (4.2) | 2.2 days (2.6) |

Vehicle battery (12 V, buck converter 85 %): parked 0.235 Ah per day (about 10 mA), one climate night
0.57 Ah with the OLED timeout (0.71 Ah without). A cheap buck module draws 3-10 mA itself (general figure,
not measured) and would double the parked figure; a converter with a low quiescent current matters most.
Heater and its fan draw far more than the receiver at night; not measured here.

**Sender** (not a 8 h device: about 34 s Active per use, about 1.5 mAh at 5 V): the life depends only on
the deep sleep current, which the 8-bit scope cannot resolve. 5 uses per day on a 2.5 Ah cell: about
250 days at 0.05 mA, 68 days at 1 mA, 17 days at 5 mA (a board with an AMS1117 regulator draws about 5 mA,
general figure, not checked on this board). To measure: multimeter in series with the cell, no USB.

**Receiver levers, biggest first:** (1) Active in climate mode (78 % of the day); (2) the LoRa receiver
in continuous RX (about 11 mA of the 20 mA Sleep, duty-cycled RX estimated to halve it, not measured);
(3) OLED in Active.

**OLED timeout in Active (2026-12-02).** The OLED goes dark 30 min after the last button press, routed
command, LoRa request or the start of Active (`RX_OLED_IDLE_MS`, `src/receiver/power_task.cpp`), and
lights up on the next of these. Active falls from about 140 to about 105 mA after that. Checked on the
bench with a 20 s timeout: `[power] display off`, then a sender query lights it again. A running climate
session or heater does not by itself keep the display lit.

### Climate mode in Sleep (2026-12-02, built and unit-tested, not yet flashed or tried in the car)

Decision of 2026-11-30 ("an active climate session holds Active") is reversed, because it kept the receiver
at about 140 mA for the whole session (8 h = 1120 mAh per night) instead of about 20 mA.

- `heaterBusy()` in `power_task.cpp` no longer includes `climateActive`. ctrlTask keeps running in Sleep
  (loop floor 500 ms), the DS18B20 is read every 5 s as before and the controller runs on each pass.
  Heating, RunOn, Ventilating and any heater request in flight (`h.busy()`) still hold Active.
- The controller only started with a trusted phase (`phaseTrusted` = a 0x3E5 status younger than 3 s). With the
  bus asleep that is never true, and nothing woke the bus before a start (`wantWake` only runs while the heater
  is already Heating or RunOn). New output `ClimateOutput::requestBusWake`: too cold, nothing blocks, phase
  unknown or assumed -> one heater `Wake` request (source Climate, result ignored by the router), then the
  next passes see the fresh status and start. Retried no sooner than 15 min (`busWakeRetryMs`), at once if
  the mailbox was busy.
- `Ctx::climateWakeCount` wakes powerTask like a command, without counting as user activity (OLED stays
  dark).
- Tests: 7 new cases in `test/test_climate` (wake when cold and untrusted, one-shot with retry pause, start
  follows a trusted phase, no wake when warm/disabled/error/busy/unhealthy/running/in pause, immediate retry
  when not sent, Unknown phase). All 330 native tests pass.
- Not verified, needs the car: that a Heat request on a sleeping bus works after our own Wake (the 3 s
  "request waits for our own wake" path in `HeaterCan::startPending`), and the real current over a night.

### Corrections and BLE/OLED follow-up measurements (2026-12-02)

**1. The Active figures of 2026-12-01 include the CP2102.** Every Active measurement of 2026-12-01 ran
with the serial port held open by the debug server, so the CP2102 drew about 18 mA. Only the Sleep
figures were repeated with the CP2102 suspended. The "car" tables above (battery life, per-day
consumption) combine a car Sleep of 20 mA with a bench Active of 140 mA. Cleaned up, Active in the car is
about 18 mA lower than the 138-150 mA quoted above, i.e. roughly 120-130 mA. The 8 h climate lines in
the battery table that assume 140 mA are therefore about 13 % too high; they only apply to the old
firmware anyway (climate mode held Active until the sleep variant of 2026-12-02).

**2. The OLED costs 5-35 mA, depending on the page, not a constant 35 mA.** The Sleep test of 2026-12-01
lit the panel with the last frame (a large-font page) and with an all-white frame: +36 and +39 mA. In
Active, the capture of 2026-12-02 (20 s timeout build, port open) shows 139 mA before Sleep (display
already off), 121 mA 15-30 s after a LoRa wake (display off again) and 147 mA in the first 5 s after the
wake, which also contains the LoRa reply, the BLE start and the lit display. The panel share in Active is
not separated cleanly (about 5-25 mA at the resolution of this setup). The claim "Active falls from 140 to
105 mA after the timeout" is **not supported**; the timeout still helps, by an amount that depends on the
page on screen.

**3. BLE in Sleep costs the whole Sleep advantage** (test build with `bleWanted` kept on in Sleep, CP2102
suspended): 135-142 mA, no step at the Active -> Sleep transition. The BT controller runs from the 26 MHz
main crystal (no 32 kHz source on this board) and holds the PM lock, so the CPU stays at 240 MHz
(`mean CPU 240.0 MHz` in Sleep). BLE advertises (`Webasto-RX-89CA`, -46 dBm) and a connection with
handshake works from this state (connect 2.8 s, handshake 0.35 s), after which the receiver goes Active as
designed. Conclusion: BLE stays off in Sleep. The estimate of 30-35 mA in an earlier note was wrong.

Recordings: `~/h6022-recordings/2026-12-02-ble-sleep/`, `~/h6022-recordings/2026-12-02-receiver/`.
