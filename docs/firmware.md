# Firmware behaviour

What the firmware decides on its own: which builds exist, how the receiver and sender are structured, when the climate controller starts the heater, when the receiver transmits, what the menus and displays do, and which build options change that. Packet layouts, radio settings, sleep, BLE, MQTT, W-BUS and CAN details have their own documents and are linked, not repeated.

## Roles and builds

`default_envs` in `platformio.ini` is `sender`. The environments `sender`, `receiver`, `receiver_wbus` and `receiver_dummy` are ESP-IDF builds (`framework = arduino, espidf`) and build without WiFi (section Build without WiFi). `src/CMakeLists.txt` takes the sources from the build directory name: `sender` builds `src/sender`, every other IDF environment builds `src/receiver`. Build details: [power.md](power.md), section ESP-IDF build.

| Environment | Board | What it is |
|---|---|---|
| `sender` | TTGO LoRa32 | Handheld unit. Sends commands over LoRa, shows the last received status, optional BLE bridge. Extends `[env:receiver]` (libraries, partitions, scripts) and sets `DEVICE_ROLE_SENDER` on top of the flags every IDF environment shares (`[idf]` in `platformio.ini`). |
| `receiver` | TTGO LoRa32 | Vehicle unit. Talks to the heater over CAN (TWAI, 100 kbit/s), reads the DS18B20, runs the climate controller, serves LoRa and BLE. |
| `receiver_wbus` | TTGO LoRa32 | Receiver with `HEATER_TRANSPORT_WBUS=1`: W-BUS on `Serial2` (TX 17, RX 25) instead of CAN. It builds on IDF 6.1.1 (CI) but has not run since the move to ESP-IDF. See [wbus.md](wbus.md). |
| `receiver_dummy` | generic 4 MB ESP32 dev board | Receiver image with a 4 MB partition table (`partitions_4mb.csv`, two 1.7 MB app slots, no history partition) for development without a real board. LoRa, CAN and the heater are absent, BLE, the setup and the update over BLE work. The image fills 46 % of an app slot. It is not a release target. Upload port is auto-detected. |
| `simulator` | ESP32 DevKit | Bench emulation of a heater on W-BUS for the W-BUS receiver, a plain Arduino build of `src/simulator`. See [wbus.md](wbus.md). |
| `wbustest_receiver`, `wbustest_simulator` | TTGO, DevKit | Exchange the text `HELLO` over the W-BUS UART pins (`src/wbustest`). |
| `loratest` | TTGO LoRa32 | Standalone LoRa link test without protocol or encryption (`src/loratest`). See [radio.md](radio.md). |
| `cansniffer` | LOLIN ESP32-S2 mini | GVRET CAN sniffer for SavvyCAN, listen-only (`src/cansniffer`). See [can/webasto.md](can/webasto.md). |
| `cansniffer_tx` | LOLIN ESP32-S2 mini | The sniffer built with `CAN_ALLOW_TX=1`. Transmit is also off at run time until `tx on`. |
| `cansniffer_bap` | LOLIN ESP32-S2 mini | `cansniffer_tx` plus `SNIFFER_BAP=1`: the BAP test FSG that sends on 0x66F. Bench experiment with a spare cluster, see [can/komfort.md](can/komfort.md). |

## Task architecture

### Receiver

`setup()` in `src/receiver/main.cpp` installs the heater transport first (so the TWAI TX pin is recessive early), starts the tasks, then deletes the Arduino `loopTask` to return its 8 KB stack. Every piece of hardware has exactly one owner task. Higher priority numbers run first.

| Task | Core | Priority | Stack in bytes | Period | Owns |
|---|---|---|---|---|---|
| `canTask` | 1 | 5 | 3072 (`kStackCan`) | 10 ms, 100 ms while suspended | TWAI driver, CAN command FSM (CAN build); parks the driver while the bus is silent ([power.md](power.md)) |
| `wbusTask` | 1 | 4 | 6144 (`kStackWbus`) | 10 ms | `Serial2` (W-BUS build) |
| `loraTask` | 1 | 4 | 5120 (`kStackLora`) | 10 ms | SX1276 and SPI |
| `ctrlTask` | 1 | 3 | 6144 (`kStackCtrl`) | 100 ms | DS18B20 (OneWire), NVS, battery ADC, climate controller, command router |
| `bleTask` | 0 | 2 | 8192 (`kStackBle`) | 100 ms | NimBLE server API, Victron scan results (`src/receiver/victron_scan.cpp`) |
| `bulkTask` | 1 | 2 | 4096 (`kStackBulk`), 8192 for an update (`kStackBulkOta`) | event driven, 5 ms poll | BLE bulk transfer and update over BLE: CRC, inflate, SHA-256, OTA slot writes; exists only while a transfer is open; the sender runs the same task from `lib/common/bulk_task.cpp` ([ble.md](ble.md), section Bulk transfer) |
| `powerTask` | 0 | 2 | 3072 (`kStack` in `power_task.cpp`) | 200 ms | Power state, light sleep, wake sources |
| `uiTask` | 1 | 1 | 4096 (`kStackUi`) | 20 ms | OLED (I2C), button, LED, serial console |

Stack sizes are in `lib/rt/task_stacks.h`. They come from the high-water marks that `loraTask` logs every 60 s (`[rt] stack <task>: min free ...`), with about 2 KB left above the highest peak seen. The header comment of `src/receiver/main.cpp` lists every task except `powerTask`. Sleep behaviour of the tasks: [power.md](power.md).

CAN diagnostics of the receiver: `canTask` never prints. It pushes events into a queue (`IHeater::popLog`, capacity 32, the newest event is dropped when full) and a counter snapshot (`IHeater::diag`). `ctrlTask` prints them as `[can]` lines: driver install result, every transmitted frame, `TX ACKed` or `TX FAILED` per frame, the TWAI error counters when normal mode ends, bus awake and silent edges, and bus-off alerts. `ctrlTask` also logs every routed command (`[ctrl] command`), heater results, climate status changes with the inputs that decide them (`[climate]`), bus wake and start requests, and phase and bus changes (`[heater]`). The serial commands `status`, `can` and `can wake` are in [radio.md](radio.md), section Sender console. `NimBLE` logs are at WARN, because one INFO line per notify every 5 s fills the buffer.

