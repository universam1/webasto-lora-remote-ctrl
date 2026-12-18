# Ideas and open items

Planned work, untested hypotheses and known gaps. The reference docs hold verified facts only and link here.

## Next steps at the bench

State on 2026-12-17: firmware 2.24.0, the first release with the update over BLE and without WiFi. The update ran from the GitHub release on the dummy board. The keys come only from the setup, a build needs no secrets file, and a sender query works with one transmission. Do these in order.

1. Prepare the machine. A fresh checkout builds without any secrets file. Without `pio` use `uvx --from platformio pio ...`. Native tests: `tools/run_native_tests.sh`. Each board needs one USB flash with the rollback bootloader (`CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE`, `pio run -e sender -e receiver -t upload`), since an update never replaces the bootloader. A freshly flashed board logs `[secrets] ... not set up` and needs the setup ([ble.md](ble.md), section Provisioning) before LoRa or BLE work.
2. Finish the CAD measurements ([power.md](power.md), section LoRa scan in Sleep, and the CAD item under Power and battery below). Repeat the Sleep current with and without `-D RX_LORA_CAD=0`, run the range test (`ping` on the sender) with both settings, and count false hits over hours from the `[lora] CAD scans=.. hits=.. false=..` line.
3. Test the update over BLE on a real receiver and sender ([ble.md](ble.md), section Firmware update over BLE; only the dummy board ran it). A device on 2.23.0 or older has no BLE update and moves once by cable or by its old WiFi update. Watch the heap line `[bulk] start ...`, the restart, that the keys still come from NVS afterwards, and the rollback: the new image confirms itself after 20 s of running, a reset before that must fall back. On a device that ran the former WiFi firmware check that WiFi and MQTT stop, that its old WiFi and MQTT values stay in the NVS unused, and that ProvClear erases them ([firmware.md](firmware.md), section Build without WiFi).
4. Check that "Alles auf dem Gerät löschen" (ProvClear) returns a board to the not-set-up state (`[secrets] ... not set up` in the boot log) and that a new setup brings it back.
5. Then the remaining measurements in the sections below: CAN Rs wire (9.3 mA), climate in Sleep over a night, Sleep and Active current in the car without the CP2102.

Known risks to look at while doing this: a wrong LoRa key stops the radio link (way back: Einrichten window and a new setup). The `bleTask` stack of 8192 and the update task stack (6.2 KB of 8 KB free on the dummy) are measured on the dummy only (`rt::logStackWatermarks`).

## Power and battery ([power.md](power.md))

- Solder the wire from SN65HVD230 pin 8 (or its pad) to GPIO25 on the TTGO (left header, next to GPIO33 and GPIO32). A 1 kOhm series resistor is optional. Check with a scope or multimeter that pin 8 sits at about 3.3 V while idle and near 0 V during a wake frame or a heater command, and that the command still works. Then measure the supply current with the bus asleep, with `CAN_RS_PIN` 25 and with `-D CAN_RS_PIN=-1`. Expected difference: about 9.3 mA (datasheet 9.6 mA at 3.3 V minus 0.33 mA through the 10 kOhm pull-down). Also check about 10 kOhm from pin 8 to GND on the module, unpowered.
- Flash the climate-in-Sleep firmware (ctrlTask keeps running in Sleep, `ClimateOutput::requestBusWake`) and try it in the car: a Heat request on a sleeping bus must work after the receiver's own wake (`HeaterCan::startPending` waits up to 3 s for it). Measure the real current over a night and replace the unverified climate-in-Sleep row in the battery table.
- Measure the 12 V input current in the car (Sleep, Active, climate night), including the converter's own quiescent current, to replace the assumed 85 % converter efficiency and the 12.6 V battery voltage.
- Measure Sleep with a floating supply (no USB to the PC, probe ground on the shunt, x1 probes, 0.5 V range: a few mA per code) to resolve the Sleep current and the CP2102 share better than +-15 mA.
- Measure Active in the car with the CP2102 suspended and the OLED off and on, to replace the derived 120 to 130 mA. The only capture with the CP2102 suspended and the CPU at 240 MHz (BLE kept on in Sleep) read 135 to 142 mA.
- Measure current and board temperature of the firmware without WiFi in Sleep and in Active against the figures of the former WiFi firmware ([power.md](power.md), section Current measurement). Check with `RX_POWER_STATS` that light sleep runs (mean CPU near 26 MHz). In the car, check that an ignition is noticed after a night of bus activity (peek back-off up to 60 s).
- Measure the 160 MHz CPU clock (receiver `RX_CPU_MAX_MHZ`, since FW 2.17.0; sender `CONFIG_ESP_DEFAULT_CPU_FREQ_MHZ_160`, since FW 2.18.0) against 240 MHz (`-D RX_CPU_MAX_MHZ=240`; for the sender `CONFIG_ESP_DEFAULT_CPU_FREQ_MHZ_240=y` in `sdkconfig.defaults`). Sender: Active current over the 34 s phase, BLE pairing time. Receiver: Active current and housing temperature, BLE pairing time, and that CAN, LoRa and the OLED behave the same. Expected saving 10 to 20 mA (datasheet). If connect or pairing timeouts show up, go back to 240.
- Measure the CAN transceiver (Rs standby against normal) and the DS18B20 once they are connected to the receiver. Their share is in no current figure.
- Confirm in the installed state that CAN RX (GPIO33) stays quiet while the bus sleeps. If it does not, build with `-D RX_SLEEP_CAN_WAKE=0`. On the bench with no transceiver the floating pin triggers a passive window after every Active phase.
- Check on the device that the DIO0 high-level wake works for TxDone as well as RxDone, and check the heap after several BLE stop and start cycles (`BleServer::start()` reuses the derived key).
- Measure the real sender deep-sleep current (ESP32 deep sleep, SX1276 sleep, OLED off, regulator, CP2102 suspended) with a microamp or milliamp meter in series with the cell and no USB. The 8-bit scope cannot resolve it. Measure the sender Active phase without USB.
- Measure the CAD scan in Sleep (`RX_LORA_CAD`, [power.md](power.md)): Sleep current with the default against `-D RX_LORA_CAD=0` in the car, CAD sensitivity at range (range test loss with both settings), the false hit rate from the `[lora] CAD scans=..` log line and the command latency. Check the duty cycle of the sender with the 2.01 s command.
- A lower quiescent-current 5 V converter for the vehicle supply: cheap buck modules draw 3 to 10 mA themselves (general figure, not measured).
- Measure BT modem sleep in Active (`RX_BLE_MODEM_SLEEP`): current and housing temperature with 1 against 0, mean CPU clock with `RX_POWER_STATS`, and app reconnects with the phone and a laptop more than 30 s after a disconnect (the case the hold does not cover). If reconnects fail, build with 0. Measure the OLED with `RX_OLED_CLOCK` 0x81 against 0x80 (off, on black, home page, all white) and check for flicker, also through a phone camera.
- Measure the parked CAN driver (`CAN_PARK_WHEN_SILENT`): Active current with a sleeping bus (app connected) with 1 against 0, and in the car that a bus wake (door, panel, heater run-on, own 60 s wake frames) unparks at once and loses no command result or trip event.
- Further options for the Active current, not built:
  - CAD scan in Active (LoRa, about 9 mA of 11 mA continuous RX, datasheet estimate). Checked in the code: the sender sends only Command and Ping, and its preamble register always holds the long `lora::kCommandPreambleSyms` (29 symbols at SF12), so every sender packet can be caught by a scan every 500 ms. Needed: a time gate in `LoRaLink::cadService()` (one scan per `RX_SLEEP_FLOOR_MS`, because loraTask runs far more often in Active than in Sleep), `loraCad` also in Active in powerTask, and a decision whether to keep continuous RX while the sender is active (`LORA_SENDER_ACTIVE_MS`) or a command job runs. Cost: about 0.25 s more latency per sender packet on average, a scan blocks loraTask for a few symbols. Measure CAD sensitivity at range and the false hit rate first (the item for Sleep above).
  - CAN sampled while the bus is awake (for example 0.5 s every 3 s) instead of continuous listening, so the APB lock is held only part of the time while driving. Estimated 5 to 10 mA while driving, where the alternator supplies the power. It would delay the trip end (ignition off for 2 s) by up to the period, the bus-asleep decision would have to run only inside the windows, and missed 0x5D3 panel frames would misclassify auxiliary heater runs. Not worth the risk unless the heat while driving matters.
  - 32.768 kHz crystal on the board: BLE with automatic light sleep (Espressif: 1.9 mA BLE modem sleep against 14.1 mA on the main crystal). GPIO32 and GPIO33 carry CAN TX and RX today, so CAN would have to move to other pins.
  - Supply the board with 3.3 V from a step-down converter instead of 5 V through the on-board linear regulator, which turns (Vin - 3.3 V) x I into heat in the case.