Data flow:

- Sources (button menu, LoRa, BLE) push `rt::Command` into `cmdQueue` (capacity 8). `ctrlTask` is the only consumer.
- `ctrlTask` routes commands to the heater with `heater::submit()`. The heater holds one request at a time and returns false while busy. Its results come back through an event queue (capacity 4) and `ctrlTask` forwards each result to the queue of the source that asked (`loraEvents`, `bleEvents`, `netEvents`, capacity 8 each). A full queue drops the event and counts it. Menu and climate events have no consumer and are counted as unrouted.
- `ctrlTask` is the only writer of the `SystemSnapshot` (`rt::SnapshotBuffer`, a seqlock). All other tasks read it wait-free and keep their last good copy when a read fails.
- LoRa TX power requests (menu, serial, BLE) go through `txPowerQueue` (capacity 4) to `loraTask`, the only owner of the radio. The answer comes back through `txPowerDone`.

### Sender

The sender has no task per hardware. The main loop (`senderLoopOnce()` in `src/sender/main.cpp`, on the Arduino `loopTask`) does one pass of LoRa receive, serial, button, BLE commands, TX power, command job, range test, keep-alive, deep sleep, battery and OLED, and never waits. The OLED refresh runs every 250 ms, every 50 ms while the menu is open. With `ENABLE_BLE` a second task, `bleTask` (core 0, priority 2, stack `kStackBleSender` 8192, period 100 ms, 10 ms while a bulk transfer is open), owns the NimBLE API. It shares data with the main loop through one snapshot buffer and two queues (`src/sender/sender_ble.h`). The core, priority and stack of the sender `loopTask` are not set in this repository. The comments in `sdkconfig.defaults` and `src/receiver/main.cpp` give core 1 and 8 KB (`CONFIG_ARDUINO_LOOP_STACK_SIZE`).

### Rule against blocking

Application code in `src/sender` and `src/receiver` calls no `delay()`. Periodic work uses `rt::LoopTimer` (`vTaskDelayUntil`, drift free). Queues use timeout 0. The exceptions sit in library code:

- `twai_transmit()` waits up to 20 ms for a free TX slot (`HeaterCan::send`).
- `LoRaLink::enableInterrupt()` waits 10 + 50 + 50 ms once at start.
- `WBusSimple` (W-BUS build) waits 1000 + 50 + 50 ms for the break before the first command and polls with `delay(1)`. `wbusTask` exists to absorb that.
- `canTask` calls `vTaskDelay` (100 ms) while the CAN driver is suspended for light sleep.

## Command routing

`CommandRouter` (`src/receiver/command_router.cpp`) sits between `cmdQueue` and the heater.

- A Heat or Stop that arrives while the heater is busy is parked, one request at most. A parked Heat is retried every tick and answered Busy after 10 s (`kRetryMs`).
- A parked Stop is never dropped. The source gets one pending notice after 10 s, and the router keeps retrying. While a Stop is parked, a newer Heat is answered Busy and the climate controller cannot start the heater. A newer Stop replaces any parked request.
- A Stop that the heater accepted ends the climate session. A Stop that is still parked does not, so the session keeps managing the heater until the Stop goes through.
- `ClimateSet` stores the target and duration (a 0 keeps the stored value), clamps them and starts a new session. `ClimateOff` ends the session and does not touch the heater.
- A Query from any source other than LoRa requests an immediate status packet. A LoRa Query is answered by its own result. A Query a person asked for (receiver menu, BLE, and the LoRa kind `QueryWake` that the sender menu and the app send) also wakes a sleeping vehicle bus (`CmdKind::Wake`, a neutral 0x5D3) and then sends the fresh values as a second status. The answer to the Query itself does not wait for the wake, because the sender retries after 5 s. The sender keep-alive is a plain `QueryStatus` and never wakes the bus. A busy heater or an awake bus gets no wake, and a wake is never retried.

## Climate controller

`wh::ClimateController` (`lib/webasto_core/climate_controller.cpp`) is a pure step function that `ctrlTask` calls every 100 ms. It only ever requests a start. It never switches the heater off. When the session time is over it disables itself and leaves a running heater alone.

Inputs are the DS18B20 interior temperature, the heater phase and error code, the board battery voltage (Victron record, W-BUS build: heater supply) and the transport health. The DS18B20 is the only device on its bus. The driver addresses it with SKIP ROM, does no ROM search and ignores the scratchpad CRC, so clones with a bad CRC work. It is read every 5 s (`kPeriodMs`, 800 ms conversion, the resolution the sensor is set to, 12 bit by default). The filter (`ds18b20_filter.h`) accepts -40 to 60 degC, takes the median of 3 and smooths with an EMA of 0.3. The value is valid after 2 good samples and becomes invalid after 3 failed reads in a row or when the last good sample is older than 60 s.

Settings and timing, all in `ClimateSettings` and `ClimateParams`:

| Item | Value | Constant |
|---|---|---|
| Target | 10 to 24 degC in whole degrees, default 20 | `ClimateSettings::targetC` |
| Session duration | 10 to 480 min, default 120 | `ClimateSettings::durationMin` |
| Start condition | interior at least 0.5 degC below target, compared in 0.1 degC | `hyst_dC` = 5 |
| Pause after a run ends or a Stop | 120 s | `CLIMATE_MIN_PAUSE_MS` / `minPauseAfterOffMs` |
| Pause after an early external stop | 60 min | `externalOffPauseMs` |
| Run counts as an early external stop below | 25 min, only in an active session, when the firmware sent no Stop and an Off phase was seen since boot | `externalOffMinRunMs` |
| Time for the heater to report Heating after a start was accepted or requested | 90 s | `startConfirmMs` |
| Failed starts until the session latches `Failed` | 3 | `maxFailures` |
| Back-off after the first and second failed start | 2 min, 5 min | `backoffMs[0]`, `backoffMs[1]` |
| Invalid interior sensor before `SensorFault` | 5 min | `sensorInvalidGraceMs` |
| Board battery lockout on, off | below 11500 mV, above 11800 mV | `lowBoard_mV`, `lowBoardRecover_mV` |
| Age after which the board battery voltage is ignored | 5 min (Victron), 10 min (W-BUS supply) | `kSolarMaxAgeMs`, `kBoardMaxAgeMs` in `heater_types.h` |
| Wait before the next bus wake request | 15 min | `busWakeRetryMs` |
| Save of the remaining session time | every 15 min | `kRemainingSaveMs` in `control_task.cpp` |

`backoffMs[2]` (10 min) is never reached, because the third failure latches `Failed` first.

A start is requested when the session is active, no pause or lockout applies, the interior temperature is valid and below the target, and the heater is in a trusted Off phase with no error, no request in flight and a healthy transport. A failed start is a result of NotAdopted, NoBus, BusOff or Timeout, or no Heating phase within `startConfirmMs`. Unsupported and Busy are no failure. An error code while a start is in flight latches `Failed` at once. `Failed` clears only when a new session starts (`ClimateSet`, or restore after a reset). A Heating phase resets the failure count.

If the interior is cold and the heater phase is unknown or only assumed (the bus sleeps, the last 0x3E5 is older than 3 s), the controller asks `ctrlTask` for one bus wake (`requestBusWake`, a neutral `Wake` request to the heater) and starts only after a fresh 0x3E5 shows a trusted Off. See [power.md](power.md), section Climate mode, and [can/webasto.md](can/webasto.md).

Run length: the controller sends a Heat request without minutes. Over CAN the minutes are ignored (`supportsRunMinutes()` is false), and the roof unit applies its own run time. A start through 0x5D3 runs 30 min on this vehicle, see [can/webasto.md](can/webasto.md), section Run times. No firmware constant holds that value. On W-BUS the heater request with 0 minutes becomes 30 min (`heater_wbus.cpp`).

Restart during a session: when a run ends, the phase returns to Off, the pause of `CLIMATE_MIN_PAUSE_MS` starts, and the controller requests the next start if the interior is still below the target. This repeats until the session time is over. A run that the roof unit or the panel ends before 25 min starts the 60 min pause instead.

Session state survives a reset. `ctrlTask` keeps target, duration, active flag and remaining minutes in NVS (namespace `climate`), saves on every change and every 15 min while active, and restores them at boot with the remaining time.

Climate states (`ClimateStatus`), in the order `step()` checks them:

| State | Condition |
|---|---|
| `Off` | No session, or the session time is over |
| `Failed` | Latched after repeated failed starts or an error during a start |
| `HeaterRunning` | Heater phase Heating or RunOn |
| `Starting` | Start requested, waiting for the result or for Heating |
| `SensorFault` | Interior sensor invalid for more than 5 min (`Idle` before that) |
| `LowBoardBattery` | Board battery voltage below the lockout limit (the heater hangs on it) |
| `Pause` | Minimum pause, early-stop pause or back-off running |
| `Idle` | Interior at or above the target, or too cold but a start is blocked (phase untrusted, error, request in flight) |

## LoRa airtime behaviour of the receiver

The receiver transmits status packets only while a sender is active (`wh::shouldSendStatus`, `lib/webasto_core/send_policy.h`, used by `loraTask`). Intervals and the 30 min window are also stated in [power.md](power.md), section LoRa status replies, and the duty cycle in [radio.md](radio.md), section Airtime.

| Constant | Default | Meaning |
|---|---|---|
| `LORA_SENDER_ACTIVE_MS` | 1800000 (30 min) | Length of the window that every valid sender command or query opens. Once 30 min have passed since the last one, nothing is sent, not even events or forced statuses, until the next valid sender packet. |
| `LORA_STATUS_INTERVAL_RUNNING_MS` | 15000 | Periodic status while the heater runs (Heating, RunOn, Ventilating) or the climate controller is `Starting` |
| `LORA_STATUS_INTERVAL_CLIMATE_MS` | 30000 | Periodic status while a climate session is active and the heater is off |
| `LORA_STATUS_INTERVAL_IDLE_MS` | 120000 | Periodic status otherwise |
| `LORA_STATUS_MIN_GAP_MS` | 5000 | Minimum gap before an event status |

- An event status goes out when the heater phase, the error code or the climate state changed since the last transmitted status.
- The reply to a command goes out at once. While a command waits for its result, unsolicited statuses are held back so the reply does not queue behind a second long transmission. A result that does not arrive within 15 s is answered as failed ([protocol.md](protocol.md), section ACK and retry).
- A Query from the menu or BLE forces a status in the same way. Before any sender packet has arrived since boot, such a forced status is still sent, and the window stays closed afterwards.
- A ping from the range test is answered with a pong at once, outside the window and before any status. A ping does not open the window ([radio.md](radio.md), section Range test).
- The TX level of each status follows the sender when TX power Auto is on, see [radio.md](radio.md).

The sender keeps the window open with a keep-alive, see Commands and the keep-alive below.

## Sender

### Button and menu

The button is GPIO0 (`MENU_BUTTON_PIN`). The same `MenuHandler` (`lib/common/menu_handler.h`) serves both devices. Debounce is 20 ms.

- Menu closed: a short press (under 800 ms) steps to the next display page. Holding 800 ms opens the menu, and releasing that press does nothing.
- Menu open: a short press moves to the next item and wraps around. Holding 800 ms activates the selected item while the button is still down, with a progress bar, and closes the menu. The menu closes by itself 10 s after the last press.

Items of the sender menu in order (labels with `UI_LANG_EN` in brackets):