- A shorter `activeIdleMs` than 10 min or a shorter `RX_OLED_IDLE_MS` than 10 min for frequent use. Measure the OLED current and the housing temperature with dimming (`RX_OLED_DIM_CONTRAST`), and try `-D OLED_CHARGE_PUMP_ON=0x15` for an SSD1315 panel (a darker picture shows that it works). Decide after the Active current in the car is known.
- Unexplained in the measurements: about 9 mA less for 1.8 s right before a LoRa packet arrived (`docs/img/power/wake_tx10_zoom.png`, t = 7.9 to 9.8 s), and once a 1.5 s dip to about 10 mA in a quiet Sleep. Possibly the SX1276 state around TX and RX.
- Set a target in Ah per day for the receiver once the car Sleep and Active currents are measured.
- While the heater runs, wake the bus after the start, shortly before the expected end and after the stop, instead of every `CAN_WAKE_INTERVAL_MS` (60 s).

## Secrets in NVS and firmware update from GitHub releases

Goal: one public firmware image per role, built in CI, that fits every device. The secrets live in NVS, set from the app. The app installs a release over BLE ([ble.md](ble.md), section Firmware update over BLE). A device web server stays rejected.

Done: the config store in NVS, the setup over BLE, the removal of the compiled secrets, the release workflow (`.github/workflows/release.yml`, ran for v2.24.0) and the update over BLE on the dummy board. Open:

1. The update over BLE on a real receiver and sender.
2. Signed images (`CONFIG_SECURE_SIGNED_APPS_NO_SECURE_BOOT`), so that only signed releases install. The format can follow without a layout break: `OtaStart` would carry the signature, ECDSA P-256 with the public key in the firmware and the private key in a CI secret (the classic ESP32 has only the V1 ECDSA secure boot scheme, Ed25519 is not in mbedTLS).
3. Resume after a dropped link (not in v1), and a delta against the running image.

Flash encryption stays off, so NVS is readable from a flash dump.

## CAN heater ([can/webasto.md](can/webasto.md))

- Off was not adopted once: `bit7_tests`, marker `tx_off_bit7_10x`, 10x `5D3 80 00` during full load. The roof unit stayed at `82`. The same command worked 72 s later (`off_retry`). Cause unknown. Repeat during full load and log the 0x3E5 LED bit.
- Long sleep: check that one 0x5D3 frame still wakes the bus after at least 30 min and after a night. The gateway may sleep deeper. Keep the laptop awake with `systemd-inhibit --what=sleep:idle sleep infinity`. Switch the heater off afterwards.
- Status poll without side effects: repeat the roof unit's current 0x5D3 value as a wake frame and read 0x3E5 for about 1 s.
- Run time per mode: find where the roof unit takes 30 min (CAN heat), 20 min (panel heat) and 120 min (panel ventilate) from, and whether the panel menu can change them. It is not in 0x5D3.
- Sender of 0x5D3: roof unit or J533. This matters only if the sender behaves differently with ignition on and off.
- Bit 7 of 0x5D3 returns to `00` after clearing the fault in 6E with VCDS. Check whether ignition cycles or panel menu actions clear it without VCDS.
- Pure W-Bus ventilation: a W-Bus start from sender address 2 (instead of F) with codings 18 and 6E, possibly answering the heater's polling of the receiver (unknown). Sniffing a real VW receiver (7N0/1K0/1N0 963 513) on the W-Bus would settle the protocol.
- Fit the interior sensor (DS18B20) and test the climate control with the heater.