| Item | Effect |
|---|---|
| Aus (Off) | Sends `Stop`. Also ends a running range test. An accepted Stop ends the climate session on the receiver. After a successful Stop the sender shows the result for 1.5 s and then enters deep sleep, see "Deep sleep". The receiver is not put to sleep. |
| Heizen (Heat) | Sends `Start` with the last run time. The run time is `DEFAULT_RUN_MINUTES` (30) until the serial command `run <min>` changes it. Over CAN the receiver ignores the minutes. |
| Klima starten (Start climate) | Sends `ClimateSet` with the sender's remembered target and duration, which are `SENDER_DEFAULT_CLIMATE_C` 20 and `SENDER_DEFAULT_CLIMATE_MIN` 120 after every reset. The label shows the target, for example `Klima starten 20C`. Only the serial command `climate <C> <min>` changes the remembered values. A `ClimateSet` from BLE does not. |
| Abfrage (Query) | Sends `QueryWake`: the receiver answers at once, wakes the vehicle bus and sends a second status with fresh values. The OLED stays silent unless the job fails. |
| Ping-Pong | Starts the range test without a ping limit, or stops it when it runs. The result stays on the OLED for 20 s. Test details: [radio.md](radio.md). |
| TX-Leistung (TX power) | Cycles Auto, 2, 5, 10, 20 dBm and back to Auto. Details: [radio.md](radio.md). |
| Einrichten (Setup) | Opens the BLE provisioning window and shows the code on the display, see [ble.md](ble.md), section Provisioning. Only with BLE. |

The serial console commands are listed in [radio.md](radio.md), section Sender console.

### Commands and the keep-alive

The sender runs one command job at a time. A second command while a job runs is rejected as busy (OLED text Beschaeftigt, BLE result Busy). A job repeats the packet with the same sequence number until the matching status arrives or `SENDER_JOB_TIMEOUT_MS` (20 s) passes. Retry timing, ACK matching and TX power escalation are in [protocol.md](protocol.md) and [radio.md](radio.md). The LED blinks every 200 ms during a job.

Because the receiver stops transmitting 30 min after the last sender packet, the sender queries it. While the sender counts the user as active, no job or range test runs, and no status has arrived yet or the last status is older than `SENDER_KEEPALIVE_MS` (600000, 10 min), it starts a `QueryStatus` job. Without any status yet it retries once a minute. The sender counts the user as active for `SENDER_USER_ACTIVE_MS` (120 s) after boot, a button press, an open menu, a serial line or a BLE connect, authentication or command. The state also holds while a menu is open, a job, range test or result is shown, or a BLE client is connected. So the first query goes out at boot, and a sender that went idle stops asking and then sleeps.

### OLED

Display refresh is 250 ms, 50 ms in the menu. Receiver and sender show the same home screen and extra pages (`lib/webasto_core/oled_home_logic.h`, drawn by `lib/common/oled_home.cpp`, input in `lib/webasto_core/oled_input.h`).