### Radio-start emulation (mcp-can-capture)

- Hypothesis: when a Telestart radio remote starts the heater, the heater reports it in 0x3E5 byte 0 (b0 on via radio, b1 off via radio, b2 heat, b3 vent, b7 wake Komfort-CAN), and the roof unit adopts the external start from those bits. Vent-on over 0x5D3 is never adopted: the heater ventilates (0x3E5 byte 1 = `09`, byte 7 = `01`) but the panel keeps sending `80`. [can/webasto.md](can/webasto.md) records no effect from spoofed radio bits (tests B, C, B2 to B4). `set_heater_mode(radio_emulation=true)` and `radio_impulse` remain available to retest.
- Variant: `radio_impulse(kind="on", vent_bits=True)` spoofs byte 0 = `89`, byte 1 b0 = 1 (blower request to the Climatic) and byte 7 b0 = 1 (ventilation active). The real heater keeps sending these bits as 0 every 200 ms in between.
- Variant: a VW hand transmitter sends only an ON or OFF impulse and the roof unit picks mode and run time itself (menu FERNBED). `radio_impulse` models this with 5 spoofed 0x3E5 frames, byte 0 = `01` or `02` (plus `80` with `wake_bit`), bytes 1 to 7 copied from the latest real 0x3E5, and judges success by the panel changing its own 0x5D3.

## Vehicle signals ([can/komfort.md](can/komfort.md))

- Door, bonnet, tailgate and lamp bits of 0x470: open each door (the T5 sliding doors may map to rear left/right), bonnet and tailgate, and switch turn signals and hazard lights with a marker each. Read 0x470 d0 b0/b1/b3 and d1 b1 to b5, and 0x531 (turn signal candidate: d2 low bits).
- Lock and unlock with the key with markers. Check 0x381 d0 (e-Up: `02` = doors locked).
- Windscreen heater on and off with markers. Check 0x575 d3 bit 4 (e-Up: `00`/`10`).
- Reverse towards an obstacle: check 0x497 d4 (rear tone) and d5 (front), and compare the 0x6DA function 0x13 distances against a tape measure at two or three distances (the values look like centimetres, unverified). Decoding in the receiver needs `bap_reassembly.h` wired in and a `decodePdc()` in `can_frames.cpp`.
- Speed scale: drive a steady 50 and 80 km/h against a GPS reference to settle /190 against /200 for 0x359. Drive gears 4 and 5 to extend the rpm/speed gear ratios (only gears 1 to 3 up to 35 km/h are known).
- Fuel level: read 0x621 d3 at a second level, ideally below 10 l, against the cluster, and check whether bit 7 is the low-fuel flag.
- Lights: switch the lights with a marker and read 0x635 d0 (Golf 6: bit 0 lights on, Passat B6: dash illumination in %).
- Clock counters: check whether 0x62B and 0x62D d4 wrap at 59/60 or at 255.
- 0x58C: read d0 and d7 in the captures against the Up! cluster layout.
- Stalk keys: the wiper stalk keys are decoded (see [can/komfort.md](can/komfort.md)). Open: the reason for the single repeat of each key frame group 6 to 7 s later, and the cruise control stalk keys (found nowhere yet).
- Audio text from a foreign module: text and live values show in the MFA+ audio page (see [can/komfort.md](can/komfort.md)); the page closes at every box `01` about every 10 s, accepted as is. Open: why character 10 of a line is not shown; text with music playing, where the box renews its own type `09` line every second; a safe way to hold the page (answering the box's `01` about 5 ms later collided with a box frame after about 25 s and raised 19 bus errors, see [can/komfort.md](can/komfort.md)).
- Address 0x52: find what the gateway's TP 2.0 channel to logical address 0x52 reaches when VCDS selects address 56 (the device reports "RadioSK46MID"), and why address 56 itself cannot be selected.
- Outside temperature 0x527 needs a reference.
- Drive test on the Komfort-CAN: ignition off/on/off against a multimeter (0x571), engine start and 2000 rpm, doors, lights, turn signals, reverse (0x470), steady 30, 50 and 80 km/h against GPS for speed (0x351/0x320) and RPM (0x353), coasting steps with a marker each.

### BAP cluster experiment (bench with a spare cluster only)

Text in the MFA+ now works in the car over the audio page 0x66C, without a cluster bench (see [can/komfort.md](can/komfort.md)). The phone page below stays bench-only because the car's phone FSG answers on 0x66F/0x67C and a second sender collides with it.

- Use env `cansniffer_bap` (needs `tx on`) with the console commands `bap start | stop | status | page n | key up|down|left|right|ok|back | val ... | set <cell> <type> <attr> <text> | clear | demo | ids | keybyte | keymap | frame | log on|off`. Watch `[bap] rx` and `bap status`, open the phone page in the cluster menu, try `bap page 0|1|2`, `bap val`, `bap set`. Record which cell types draw, how many characters fit and whether the cluster forgets the page after 5 s without heartbeat.
- Firmware inventory: `lib/webasto_core/bap_fsg.h` is the FSG protocol as pure logic (BAP_Config reset, GetAll answer with a 44-byte StatusAll, echo of ASG properties 0x10 to 0x12, FrameStatus answers from six transitions of a car log, segmented FrameData with at most 7 cells per message, heartbeat rotation, FrameDataAck, frame spacing, key frames; tests in `test/test_bap_fsg/`). `lib/webasto_core/bap_demo.h` holds three demo pages (tests in `test/test_bap_demo/`).
- Guessed in the code: heartbeat period and OperationState of LSG 0x2B (from a rear view camera log), StatusAll layout beyond the 44 bytes, FrameStatus rules beyond the six car-log lines.
- Known about the display: the phone page (frame 7) of LSG 0x2B has four visible cells on a bench cluster (about 15, 9, 8 and 8 characters). Text is UTF-8, icons are private-use characters (a wrong one draws a box). Cell types: 0x00 string, 0x01 directory, 0x02 file name, 0x03 phone number, 0x04 menu item, 0x05 check box, 0x06 radio button, 0x07 speller, 0x08 sub menu. Attribute bits: 0x80 visible, 0x08 activated, 0x04 selected, 0x02 focused, 0x01 selectable. Only plain strings were seen in a car log, so how the cluster draws the other types is untested. Key codes on 0x5C1 (Passat B7): up `22`, down `23`, left `09`, right `0A`, OK `28`, back `29`.

### Overrun detection and charging

- Overrun detection with the Antrieb-CAN: record both buses in the same drive with a `mark_event` at the same moments, using a second listen-only sniffer (ESP32 + SN65HVD230). Motor_1 pedal, idle flag and torque are then the ground truth for rule B. Decide between a rule from speed, RPM and deceleration and the second sniffer on the Antrieb-CAN.
- Board battery: photograph the separation relay and note its type, control wire (D+ or terminal 75X) and fuse. Record 0x571 together with a multimeter and a clamp meter on the board battery line, and check whether 0x570, 0x578 or 0x392 ever appear. Measure the voltage across the relay contacts.
- Overrun charging: the ESP32 takes over the board battery separation relay and closes it only in overrun. Requirements: fail-safe (the factory control signal runs through the NC contact of an ESP32-driven relay), connection open with engine off and while cranking, minimum on and off time of 5 to 10 s with hysteresis (a discharged battery draws tens of amps on closing), keep the factory fuse and relay rating or limit current with a DC-DC charger, engine-running qualifier (rpm above idle or 0x571 above about 13.5 V), stop when the board battery is full (ADC at the pole). A LiFePO4 takes whatever the alternator delivers, also at idle, so a DC-DC charger with a current limit matters more than the overrun logic.

## LoRa protocol and radio ([protocol.md](protocol.md), [radio.md](radio.md))

- Range test power: pings and pongs go out at the level the radio holds. With Auto on, the level does not step and the receiver does not follow. Decide whether the test should force a fixed level or run its own Auto.
- Measure the real range per profile (SF11 CR4/7 against SF12 CR4/5) and the real sensitivity. No measured figures are in the docs.
- Confirm the regulation reference (Bundesnetzagentur Vfg. 91/2025, 10 mW ERP, 10 % duty cycle, band 433.05 to 434.79 MHz) against the published text. It was taken from the old README and could not be checked from the code.
- Confirm the 868/915 MHz result (RSSI -157 dBm, antenna tuned for 433 MHz) on the current boards.
- Stale code comments: `include/project_config.h` carries km range guesses for SF7/SF11/SF12. The unused enums `MsgType::Ack` and `HeaterState` and the constant `SENDER_CMD_ACK_TIMEOUT_MS` can go.
- `src/loratest/main.cpp` still lists 868E6, 866E6, 915E6 and 869.5 MHz and uses the old SF7 profile. Decide whether to keep it.

## Firmware behaviour ([firmware.md](firmware.md))

- Arduino 4.0 / ESP-IDF 6.1.1 (pioarduino 61.04.00) is the build platform. The receiver runs on the generic ESP32 dummy board (`receiver_dummy`); the sender and the real boards have not run it. Compared with esp-nimble-cpp, the Arduino 4.0 BLE library needs about 43 KB more flash on NimBLE and about 250 KB more flash and 11 KB more RAM on Bluedroid, so esp-nimble-cpp stays.
- Before the IDF 6 build goes into a car, flash one board pair and check: LoRa decrypt and MAC (AES-CTR and CMAC use the mbedTLS 4 private API; the dummy has no radio), BLE reconnect with `CONFIG_BTDM_CTRL_MODEM_SLEEP=n`, and the CAN ISR during flash writes (`esp_ringbuf` moved to flash, `CONFIG_RINGBUF_IN_IRAM` is off and the project uses no ring buffer). On the dummy the handshake, the sealed Info and Status, 16 consecutive wakes from a phone app and the update over BLE work. Not run on a device: the NimBLE host task stack depth after a handshake.
- Measure IDF 4.4 (v2.21.2) against IDF 6.1 (v2.22.0) with the same bench setup for Sleep, Active and the Passive window. The sources found contain no measured IDF 4.4 against 6.x comparison for the original ESP32.
- IDF 6 Sleep option that applies to the ESP32 and is untested: `CONFIG_ESP_SLEEP_SET_FLASH_DPD` (ESP32 support unknown). `esp_pm_dump_locks()` prints the lock table.
- Not available on this board in IDF 6.1.1: `CONFIG_PM_POWER_DOWN_CPU_IN_LIGHT_SLEEP` and `CONFIG_PM_POWER_DOWN_PERIPHERAL_IN_LIGHT_SLEEP` (both depend on SoC support the ESP32 lacks), the BT low-power clock without a 32 kHz crystal (the BT controller keeps the light-sleep lock, documented as intended), TWT, and the LP core. The SPI and I2C PM-lock changes of the new drivers do not reach the project: the Arduino HAL writes the SPI registers directly and uses the legacy I2C driver.
- The legacy TWAI driver is deprecated in IDF 6. The node API holds a PM lock while it is enabled and the controller stops in sleep. The receiver already uninstalls the driver in Sleep, so the lock does not matter there. Whether TWAI can wake light sleep is not confirmed.
- Still to check in `sdkconfig.defaults`: whether the observer still needs `CONFIG_BT_NIMBLE_ROLE_CENTRAL=y`.
- History in flash, open checks (FW 2.2.0, not measured on hardware):
  - A sector erase stalls both cores for about 30 to 50 ms (flash cache off), once per 226 buckets (about every 7.5 h). Check that the CAN controller's receive buffer covers it on a busy bus (`CONFIG_TWAI_ISR_IN_IRAM`).
  - Time of the boot scan of all sector headers (`[hist] flash log ... opened in N ms`).
  - Duration of a full download over BLE, and the app with 65535 records.
  - Wear: one erase per sector per lap, a lap takes years (estimate).

- `backoffMs[2]` (10 min) in `ClimateParams` is never reached, because `maxFailures` 3 latches `Failed` on the third failed start. Drop the entry or raise `maxFailures`. `Failed` clears only with a new session. Decide whether a latched session should retry after a longer pause.
- The menu item Klima starten on the sender uses the sender's own remembered target and duration (20 degC, 120 min after every reset). A `ClimateSet` from the app does not update them, and only the serial command `climate <C> <min>` does. Decide whether the sender should adopt the values of the last BLE `ClimateSet` or the receiver's stored session.
- The receiver menu sends commands without reporting their result. The overlay reads Gesendet whenever the command was queued, also when the heater later refuses it.
- With `UI_LANG_EN` these texts stay German or mixed: the failure reasons of a sender job (nicht uebernommen, nicht unterstuetzt, kein Bus), and the range test screen (Ping, ok, RTT). Route them through `UI_TXT`.
- A Query from the menu or BLE before any sender packet has arrived since boot transmits one status (`shouldSendStatus` with `forceNow` and `everRequested` false, covered by `test_force_without_any_request_sends_ack`). Decide whether the receiver should stay silent until a sender has spoken.
- Core, priority and stack of the sender `loopTask` are not set in the repository. Read them from the running firmware (`uxTaskPriorityGet`, `rt::logStackWatermarks`) and record them.

## W-BUS ([wbus.md](wbus.md))

- QueryStatus over W-BUS does not poll the bus. `CommandRouter::route` (`src/receiver/command_router.cpp`) only forces a LoRa status and reports Ok. To make Query useful in the `receiver_wbus` build, submit a heater request that triggers one `pollOnce` and opens a short poll window, so the answer reflects the heater and not the last poll.
- The W-BUS build (`[env:receiver_wbus]`) compiles on IDF 6.1.1 but has not run since the move to ESP-IDF. Run it against the bench simulator, then against a real heater.
- Keep-alive (`0x44`) and renewal are implemented in `WBusSimple` (`needsKeepAlive` every 10 s, `needsRenewal` under 30 s remaining) but `HeaterWBus` never calls them. Decide whether a heater needs them for runs longer than its own timeout, test on hardware, then wire them into `wbusTask` or delete the code.
- Ventilation (`0x22`) is implemented in `WBusSimple::startVentilation` and handled in `HeaterWBus`, but no command source produces `CmdKind::Vent` (`rt::CmdType` has no ventilation entry). Add the command path (LoRa, BLE, menu) or remove the code.
- Map more of the status to the snapshot: heating power (TLV ID `0x11`, scale unknown), flame, fuel, error codes, and the page `0x03`, `0x04`, `0x06` readers that exist but are not called. Needs captures from a real heater to fix the scales.
- Operating state labels in `WBusSimple::opStateToStr` are unverified, and the receiver maps every code except `0x04` and `0x00` to Heating, so Cooling and ventilation read as heating. Map the codes from a heater capture.

## MQTT and Home Assistant ([mqtt-ha.md](mqtt-ha.md))

The firmware has no MQTT; the app relays the status ([mqtt-ha.md](mqtt-ha.md), section Relay by the app). The app sends no discovery, so the dashboard entities below have no publisher yet.

- Add discovery entities for the climate status (`state.climate`: off, idle, starting, heater_running, pause, sensor_fault, low_board_battery, failed) and the remaining session time (`state.remaining`, min). The JSON already carries both, so the dashboard cannot show "Klima pausiert" or "Klima bis ..." only for lack of entities.

## BLE and app ([ble.md](ble.md))

Victron SmartSolar readout (FW 2.7.1, [ble.md](ble.md), section Victron SmartSolar). Nothing of it ran against a real charger or on a board yet. In this order:

- Set the key from the app and watch the log line `[victron] records ok= bad= other_key=` every 60 s in Active. `ok` rising: the offsets are right. `bad` rising with `other_key` at 0: the offsets or the counter block are wrong, compare one raw record (manufacturer data hex) with the keshavdv decoder. A high `other_key`: a neighbour's charger. Also check the decoded values against VictronConnect (battery voltage, PV power, yield, state) and the load current field, which is not decoded.
- Measure the advertising interval of the charger without a connected VictronConnect (the research confirmed about 350 ms only while one is connected). It sets whether the 6 s listen phase (`listenMs`) is enough: with an interval of 1 s and a 50 % scan duty cycle a first record within 6 s (BLE start included) is likely but not certain. Raise `listenMs` or wait for the first record if records are missed.

- Scan next to the GATT server: free heap and the `rt::logHeap` lines with the observer and central roles compiled in.
- Phone connect while the scan runs: the scan stops on the next 100 ms tick after the connect. Measure connect and handshake time with the `ble_auth` tool (before: connect 2.8 s, handshake 0.35 s) and check that reconnects do not fail more often (ATT 0x0E, see [power.md](power.md), BLE in Sleep).
- Scan parameters: 100 ms interval and 50 ms window are a guess. Try a larger window if records are missed, a smaller one if the handshake suffers.
- Hold a key set, power-cycle the receiver, and check `[victron] key from NVS`, then clear the key from the app and check that the SOLAR page disappears.
- Confirm the VictronConnect menu path in the app hint text ("Produktinfo, Instant Readout").

- Measure the app handshake on a phone against a real receiver and sender: connect time, handshake time, free heap after connect.
- Test a wrong passphrase in the app end to end (expected: "Passphrase falsch", no retry loop).
- Test two phones connected at once (`CONFIG_BT_NIMBLE_MAX_CONNECTIONS` is 2, `BleServer` has 3 session slots), including notifications per connection and a history download while the second phone is connected.
- Test a full history download from the app on a device (`OP_HISTORY_GET` with `maxAgeMin` 0).
- Test the automatic reconnect of the app against both roles (`Webasto-RX-XXXX`, `Webasto-TX-XXXX`).

Debug log and console over BLE (FW 2.15.0, [ble.md](ble.md), section Log and console). Built and host-tested, not run on a board. Open:

- Flash the receiver, subscribe from the app and check that `[can]`, `[climate]`, `[ctrl]` and `[power]` lines arrive, that `status`, `can`, `can wake` and `txpower` answer, and that a second phone and a disconnect during the stream behave.
- Heap and stack: the 4 KB ring is static. Read `[diag] heap` and `rt::logStackWatermarks` with the log running next to a history download. Notification throughput during a CAN burst (`[log] dropped N` shows the loss).
- A line buffer over Sleep (kept and sent at the next connect) is not built. Its RAM cost has to be measured against the free heap first (about 75 KB free, 33 KB minimum since boot in the car).
- `ble_log` and `ble_command console` of `mcp-serial-debug` are host-tested only. Not run against a board.
- Sender: no log and no console.

## Hardware ([hw/README.md](hw/README.md))

- The external VBAT divider on GPIO35 and the DS18B20 on GPIO13 are described from the code and the pin comments. The power measurements in [power.md](power.md) were taken without them connected. Measure with both fitted.
- Check stack watermarks and free heap with BLE and LoRa running together, and check that LoRa timing does not shift.

### Receiver dash case (hw/case)

- Measure the VW T5.2 dash frame thickness `t`, then set `HOOK_Z = FLANGE_T + t` and `END = HOOK_Z + 1.2`. The clips reach only 1.5 mm past the 12 mm walls, so check that they latch on the real dash.
- Check the 66.5 mm wide walls against the 62 mm dash opening with a test print up to z = 14 mm before the full print.
- Print the current version and measure the tab stiffness (estimate: about 0.8 N per mm of travel). Adjust `BEAM_L` and `BEAM_W` afterwards.
- Look at a cross-section of the tabs and clips. Only numbers and screenshots have checked them so far.
- Check button and USB positions against the real board (they come from a product photo).

## Trip logger ([firmware.md](firmware.md))

- Drive test (FW 2.3.0, nothing measured in the car yet): start, drive, stop, ignition off, with the cluster odometer written down. Check the departure km, the arrival km, the 2 s ignition-off end, a fuel stop (engine off, ignition on) and a stall.
- Check that the CAN peek sees a wake in the hold-off: lock the car, unlock, wait 2 minutes, start the engine; the trip must have a departure.
- Measure the parked current with the peek (one look every 10 to 60 s while another unit keeps the bus awake).
- Journeys: the app merges trips into journeys only for the Nextcloud upload (`Journeys`, a pause below 30 min joins, no join across a stop at home); the list on the screen shows single trips. Check it in the car: a fuel stop must stay one journey, a stop at home must split it. Open: a duplicate row when the answer of Nextcloud is lost after the row was stored, and a retry without a new visit (WorkManager with a network constraint).
- `TimeSet` from the app only reaches the car when the phone connects; a trip logged before that and without NTP stays undated until the next fix of the same run.

## Native Android app as the vehicle link (core, forwarding and release pipeline built)

Goal: a native Android app notices when the phone is at the car, reads the odometer and the trips over BLE, keeps the logbook on the phone, writes the finished journeys to a Nextcloud table and relays status to MQTT. The receiver has no WiFi, so the phone is the only uplink. The app is the only client of the BLE profile, see "Not in the app yet".

- **Status.** `android/app` (package `dev.webasto.app`, [README](../android/app/README.md)) does the visit flow: the CDM presence event starts a foreground service, which connects, runs the handshake, reads the Status, sets the receiver time, downloads the trips, merges them into a Room database, shows them with a CSV export, then sends the status to MQTT and the finished journeys to a Nextcloud table. It holds the link while the ignition is on (ride-along) and installs firmware updates from the GitHub release over BLE. `android/protocol` holds the protocol layer (its tests read `android/protocol/src/test/resources/vectors.json`), `android/logbook` the trip merge, the journeys, the CSV, the MQTT messages, the home flags and the visit policy, `android/spike` the wake measurements below. Verified on the phone with the dummy receiver: a killed app wakes, connects and finishes a visit in about 3 s after the wake, and the update from the v2.24.0 release ran through the app. Not verified: the trip download, merge and CSV against a receiver that holds trips (unit tests only), restore from a backup, a phone reboot, other phones, the ride-along and the home flag in the background in a car. The Nextcloud upload and the MQTT relay ran against a test table and a test broker, not in daily use. The signed release job ran for v2.24.0.
- **Presence.** Two mechanisms work on the test phone, see "Measured". `CompanionDeviceManager` presence observing needs a one-time association (permission `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE`, `uses-feature android.software.companion_device_setup`, otherwise `associate()` throws). It matches on the device address, not the service UUID. From API 36 use `ObservingDevicePresenceRequest` with the association ID, because `startObservingDevicePresence(String)` and `onDeviceAppeared()` are deprecated. The alternative is `BluetoothLeScanner.startScan` with a `PendingIntent`, a `ScanFilter` on the service UUID and `CALLBACK_TYPE_FIRST_MATCH | CALLBACK_TYPE_MATCH_LOST`; it needs no association and only `BLUETOOTH_SCAN`. Neither is chosen yet. Both systems report a device as present for about 10 s per sighting, so the app must debounce appeared and disappeared events over several beacon windows.
- **Beacon.** The receiver advertises only in Active, that is from ignition on and 30 s after `vehicleOn` drops ([power.md](power.md)). That covers "ignition on, read km, start the trip" without firmware changes. Detecting the phone at unlock needs BLE in the CAN peek window (1.5 s) or advertising in Sleep, and the current cost is not measured. The advertisement carries the service UUID only, no odometer and no position. Km and trips are read after the existing handshake ([ble.md](ble.md)).
- **Data.** The app gets the odometer from Status byte 20 and the trips from `TripsGet` (the receiver keeps the newest 128). It stores the logbook on the phone (encrypted storage, decide on Android backup) because it holds times and places.
- **Uplink.** The ESP32 cannot use the phone as a Bluetooth hotspot: that needs Bluetooth Classic PAN, the receiver runs NimBLE only, and PANU in ESP-IDF is not verified. Instead the app relays the status from BLE to MQTT over the phone's mobile data; the trips stay in the app, the receiver publishes nothing to MQTT. Home Assistant gets data only while the phone is in range.
- **No WiFi in the firmware, shipped** ([firmware.md](firmware.md), section Build without WiFi): every environment builds with `WEBASTO_NO_WIFI`, the update runs over BLE. The time comes from the phone (`TimeSet` in every visit), the home flags from the phone's WiFi name at the download ([android/app/README.md](../android/app/README.md), section Home flags), and the setup sends no WiFi and no MQTT. Open: the ride-along (the app holds the link while the car runs and evaluates the home flags at ignition off) and the ignition-off burst have not run in a car. The current of the receiver in Sleep and Active against the former WiFi firmware is not measured ([power.md](power.md), section Build without WiFi).
- **One client.** The app is the only client, so GATT layout, handshake, status parser and trip format exist once.
- **Measured** (proof of concept in `poc/` on the branch `worktree-poc-scan-variant`: an ESP32 with NimBLE advertises a test UUID for 30 s and is silent for 30 s, advertising interval 1.0 s, phone beside it at RSSI -32 to -39 dBm; one phone, a Xiaomi 2107113SG with the custom ROM InfinityX, Android 17; the app process is killed before every window). A window counts as a hit when `onDeviceAppeared` or `scanMatch` arrives while the beacon is on; the first window after a phase change is dropped; `poc/windows.py` counts from the raw log lines.

  | Phase | CDM, `force-stop` | PendingIntent scan, `LOW_POWER`, `kill -9` |
  |---|---|---|
  | screen on, charging | 2 of 4, median 4.8 s | 3 of 3, median 7.6 s |
  | screen off, charging | 6 of 7, median 7.0 s | 7 of 8, median 13.7 s |
  | deep Doze | 7 of 7, median 12.7 s | 5 of 8, median 12.9 s |
  | standby bucket `restricted` | 2 of 5, median 6.9 s | 2 of 3, median 19.6 s (run cut short) |

  Both start a dead process. Latency runs from 0 to about 30 s, so it is seconds to half a minute after the beacon starts. That is enough for "ignition on, read the odometer, start the trip" and not for detecting the phone inside the 1.5 s CAN peek. About one window in four had no hit. The presence stayed 9.8 to 10.0 s per sighting (sometimes 19.5 s) whether or not the beacon kept sending. The scan with `LOW_LATENCY` delivered in earlier runs of 3 to 6 windows per phase; those logs were overwritten and not counted per window. Test pitfalls: `adb shell am crash` marks the app as a bad process and the scan then delivered 0 of 6 windows (the cause is inferred from the difference to `kill -9`), so kill with `run-as <package> kill -9`; `force-stop` on the scan variant is untested; the Gradle debug key must stay the same between builds or `adb install` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Battery cost is not measured: `current_now` is `Permission denied` over `adb`, and `dumpsys batterystats --charged <package>` gives a per-app figure only while the phone runs on battery, so a measurement needs Wireless debugging and about an hour per variant.
- **Power** (research only, no measurement). The CDM service runs its own BLE scan with `SCAN_MODE_LOW_POWER` and `CALLBACK_TYPE_MATCH_LOST`; its filter, match mode and screen-off behaviour are unconfirmed. For a filtered scan the found and lost tracking can run in the Bluetooth controller when the chip supports it (`isOffloadedFilteringSupported()`), so the application processor would wake only on an event; inferred and not tested. No primary source gives mA for either way. An own scan has the limit of 5 starts per 30 s and a downgrade of long scans; whether CDM is exempt is not confirmed. Until a battery measurement exists, the choice rests on set-up effort and reliability.
- **Short advertising burst** (built in the receiver, see [ble.md](ble.md)). Measured with the POC beacon at 100 to 110 ms instead of 1.0 s (PendingIntent scan with `LOW_POWER`, `kill -9`, 30 s windows):

  | Phase | beacon 1.0 s | beacon 100 ms |
  |---|---|---|
  | screen on, charging | 3 of 3, median 7.6 s | 3 of 3, median 7.3 s (2.0 to 7.3 s) |
  | screen off, charging | 7 of 8, median 13.7 s | 6 of 6, median 3.7 s (0.3 to 9.4 s) |
  | deep Doze | 5 of 8, median 12.9 s | 6 of 6, median 5.4 s (0.7 to 9.2 s) |
  | standby bucket `restricted` | 2 of 3, median 19.6 s | 3 of 4, median 8.3 s (7.2 to 10.8 s) |

  Hits per window rise from 17 of 22 to 18 of 19, which 19 and 22 windows do not prove. The median latency is unchanged with the screen on and falls to 0.3 to 0.4 of the 1.0 s value with the screen off, in Doze and in `restricted` (3 to 6 windows per phase); the longest wait is 10.8 s instead of 29.7 s. With the screen on it reaches 7.3 s where the AOSP scan values give at most about 1.4 s, so the real scan window is longer or the process start costs seconds; the two are not separated. The CDM way was not measured with the fast beacon. The firmware burst itself has not run on the car or against a phone yet.
- **Wake gate** (spike `android/spike`, package `dev.spike.wake`, same phone, Android 17). The app is killed with `run-as <package> kill -9`, then the receiver (dummy board, env `receiver_dummy`, burst at 100 ms) is reset, so BLE starts and the burst runs. The PendingIntent scan (`LOW_POWER`, `FIRST_MATCH | MATCH_LOST`, UUID filter) wakes the app, which connects GATT, sets MTU 247, runs the handshake and reads the first Status. Two ways to connect were compared, 4 cycles per phase:
  - Connect inside the broadcast receiver with `goAsync()` (`rx`): 16 of 16 cycles reached the Status. The handshake finished 1.8 to 2.8 s after the wake (median 2.1 s) in every phase. The wake came 3.5 to 33.3 s after the receiver reset, which includes about 1.5 s of receiver boot: median 5.0 s with the screen on, 9.7 s with it off, 19.2 s in deep Doze, 12.5 s in `restricted`. The 33.3 s case was close to the end of the receiver's Active window.
  - Start a foreground service of type `connectedDevice` from the receiver (`fgs`): `startForegroundService()` threw `ForegroundServiceStartNotAllowedException` in all 13 wakes of the first three phases and the first `restricted` wake, so no link was tried. In the later `restricted` cycles no wake arrived at all (3 cycles, cause not examined).
  The permissions are declared and granted (`BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS`), and a missing permission would raise a `SecurityException`, so the refusal comes from the background start restriction. Android's list of exemptions has no entry for a BLE scan result delivered by `PendingIntent` ([restrictions-bg-start](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)); it does list a disabled battery optimization and the Companion Device Manager with the permission `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND` or `REQUEST_COMPANION_RUN_IN_BACKGROUND`. With the battery optimization off for the app (`dumpsys deviceidle whitelist +dev.spike.wake`) `fgs` reached the Status in 3 of 3 cycles (screen on and off, handshake 1.8 to 2.0 s after the wake, wake 3.3 to 3.5 s after the reset); in a fourth cycle no wake arrived. The missing wakes (3 in `restricted` before, 1 now) are not explained.
  With a Companion Device Manager association (`cdm`: association once through the chooser, `startObservingDevicePresence`, `CompanionDeviceService`, only the permission `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`, battery optimization on, no PendingIntent scan running) the foreground service started in every wake and the link reached the Status in 16 of 16 cycles over the four phases, handshake 1.8 to 2.6 s after the wake. Wake after the receiver reset, median: 21.8 s with the screen on (13.4 to 22.6 s), 9.5 s with it off (7.6 to 12.4 s), 10.8 s in deep Doze (8.8 to 15.1 s), 2.8 s in `restricted` (2.1 to 16.0 s). A first run of the screen-on phase right after the association delivered no wake in 4 of 4 cycles and did not repeat in a second run; the cause is not known.
  So the link works inside the receiver, and a foreground service for longer work needs either the CDM association or the user turning the battery optimization off for the app. CDM needs one chooser tap and no setting change; the PendingIntent scan needs no association and wakes faster with the screen on (median 5.0 s against 21.8 s, 4 cycles each). Expedited work through WorkManager is not tested. The receiver stays Active as long as a client is connected ([power.md](power.md)).
- **Open:** a long job after the wake (WorkManager as a third carrier), the screen-on latency of CDM against the scan, the split of the screen-on latency, the extra current of the burst in Active, battery cost of CDM against the scan, survival of a phone reboot and a Bluetooth restart, other phones and stock ROMs (vendor battery optimisation may throttle scans), Active-state advertising range in the car, current of advertising in Sleep, PAN support in ESP-IDF.

### BLE OTA

Built and measured on the dummy board ([ble.md](ble.md), sections Bulk transfer and Firmware update over BLE): about 60 kB/s, 1.04 MB compressed in 10 to 17 s, cancel, wrong hash and a reset in the middle behave as designed. Open:

- A real receiver and a real sender (see Next steps at the bench).
- Two of three updates from the release (2.24.0 to 2.28.0, 2026-12-18, dummy board, one phone) ran at 5 to 6 kB/s with about 500 NAKs and ended in the transfer timeout, the third took 17 s. The firmware and the Bluetooth code of the app were the same in all three. Cause not found: look at the connection parameters the phone really uses during the transfer and at the frames the board loses.
- Resume after a dropped link, signed images and a delta update (see Secrets in NVS).
- A hint in the app for a device on firmware older than 2.24.0, which has no BLE update and refuses the Install button.
- The old WiFi update of a 2.23.0 device installs the CAN `receiver.bin` also on a W-BUS receiver. Such a device needs the cable once.

### Not in the app yet

The app has no counterpart for these, each left out on purpose or for later:

- Settings for the fuel unit, the 24 hour clock and keep-screen-on.
- The clear action of the Daten card (delete the stored history and trips).
- The automatic jump to Einstellungen after a wrong passphrase. The connection card says "Passphrase falsch" and the user opens Einstellungen, Zugang.
- A setup chooser for a new unit. The setup targets the selected unit, which has to be associated first.
- Toasts and haptic feedback.
- Localized visit messages. Visit and trip texts stay German (`Texts.kt`, `TripFormat`) because they are stored or covered by tests.

Open:
- Whether the history download, up to 65535 records, is fast enough on the app's link. The download time is not measured.
- On-device checks not done yet: rotation, the Home key, the setup against real hardware.
- The Hell and Nachtlicht themes are not checked on the phone.
- Whether UI tests run on the JVM (screenshot tests) or need a device.