- Home: a status line with the heater phase in words (Heizt, Nachlauf, Lueftet, Aus, Zuheizer for a run the vehicle started itself) or, with a climate session active, the climate state (Klima am Ziel, Klima startet, Klima heizt, Klima Pause, Klima Fuehler, Klima Batt., Klima Fehler). A fault replaces that text in the status line, the most important first: Funk defekt (radio module), CAN-Fehler or WBUS-Fehler (bus), Funk schwach (no status for 30 min). There is no sentence line below the values; the target and remaining time of a climate session are on the Klima page, the hint to hold the button for the menu and the note that the phase is estimated while the bus sleeps are not on Home. Below the status line two tiles side by side, Innen and Aussen, each with the whole degrees in 30 px type and the decimal in 16 px type beside them, the unit above the decimal. The size never depends on the digits shown (the digit widths differ, "19" is wider than "21"). From -10 degC down (or from 100 degC up) both tiles step down together to 22 px and 13 px, and step up again only when both are above -8 and below 98 degC, so a value at a boundary does not flip the size. With only one of the two values known, that value is shown as one number of 38 px with one decimal, the label (Innen or Aussen) above it. The status text is 7x13B up to 81 px (11 characters) and 6x12 above that, whatever icons are shown. The heating power is on the Heizung page only. Icons on the right show radio, BLE connection and a warning. The radio icon fills 4 bars at -100 dBm and above, 3 down to -115, 2 down to -125 and 1 below (RSSI of the last packet from the other device, `wh::radioBars`). The WiFi icon shows a dot with 3 arcs at -67 dBm and above, 2 down to -75 and 1 below (`wh::wifiArcs`, WiFi RSSI from `netTaskWifiRssi`).
- An active heater error does not replace the home screen: the status line shows its short name (Tank leer, Batterie leer, Heizg. defekt, Crash, Ueberhitzung, Stoerung) with the warning icon, and the values stay. The Fehler page, the first extra page after Home and present only while an error is active, shows the code in the title (FEHLER 3), the error name in large type and below it a hint on one or two lines (for example Heizung pruefen lassen). It does not appear by itself; the display stays bright while the error is active ([power.md](power.md)).
- Extra pages by short press, in this order: Fehler (see above), Klima (remaining time of the climate session as h:mm or in minutes, the target below it; only while a climate session is active, also on the sender), Solar (PV power and the load current of the charger's load output side by side, labels PV and Last; PV in whole W in a wider left tile (80 px, the charger delivers at most 220 W), the current in A with one decimal in the right tile (48 px, up to 9.9 A); a charger without load output shows the PV power alone in W or kW; receiver only, only with a fresh Victron record), Heizung (power in kW and fuel used in l), Kuehlmittel (heater coolant from 0x3E5 and engine coolant from 0x35B, whole degrees), Batterie (starter battery voltage from CAN 0x571 and board battery voltage from the Victron record), Verbindung (sender only: RSSI and SNR of the last packet). Heizung, Kuehlmittel and Batterie show their two values side by side in two 64 px tiles, each with a short label above it (Leistung and Verbrauch, Heizung and Motor, Starter and Board). Solar uses the same tiles. The tiles have the home tile size and the same step-down rule (in practice only the coolant reaches it). The values are formatted to two digits at most with the decimals small: power in kW with one decimal, fuel in l with two decimals below 10 l and one from 10 l, voltages with one decimal, coolant in whole degrees with the decimal as on the home screen. The widest value takes 61 of 62 px. When only one of the two values is known, the page shows it alone as one big number with the title and sub line of a single page: Verbrauch (fuel used, while the heater does not burn), Kuehlmittel with Heizung or Motor below it, Starter or Board. The engine coolant and the starter battery count only while younger than 10 min (`kEngineCoolantMaxAgeMs`, `kStarterMaxAgeMs`), because 0x35B and 0x571 stop when the bus sleeps; the heater coolant keeps its last value. Neither value known: the page is skipped. Each value appears once: interior and outside temperature on Home, PV on Solar. Pages without data are skipped. No page changes by itself, also not while the heater runs. A page stays 5 min after the last press, then the display returns to home (`HomeNav::kReturnMs`); every press starts the time again. The sender shows its own cell voltage in the sub line of the Verbindung page (`VBAT_ADC_PIN`), the receiver has no such measurement and no Verbindung page. The PV power is not sent over LoRa, so the sender has no Solar page.
- Text size: the smallest font is 6x12, 21 characters per line. Sentences and error hints are written to fit; an error hint wraps onto at most two lines. `test_oled_home` checks the lengths.
- Without a status yet the home screen reads Keine Daten (Funk defekt when the radio module failed). When the last status is older than `SENDER_INACTIVE_HINT_MS` (30 min) the sender shows the warning icon and Funk schwach in the status line.
- Feedback overlay: Sende... with the command name and transmission count while a job runs, then Gesendet or Keine Antwort with the reason for 2 s. A TX power change shows its new setting for 2 s.
- During a range test or for 20 s after it, a statistics screen replaces everything else.

### BLE on the sender

`-D ENABLE_BLE=1` is set in `[env:sender]`. The sender then starts the same GATT profile as the receiver, with role sender and transport none, advertises as `Webasto-TX-XXXX` (printed once in the serial log at start) and relays app commands over the LoRa job mechanism. The BLE status is the last status received over LoRa, marked stale after 3 x `SENDER_STATUS_INTERVAL_MS` (30 s). A connected client keeps the sender out of deep sleep. Profile, authentication, command mapping and result stages: [ble.md](ble.md), section Sender over BLE.

### Deep sleep

After `SENDER_DEEP_SLEEP_MS` without activity (default 180000, 3 min) the sender turns the OLED and radio off and enters deep sleep. The button wakes it with a normal boot of about 2 s. Activity is the same as for the keep-alive, plus a running job, range test, shown result or held button. The serial command `sleep` skips the wait (bench). The menu item Aus forces deep sleep after a Stop that the receiver acknowledged: the result stays 1.5 s on the display, then the sender sleeps once the button has been released for 80 ms (the wake source is GPIO0 low). A failed, timed-out or busy Stop shows the failure overlay and does not sleep. A button press, the menu or a serial line before that cancels the sleep, and a button held for more than 4 s after the overlay also cancels it. A Stop from BLE does not trigger it. Measurements: [power.md](power.md), section Sender.

## Receiver user interface

`uiTask` polls the button every 20 ms and redraws the OLED every 100 ms, every 50 ms while the menu or an overlay is shown. Only changed rows go over I2C (`oled::flush()`, [power.md](power.md), OLED rule). The LED is solid while the heater runs and toggles on every LoRa packet.

Menu: the receiver has the same button menu as the sender with the items Aus, Heizen, Klima starten, Abfrage, TX-Leistung and, with BLE, Einrichten. Ping-Pong is hidden (the visible mask excludes `RangeTest`). Activation pushes a command with source Menu into `cmdQueue`, so it takes the same path as LoRa and BLE. Klima starten sends `ClimateSet` without values, so the receiver's stored target and duration apply. The overlay reads Gesendet when the command was queued and Beschaeftigt when the queue was full. The result of a menu command is not reported back. TX-Leistung cycles as on the sender.

Idle display: the home screen and extra pages described above, filled from the receiver's own snapshot. The board battery voltage on the Batterie page comes from a fresh Victron record ([ble.md](ble.md); W-BUS build: the heater supply), the engine coolant on the Kuehlmittel page from the receiver's own CAN. Neither is sent over LoRa, so on the sender the Kuehlmittel page shows the heater coolant alone and the Batterie page the starter battery alone. The Solar page appears with a fresh Victron record. The status line shows Zuheizer instead of Heizt when the heater run was started by the vehicle itself (`aux_heater`).

The display is on only in the Active power state and for 30 min after the last activity. A press that only lights the display does not step the page. See [power.md](power.md), section OLED rule. The receiver console accepts `txpower` and `sleep`, see [radio.md](radio.md).

## Language

The OLED texts of both devices are German by default. `-D UI_LANG_EN` selects English texts and the decimal point instead of the comma. `UI_TXT(de, en)` in `lib/webasto_core/ui_text.h` picks one literal at compile time, so only one text reaches flash. `UI_DEC_FMT` and `UI_DEC_CHAR` carry the decimal separator. German texts use ae, oe and ue because the OLED font has no reliable umlauts.

These texts do not change with `UI_LANG_EN`:

- Serial logs and the boot lines on the OLED (Webasto Receiver, Webasto LoRa Sender, Init LoRa..., LoRa OK).
- The failure reasons after a sender job: nicht uebernommen, nicht unterstuetzt, kein Bus, Timeout.
- The job names STOP, START, RUN, QUERY and parts of the range test screen (Ping, ok, RTT, TX).

The app follows the phone language (German or English) unless Einstellungen, Anzeige sets one, see [ble.md](ble.md), section Android app.

## Tests

`tools/run_native_tests.sh` runs `pio test -e native` in `test/native_project`, which compiles the hardware independent parts of `lib/webasto_core`, `lib/rt`, `lib/common` and `src/receiver/command_router.cpp` with Unity on the host. `-f test_name` selects one suite. The suites cover logic only, not the tasks, the radio, the display drivers or the NimBLE and TWAI stacks.

| Directories under `test/` | Covers |
|---|---|
| `test_can_codec`, `test_can_fsm`, `test_can_monitor` | CAN frame decoding, the heat and off command FSM for 0x5D3, bus state, staleness and signals |
| `test_climate`, `test_command_router` | Climate controller states, back-off and bus wake; parking and priority rules of the router |
| `test_protocol`, `test_replay_guard`, `test_lora_ack`, `test_lora_airtime`, `test_send_policy`, `test_tx_power`, `test_tx_auto`, `test_range_test` | Packet sizes and the replay counter, replay check verdicts, ACK tracking and the menu mask helpers, airtime and retry interval, status send policy, TX power steps and Auto, range test statistics |
| `test_ble_cmd`, `test_ble_name`, `test_ble_session`, `test_sender_ble_map`, `test_secrets_codec`, `test_prov`, `test_update_logic` | BLE command and result codecs, names, authentication and sealed frames, sender command and status mapping, NVS secret records |
| `test_mqtt_codec`, `test_wifi_select`, `test_wifi_ops` | MQTT state JSON and command parsing, WiFi network choice, back-off and AP cache (code that no environment builds), the ops and provisioning types a build without WiFi refuses |
| `test_oled_home` | Home screen texts, page selection, formatting and navigation |
| `test_power_policy` | Power states and wake rules |
| `test_rt`, `test_ds18b20_filter`, `test_history_ring` | Snapshot buffer and queue, sensor filter, history ring, flash log and anchors |
| `test_bap_demo`, `test_bap_fsg`, `test_bap_reassembly` | BAP experiment code for the cluster display |

`android/protocol/src/test/resources/vectors.json` is generated from the C++ codecs by `tools/gen_vectors.cpp`, so the parsers of the Android app are tested against the firmware layout (`android/build.sh`).

## Release images

`.github/workflows/release.yml` runs on a tag `vX.Y.Z` (or by hand, then it only uploads the images as an artifact). The tag sets `FW_VERSION` in the build (`tools/fw_version.py`, from `git describe`). Parallel jobs build sender, receiver and light; the release job attaches `sender.bin`, `receiver.bin`, `light.bin` and `SHA256SUMS` to a GitHub release. If a published release for the tag exists already (made by hand in the web UI), the job keeps its title and notes and replaces the files (`gh release upload --clobber`). The images are published raw, as the build makes them, so every firmware that updates itself from a release can load them. The app updates over Bluetooth from the same files: it checks the SHA-256 from `SHA256SUMS` and compresses the image itself to a zlib stream (RFC 1950, level 9, 32 KB window, about 63 % of the raw size). These are app images and carry no secrets; an OTA update writes only the app and keeps the secrets in the NVS. A board that was never flashed needs the bootloader and the partition table from a local build over USB, and it has random keys until it is set up ([ble.md](ble.md), section Provisioning). A board that still has the former 4 MB table (`min_spiffs.csv`, before FW 2.1.0) needs the same USB flash and then `esptool.py erase_region 0xe000 0x2000` (otadata), so it boots app0 of the new table; nvs and otadata keep their offsets, so the NVS stays. Both bench boards were moved this way on 2026-12-03 and kept their keys.

## Build options

Options are `-D` flags in `build_flags` of the environment, or `#define`s before `include/project_config.h` is read. `include/project_config.h` holds the defaults. A build needs no secrets file: the LoRa key and the BLE key come only from NVS, written by the setup ([ble.md](ble.md), section Provisioning).

`platformio.ini` ships no bench values.

| Flag | Applies to | Default | Effect |
|---|---|---|---|
| `ENABLE_BLE` | receiver, sender | 1 in `[env:receiver]` and `[env:sender]` | Compiles the NimBLE GATT service and `bleTask`. Remove it to build without BLE. |
| `ENABLE_MQTT_CONTROL` | receiver | set by no environment | Compiles WiFi, MQTT and `netTask` (`MQTT_CLIENT_ID`, default `webasto_receiver`, names the Home Assistant entities). Excludes `WEBASTO_NO_WIFI` (compile error). The sources stay in the tree, see Build without WiFi. Related flags: [mqtt-ha.md](mqtt-ha.md). |
| `WEBASTO_NO_WIFI` | receiver, sender | 1 in `[idf]`, so in every IDF environment | Build without WiFi, see Build without WiFi. Excludes `ENABLE_MQTT_CONTROL` (compile error). |
| `HEATER_TRANSPORT_WBUS` | receiver | undefined (CAN), 1 in `[env:receiver_wbus]` | Selects W-BUS instead of CAN. Pins and related flags: [wbus.md](wbus.md). |
| `CAN_ALLOW_TX` | receiver, cansniffer | 1 on the receiver, 0 on the sniffer | 0 builds a listen-only unit: no frame is sent and a command that needs the bus fails with NoBus. Use it for the first test in a car. |
| `CAN_PARK_WHEN_SILENT` | receiver (CAN build) | 1 | 1 uninstalls the TWAI driver in Active after 3 s of bus silence and installs it again at the first dominant RX level, see [power.md](power.md), CAN parked while the bus sleeps. 0 keeps the driver installed. |
| `CAN_TX_PIN`, `CAN_RX_PIN` | receiver, cansniffer | 32 and 33 in `project_config.h` (sniffer: 11, 9) | CAN pins. Pin table: [hw/README.md](hw/README.md). |
| `CAN_RS_PIN` | receiver, cansniffer | 25 in `project_config.h`, -1 in the sniffer | Transceiver Rs pin: HIGH while listening, LOW while sending. -1 means not wired. See [power.md](power.md), section Rs pin wiring. |
| `CAN_BITRATE` | receiver, cansniffer | 100000 | The receiver accepts only 100000 and stops the build for any other value. |
| `CAN_WAKE_POLL`, `CAN_WAKE_INTERVAL_MS` | receiver | 1, 60000 | Bus wake poll for the status. See [can/webasto.md](can/webasto.md). |
| `CAN_TX_SINGLE_SHOT` | receiver | 0 | 1 sends each CAN frame once, without hardware retransmission. |
| `DS18B20_PIN` | receiver | 13 | Interior sensor pin. It must be able to output. |
| `CLIMATE_MIN_PAUSE_MS` | receiver | 120000 | Pause after a run ends, see Climate controller. |
| `LORA_SENDER_ACTIVE_MS`, `LORA_STATUS_INTERVAL_RUNNING_MS`, `LORA_STATUS_INTERVAL_CLIMATE_MS`, `LORA_STATUS_INTERVAL_IDLE_MS`, `LORA_STATUS_MIN_GAP_MS` | receiver | 1800000, 15000, 30000, 120000, 5000 | Send policy, see LoRa airtime behaviour. |
| `SENDER_JOB_TIMEOUT_MS`, `SENDER_KEEPALIVE_MS`, `SENDER_USER_ACTIVE_MS`, `SENDER_INACTIVE_HINT_MS`, `SENDER_STATUS_INTERVAL_MS` | sender | 20000, 600000, 120000, 1800000, 10000 | Timing of jobs, keep-alive, activity, the weak-link hint and BLE staleness. Defined in `src/sender/main.cpp`. |
| `SENDER_DEEP_SLEEP_MS` | sender | 180000 | Idle time before deep sleep. 0 disables deep sleep. |
| `SENDER_DEFAULT_CLIMATE_C`, `SENDER_DEFAULT_CLIMATE_MIN` | sender | 20, 120 | Target and duration behind the menu item Klima starten. |
| `DEFAULT_RUN_MINUTES` | sender | 30 | Run time of Heizen and `start` until `run <min>` changes it. |
| `UI_LANG_EN` | sender, receiver | undefined (German) | English OLED texts and decimal point. |
| `SENDER_CMD_RETRY_INTERVAL_MS` | sender | 1300 | Lower bound of the command retry interval, see [protocol.md](protocol.md). |
| `LORA_FREQUENCY_HZ`, `LORA_RANGE_*`, `LORA_TX_POWER_DBM`, `LORA_TX_POWER_AUTO_MAX`, `LORA_SYNC_WORD` | sender, receiver | see [radio.md](radio.md) | Frequency, radio profile and TX power. `LORA_FREQUENCY_HZ` has no default and stops the build when missing. |
| `RX_ACTIVE_IDLE_MS`, `RX_PASSIVE_INTERVAL_MS`, `RX_OLED_IDLE_MS`, `RX_OLED_DIM_MS`, `RX_OLED_CONTRAST`, `RX_OLED_DIM_CONTRAST`, `RX_OLED_PRECHARGE`, `RX_OLED_VCOMH`, `RX_OLED_CLOCK`, `RX_BLE_MODEM_SLEEP`, `RX_SLEEP_CAN_WAKE`, `RX_POWER_STATS` | receiver | see [power.md](power.md) | Sleep timing, OLED panel settings, BT modem sleep and statistics. |
| `RX_CPU_MAX_MHZ` | receiver | 160 | Highest CPU clock of the power manager (80, 160 or 240). See [power.md](power.md), section Power states. |
| `FW_UPDATE_REPO` | receiver and sender | `universam1/webasto-lora-remote-ctrl` | GitHub repository the WLAN update client takes releases from (not built, see Build without WiFi). |
| `FW_VERSION` | receiver and sender | git tag, `tools/fw_version.py` | Version string from `git describe` (`2.22.0` on the tag, `2.22.0-3-g1a2b3c4` after it, `-dirty` with local changes, `0.0.0-unknown` without git). A `-D FW_VERSION` in `build_flags` overrides it. |
| `RX_LORA_CAD`, `RX_SLEEP_FLOOR_MS` | receiver and sender | 1, 500 | CAD scan in Sleep and the long sender preamble that goes with it, scan period. Both boards need the same values ([power.md](power.md), section LoRa scan in Sleep). |
| `VBAT_ADC_PIN`, `VBAT_DIVIDER_RATIO`, `VBAT_CALIBRATION`, `LORA_*` and `OLED_*` pins, `MENU_BUTTON_PIN`, `STATUS_LED_PIN` | sender, receiver | see [hw/README.md](hw/README.md) | Pin and battery divider overrides. |
| `SNIFFER_BAP` | cansniffer_bap | 1 there | Adds the BAP test FSG to the sniffer. |

Open items: see [ideas](ideas.md).

## Build without WiFi

The firmware has no WiFi. `-D WEBASTO_NO_WIFI=1` is set in `[idf]` of `platformio.ini`, which `sender`, `receiver`, `receiver_wbus` and `receiver_dummy` all use, so no image ever starts the WiFi radio. There is no WLAN connection, SNTP, MQTT, Home Assistant or WLAN update. The firmware update runs over BLE from the app ([ble.md](ble.md), section Bulk transfer).

- Sources: the WiFi manager, `netTask`, the MQTT client with the Home Assistant discovery and the WLAN update client in `fw_update.cpp` stay in the tree behind the flag. No environment builds them. `ENABLE_MQTT_CONTROL` and `WEBASTO_NO_WIFI` exclude each other (compile error in `project_config.h`). A build with MQTT needs `-D ENABLE_MQTT_CONTROL=1` without `WEBASTO_NO_WIFI`, without the `lib_ignore` entries of `[idf]` and without the three WiFi options in `sdkconfig.defaults`; it is not built or tested any more.
- Not built: `netTask`, the WiFi manager, the MQTT client, SNTP and the WLAN update (`fw_update.cpp` keeps only `markValid()` and answers every request with Unsupported). `lib_ignore` drops the Arduino `WiFi` and `Network` libraries, `PubSubClient` and `ArduinoJson`, so the images contain no `tcpip_init`, `esp_netif_init`, HTTP client, `esp_https_ota` or MQTT code. `esp_wifi_init`, `WiFi.begin` and `WiFi.mode` appear nowhere. Image sizes: [power.md](power.md), section Build without WiFi.
- `sdkconfig.defaults` turns off the WiFi NVS use, the WiFi power-save hook and the software coexistence of WiFi and BT. `CONFIG_ESP_WIFI_ENABLED` cannot be switched off for the ESP32 in IDF 6 (hidden option).
- Boot line: `[radio] WiFi off (WEBASTO_NO_WIFI), esp_wifi_get_mode=<error name>`. The driver is not initialised, so the call is expected to return `ESP_ERR_WIFI_NOT_INIT` (not yet read from a board). The call is a weak reference: when no part of the image links `esp_wifi_get_mode`, the line says `not linked`; the current images link it, through `esp_phy`.
- BLE ops that need WiFi are answered FAILED with Unsupported (`wh::bleOpSupported`, `lib/webasto_core/wifi_ops.h`): 0x33 Update, 0x34 NetSet, 0x35 NetCommit. ProvSet of type 3 (WiFi slot) and 4 (MQTT) is refused as Unsupported, the keys (types 1 and 2) work. `TimeSet` and the bulk update over BLE are available ([ble.md](ble.md)).
- The menu item FW aktualisieren is hidden (`kMenuUpdateMask`), the console command `update` answers `unsupported, no WiFi in this build`. The receiver has no WLAN page and no WiFi icon.
- The clock comes from the phone (`TimeSet`) only. Without it the clock is wrong after a power loss until the app connects. The trip flags `start_home` and `end_home` are never set (section Trip logger).
- The receiver has no passive windows (`PowerParams::passiveWindows` false), because they exist to publish over MQTT: the 12 h timer only moves itself on, and a CAN RX wake is a peek. A Victron scan therefore runs only while BLE is on in Active. See [power.md](power.md).
- NVS: a device that ran a WiFi firmware keeps its WiFi slots and MQTT values in the `net` record. This firmware never reads them. ProvClear erases them with the keys ([ble.md](ble.md), section Provisioning).
- One image per board: the project names are `webasto_receiver` (`receiver`, `receiver_dummy`), `webasto_receiver_wbus` and `webasto_sender`, the same as before, so the role check of the BLE update ([ble.md](ble.md), section Bulk transfer) accepts these images on a device that runs the former WiFi firmware. That is how such a device moves to this firmware: the app installs the image over BLE, the device needs a firmware that already has the update over BLE (an older one needs one USB flash). After the restart WiFi, SNTP, MQTT and the Home Assistant entities no longer work on that device, and it cannot update over WLAN any more. The image is smaller than the former one, so it fits the slot. A device that ran the short-lived `webasto_receiver_nowifi` or `webasto_sender_nowifi` test builds needs one cable flash, because the role check compares project names.

## History (receiver)

Code: `lib/webasto_core/history_ring.h` (tier 1, bucket aggregation, markers), `history_log.h` (flash log), `history_core.h` (both joined, plan for the download), `src/receiver/history_store.cpp` (partition, SNTP, locking). Download format: [ble.md](ble.md).

- A record is 16 bytes: phase, power, fuel counter, interior and outside temperature, starter battery voltage (CAN 0x571, only while younger than 10 min) and, with a Victron record younger than `kSolarMaxAgeMs`, board battery voltage, PV power and yield today. A bucket averages the voltages and the PV power and keeps the maximum of the yield.
- Tier 1 is a static RAM ring of 360 slots of 10 s (1 h, 5.8 KB). A completed bucket of 12 slots (120 s) is aggregated at once and appended to the flash log, so a restart loses at most 2 minutes.
- The flash log lives in the raw partition `history` (subtype 0x40, no file system), found by name. Sectors of 4 KB are used as a ring: a 16 byte header (magic, sector sequence, CRC16), then 226 entries of 16 byte record plus CRC16 (magic `HLG3`), about 0.55 million entries in 9.9 MB. The trip log below keeps 8 byte records in 408 entries per sector (`TLG1`). A sector is erased when it is opened, once per lap. The index of a record is `sector sequence * 226 + position` and never wraps. A log with another magic (format 2, `HLG1`, 8 byte records) is not read and is overwritten sector by sector.
- At boot the receiver reads the sector headers, takes the highest sequence and finds the next free entry. An entry cut by a power loss fails its CRC, is skipped and not reused. A RunStart marker is appended at every boot and after a stall longer than tier 1.
- Time: the phone sends `TimeSet` before a download (there is no SNTP). An Anchor marker is written for the first bucket after a time is known, at every newly opened sector, and when the predicted epoch is off by more than 60 s.
- Without the partition the history is tier 1 only and is lost at restart (log line `[hist] no usable partition`).
- The app asks for the gap to its own last sample, at most 30 days (`maxAgeMin` 43200). It keeps 2 h at 5 s and 30 days at 1 min, and offers the ranges 30 min, 2 h, 12 h, 24 h, 7 d and 30 d.

## Trip logger (receiver)

Code: `lib/webasto_core/trip_detector.h` (detector), `trip_log.h` (flash log, dating, recorder), `trip_ble.h` (BLE list), `src/receiver/trip_store.cpp` (glue, publish cursor). Delivery over BLE: [ble.md](ble.md).

- Signals: 0x575 (engine and ignition), 0x359 (speed), 0x65D (odometer, 1 km). Frames older than 2 s (odometer 3 s) count as absent, so a parked car never looks like a running one.
- Armed when the engine runs. The trip starts at the first movement: speed of 5 km/h for 3 s, or an odometer change. The departure takes the odometer read when the engine started. A trip without movement never reaches the log.
- The trip ends when the ignition has been off for 2 s, when the ignition frames are gone for 20 s, or when the engine is off and the car stands for 10 min. A stall with the ignition on does not end it. Arrival is the last odometer value. An odometer step above 2000 km or a drop is ignored.
- A trip left open by a restart (cranking can brown out the board) goes on if the engine runs again, else it is closed as recovered (no arrival km, flag `recovered`).
- Log: the last 8 sectors of the partition `history` (its own magic `TLG1`; the history uses the rest). Records are 8 bytes: RunStart, TimeFix, Start, End. Time is uptime seconds (`esp_timer`, 24 bit) in the records and a TimeFix per run ties it to the clock (system time from NTP or the phone). A trip is dated by the nearest TimeFix of its run, also one written later; a run that never got a time stays undated.
- Home flag: the trip fields `start_home` and `end_home` stay false, because the firmware has no home network to compare with. The app is to set them from the phone (to be built, [ideas.md](ideas.md), section Native Android app).
- Power: `vehicleOn` (ignition on, engine running or not, from a fresh 0x575 frame) keeps the receiver Active (BLE on, so the phone can deliver the time) without a time limit. 2 s after `vehicleOn` rises the receiver forces one LoRa status (`wh::VehicleEdge`, at most once per 10 min). After the ignition goes off with no BLE client connected the receiver restarts the advertising burst and stays Active for `vehicleOffBurstHoldMs` (90 s), then sleeps unless something else holds Active. Inside the CAN wake hold-off a peek looks for the vehicle. Details: [power.md](power.md).
- Not measured in a car: the peek timing against a real wake, the brown-out recovery, and the current while parked.
