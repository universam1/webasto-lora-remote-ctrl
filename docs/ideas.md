# Ideas and open items

Planned work, untested hypotheses and known gaps. The reference docs hold verified facts only and link here.

## Next steps at the bench

State on 2026-12-02: everything below is in `main` (firmware 1.4.2, tag `v1.4.2` with a GitHub release), builds, and passes the native tests (354) and the PWA tests (152). Nothing has run on a board. Do these in order, each one needs the previous.

1. Prepare the machine. Copy `include/credentials.h.template` to `include/credentials.h` and fill it in (real WLAN, MQTT, a `BLE_PASSPHRASE` of 12 or more characters, `LORA_PSK_HEX` from `openssl rand -hex 16`, the same on both boards). Without `pio` use `uvx --from platformio pio ...`. Native tests: `tools/run_native_tests.sh`.
2. Flash both boards over USB: `pio run -e sender -e receiver -t upload`. This one flash is required, the bootloader now has rollback (`CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE`) and an update never replaces the bootloader. Check the boot log: `[secrets] ... from the build`, on the sender `[LORA] preamble 29 symbols`, `[LORA] Init OK` on both.
3. Measure the CAD scan in Sleep ([power.md](power.md), section LoRa scan in Sleep, and the CAD item under Power and battery below). Type `sleep` on the receiver console to skip the wait, then send a sender query from the sender menu. Expect a hit and a reply within about 1 s. The log line `[lora] CAD scans=.. hits=.. false=..` shows scans and false hits. Compare the Sleep current with `-D RX_LORA_CAD=0`. If no scan ever hits, check the CAD op mode (0x87) and the DIO0 mapping (0xC0) first. Run the range test (`ping` on the sender) with both settings.
4. Provision a board ([ble-pwa.md](ble-pwa.md), section Provisioning). Menu item Einrichten on the receiver, the 10 character code appears on the OLED, then the PWA, settings, Gerät einrichten. Send the keys and the WLAN, then COMMIT. After the restart the log must say `[secrets] ... from NVS`. Then the sender with the same passphrase and LoRa key. Check that the LoRa link, BLE and MQTT still work, and that a CLEAR (new window) returns the board to the compiled values.
5. Test the update ([ble-pwa.md](ble-pwa.md), section Firmware update). Both boards must be provisioned first, else the update is refused. A board running `1.4.2` answers "already up to date" against the release `v1.4.2`, which already proves the GitHub tag lookup. For a real install bump `FW_VERSION` (for example to 1.4.3), push, tag `v1.4.3`, wait for the release, then start the update from the PWA, the menu and the MQTT button `update`. Watch: the download through the redirect to `objects.githubusercontent.com` (HTTP buffer size is a guess), the heap line `[fwu] start ... largest` (a TLS handshake needs about 40 KB next to NimBLE and WiFi, most critical on the sender), the restart, and the rollback: the new image confirms itself after 20 s of running, a reset before that must fall back.
6. Only after 4 and 5 work on both boards: step 5 of the secrets plan below, remove the compiled secrets (`credentials.h`, `tools/ble_key.py`, `ble_key.h`, the dummy values in `firmware.yml` and `release.yml`, the asserts in `project_config.h`). Doing it earlier breaks the only builds that work.
7. Then the remaining measurements in the sections below: CAN Rs wire (9.3 mA), climate in Sleep over a night, Sleep and Active current in the car without the CP2102.

Known risks to look at while doing this: BLE and WiFi together on the sender (never run), `bleTask` stack raised to 8192 without a measurement (`rt::logStackWatermarks`), the sender image is now 1.3 MB of a 1.9 MB slot, a wrong LoRa key stops the radio link (way back: Einrichten window, CLEAR, or USB).

## Power and battery ([power.md](power.md))

- Solder the wire from SN65HVD230 pin 8 (or its pad) to GPIO33 on the TTGO (left header, between GPIO32 and GPIO25, labelled XTAL32). A 1 kOhm series resistor is optional. Flash the receiver with `CAN_RS_PIN=33` (already set in `[env:receiver]`). Check with a scope or multimeter that pin 8 sits at about 3.3 V while idle and near 0 V during a wake frame or a heater command, and that the command still works. Then measure the supply current with the bus asleep, with `CAN_RS_PIN=33` and with `-1`. Expected difference: about 9.3 mA (datasheet 9.6 mA at 3.3 V minus 0.33 mA through the 10 kOhm pull-down). Also check about 10 kOhm from pin 8 to GND on the module, unpowered.
- Flash the climate-in-Sleep firmware (ctrlTask keeps running in Sleep, `ClimateOutput::requestBusWake`) and try it in the car: a Heat request on a sleeping bus must work after the receiver's own wake (`HeaterCan::startPending` waits up to 3 s for it). Measure the real current over a night and replace the unverified climate-in-Sleep row in the battery table.
- Measure the 12 V input current in the car (Sleep, Active, climate night), including the converter's own quiescent current, to replace the assumed 85 % converter efficiency and the 12.6 V battery voltage.
- Measure Sleep with a floating supply (no USB to the PC, probe ground on the shunt, x1 probes, 0.5 V range: a few mA per code) to resolve the Sleep current and the CP2102 share better than +-15 mA.
- Measure Active in the car with the CP2102 suspended and the OLED off and on, to replace the derived 120 to 130 mA. The only capture with the CP2102 suspended and the CPU at 240 MHz (BLE kept on in Sleep) read 135 to 142 mA.
- Measure the CAN transceiver (Rs standby against normal) and the DS18B20 once they are connected to the receiver. Their share is in no current figure.
- Confirm in the installed state that CAN RX (GPIO25) stays quiet while the bus sleeps. If it does not, build with `-D RX_SLEEP_CAN_WAKE=0`. On the bench with no transceiver the floating pin triggers a passive window after every Active phase.
- Check on the device that the DIO0 high-level wake works for TxDone as well as RxDone, and check the heap after several BLE stop and start cycles (`BleServer::start()` reuses the derived key).
- Measure the real sender deep-sleep current (ESP32 deep sleep, SX1276 sleep, OLED off, regulator, CP2102 suspended) with a microamp or milliamp meter in series with the cell and no USB. The 8-bit scope cannot resolve it. Measure the sender Active phase without USB.
- Measure the CAD scan in Sleep (`RX_LORA_CAD`, [power.md](power.md)): Sleep current with the default against `-D RX_LORA_CAD=0` in the car, CAD sensitivity at range (range test loss with both settings), the false hit rate from the `[lora] CAD scans=..` log line and the command latency. Confirm the CAD op mode and the DIO0 mapping against the datasheet on a scope or by the log. Check the duty cycle of the sender with the 1.84 s command.
- A lower quiescent-current 5 V converter for the vehicle supply: cheap buck modules draw 3 to 10 mA themselves (general figure, not measured).
- A shorter `activeIdleMs` than 10 min or a shorter `RX_OLED_IDLE_MS` than 30 min for frequent use. Decide after the Active current in the car is known.
- Unexplained in the measurements: about 9 mA less for 1.8 s right before a LoRa packet arrived (`docs/img/power/wake_tx10_zoom.png`, t = 7.9 to 9.8 s), and once a 1.5 s dip to about 10 mA in a quiet Sleep. Possibly the SX1276 state around TX and RX.
- Set a target in Ah per day for the receiver once the car Sleep and Active currents are measured.
- While the heater runs, wake the bus after the start, shortly before the expected end and after the stop, instead of every `CAN_WAKE_INTERVAL_MS` (60 s).
- Event-driven passive windows, for example once after ignition off, in addition to the 12 h timer.

## Secrets in NVS and firmware update from GitHub releases

Goal: one public firmware image per role, built in CI, that fits every device. The secrets live in NVS, set from the PWA. The device pulls releases from GitHub on request (PWA or menu). Today `LORA_PSK_HEX`, the BLE key (derived from `BLE_PASSPHRASE` by `tools/ble_key.py`) and the WiFi and MQTT values are compiled in, so a public release would carry dummy values or leak real ones. Rejected for now: BLE image upload (needs a chunked, sealed transfer and is slow) and a device web server (needs the image built by hand with the secrets in it).

Steps, in this order. Each one leaves the build working.

1. Config store in NVS with fallback. Done in the tree (`lib/common/secrets.*`, `lib/webasto_core/secrets_codec.h`, tested natively), reading only: the LoRa key, K and the WiFi and MQTT values come from a valid NVS record or else from the build. Nothing writes the records yet, so the NVS path is unverified on a device. At boot the device reads each secret from NVS and falls back to the compiled value, so existing builds keep running. Covers the LoRa key (16 bytes), the BLE key K (32 bytes, the derived key, so the device stores no passphrase), three WiFi slots and the MQTT broker, port, user and password. The MQTT client id stays compiled in, it is no secret and the discovery unique ids use it.
2. Provisioning over BLE from the PWA, as a setup page. Done in the tree, see [ble-pwa.md](ble-pwa.md), section Provisioning, but a menu item opens the window instead of a long press, and there is no factory reset by button. Unflashed and untested on a device. The original idea: A device without a BLE key in NVS, or after a long press on the button (factory reset of the secrets), opens a provisioning window of about 2 minutes after a button press. Only inside it does the device accept the keys and the WiFi and MQTT values. The OLED shows a 6 digit code that the PWA must send with the first frame, so a phone nearby during the window cannot take over the device. Sender and receiver get the same LoRa key and BLE key, so the PWA provisions both in turn. A wrong LoRa key stops the radio link, the factory reset is the way back, USB the last resort.
3. Release workflow in CI. Written (`.github/workflows/release.yml`, [firmware.md](firmware.md), section Release images), not run on GitHub yet. The original idea: A tag builds the sender and receiver images without `credentials.h` and attaches `sender.bin` and `receiver.bin` to the GitHub release.
4. Update client on both roles. Written (`lib/common/fw_update.*`, [ble-pwa.md](ble-pwa.md), section Firmware update), builds, not run on a device or against GitHub. Left open: signed images, and the sender needs its WLAN stored first (the setup page does that). The original idea: Only on request, refused while the heater is busy or a job runs, with a version compare against `FW_VERSION`. It reads `releases/latest` from the GitHub API, follows the redirect to `objects.githubusercontent.com` (long URL: the HTTP header buffer must be large enough, unconfirmed on the device) and installs with `esp_https_ota` into the free slot. Needs `CONFIG_APP_ROLLBACK_ENABLE` and a confirmation after a good boot. Progress and errors go over the Result characteristic. Trust is HTTPS to github.com; signed images (`CONFIG_SECURE_SIGNED_APPS_NO_SECURE_BOOT`) would be a later step.
5. Remove the compiled secrets: `credentials.h`, `tools/ble_key.py`, `ble_key.h`, the dummy values in the CI workflow, the static asserts in `project_config.h`.

The sender has no WiFi code today. `lib/common/wifi_manager.cpp` is compiled into it (the CMake glob takes all of `lib`), but no task starts it and the sender has no WLAN credentials. Step 4 adds a short WiFi session on the sender: join, download, reboot, with BLE stopped meanwhile. The sender needs a network with internet (a phone hotspot is enough), stored in step 2. BLE and WiFi have never run together on the sender, so test RAM and stability. The receiver already runs both.

Open: a WLAN with internet is rarely in range of a parked car, a hotspot fixes that. Flash encryption stays off, so NVS is readable from a flash dump, which is no worse than the compiled values today.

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
- Stalk key frames: the wiper stalk (MFA+ up/down/reset) and cruise control stalk keys are not on 0x5C1 in our captures. Press every key twice with a marker in a `cansniffer` capture to find their frames (needed for the BAP cluster experiment).
- Trip log: use speed 0x359 and odometer 0x65D from the Komfort-CAN instead of GPS once the speed scale is settled.
- Outside temperature 0x527 needs a reference.
- Drive test on the Komfort-CAN: ignition off/on/off against a multimeter (0x571), engine start and 2000 rpm, doors, lights, turn signals, reverse (0x470), steady 30, 50 and 80 km/h against GPS for speed (0x351/0x320) and RPM (0x353), coasting steps with a marker each.

### BAP cluster experiment (bench with a spare cluster only)

- Use env `cansniffer_bap` (needs `tx on`) with the console commands `bap start | stop | status | page n | key up|down|left|right|ok|back | val ... | set <cell> <type> <attr> <text> | clear | demo | ids | keybyte | keymap | frame | log on|off`. Watch `[bap] rx` and `bap status`, open the phone page in the cluster menu, try `bap page 0|1|2`, `bap val`, `bap set`. Record which cell types draw, how many characters fit and whether the cluster forgets the page after 5 s without heartbeat. Then map the stalk key frames with `bap keymap`. Only after that consider the car: gateway coding, where a foreign FSG listens, and what to do with the head unit CAN box that may also send on 0x66F.
- Firmware inventory: `lib/webasto_core/bap_fsg.h` is the FSG protocol as pure logic (BAP_Config reset, GetAll answer with a 44-byte StatusAll, echo of ASG properties 0x10 to 0x12, FrameStatus answers from six transitions of a car log, segmented FrameData with at most 7 cells per message, heartbeat rotation, FrameDataAck, frame spacing, key frames; tests in `test/test_bap_fsg/`). `lib/webasto_core/bap_demo.h` holds three demo pages (tests in `test/test_bap_demo/`).
- Guessed in the code: heartbeat period and OperationState of LSG 0x2B (from a rear view camera log), StatusAll layout beyond the 44 bytes, FrameStatus rules beyond the six car-log lines.
- Known about the display: the phone page (frame 7) of LSG 0x2B has four visible cells on a bench cluster (about 15, 9, 8 and 8 characters). Text is UTF-8, icons are private-use characters (a wrong one draws a box). Cell types: 0x00 string, 0x01 directory, 0x02 file name, 0x03 phone number, 0x04 menu item, 0x05 check box, 0x06 radio button, 0x07 speller, 0x08 sub menu. Attribute bits: 0x80 visible, 0x08 activated, 0x04 selected, 0x02 focused, 0x01 selectable. Only plain strings were seen in a car log, so how the cluster draws the other types is untested. Key codes on 0x5C1 (Passat B7): up `22`, down `23`, left `09`, right `0A`, OK `28`, back `29`.

### Overrun detection and charging

- Overrun detection with the Antrieb-CAN: record both buses in the same drive with a `mark_event` at the same moments, using a second listen-only sniffer (ESP32 + SN65HVD230). Motor_1 pedal, idle flag and torque are then the ground truth for rule B. Decide between a rule from speed, RPM and deceleration and the second sniffer on the Antrieb-CAN.
- Board battery: photograph the separation relay and note its type, control wire (D+ or terminal 75X) and fuse. Record 0x571 together with a multimeter and a clamp meter on the board battery line, and check whether 0x570, 0x578 or 0x392 ever appear. Measure the voltage across the relay contacts.
- Overrun charging: the ESP32 takes over the board battery separation relay and closes it only in overrun. Requirements: fail-safe (the factory control signal runs through the NC contact of an ESP32-driven relay), connection open with engine off and while cranking, minimum on and off time of 5 to 10 s with hysteresis (a discharged battery draws tens of amps on closing), keep the factory fuse and relay rating or limit current with a DC-DC charger, engine-running qualifier (rpm above idle or 0x571 above about 13.5 V), stop when the board battery is full (ADC at the pole). A LiFePO4 takes whatever the alternator delivers, also at idle, so a DC-DC charger with a current limit matters more than the overrun logic.

## LoRa protocol and radio ([protocol.md](protocol.md), [radio.md](radio.md))

- Nonce reuse across boots: the sender and receiver sequence counters start at 1 at every boot and are not stored. The sender wakes from deep sleep through a normal boot, so the AES-CTR nonce (seq, src, dst) repeats with the same key. Seed the counters randomly or persist them (RTC memory or NVS), or add a boot counter to the nonce (needs a protocol version bump).
- Possible false ACK after a sender reboot: `LoraAckTracker::onPacket` returns `Done` when a command arrives with the same seq as the last finished command, and answers with a status without executing it. After a sender reboot the first command has seq 1 again, so it is not executed when the receiver's last finished seq is also 1. Trace it on hardware and fix, for example by starting the sender seq at a random value.
- No authentication and no replay check: the CRC-16 is unkeyed and covers the ciphertext, and the header is plaintext. A recorded Command packet can be replayed. Options: a keyed MAC (truncated to 2 to 4 bytes, replacing or extending the CRC) and a receiver check that seq moves forward. Both need a protocol version bump.
- Range test power: pings and pongs go out at the level the radio holds. With Auto on, the level does not step and the receiver does not follow. Decide whether the test should force a fixed level or run its own Auto.
- Measure the real range per profile (SF11 CR4/7 against SF12 CR4/5) and the real sensitivity. No measured figures are in the docs.
- Confirm the regulation reference (Bundesnetzagentur Vfg. 91/2025, 10 mW ERP, 10 % duty cycle, band 433.05 to 434.79 MHz) against the published text. It was taken from the old README and could not be checked from the code.
- Confirm the 868/915 MHz result (RSSI -157 dBm, antenna tuned for 433 MHz) on the current boards.
- Stale code comments: `lib/webasto_core/lora_airtime.h` and `test/test_lora_airtime` use 12 bytes for the command, which a command of 13 bytes in v6 contradicts. Change the airtime values and the test together. `include/project_config.h` carries km range guesses for SF7/SF11/SF12. The unused enums `MsgType::Ack` and `HeaterState` and the constant `SENDER_CMD_ACK_TIMEOUT_MS` can go.
- `src/loratest/main.cpp` still lists 868E6, 866E6, 915E6 and 869.5 MHz and uses the old SF7 profile. Decide whether to keep it.

## Firmware behaviour ([firmware.md](firmware.md))

- `backoffMs[2]` (10 min) in `ClimateParams` is never reached, because `maxFailures` 3 latches `Failed` on the third failed start. Drop the entry or raise `maxFailures`. `Failed` clears only with a new session. Decide whether a latched session should retry after a longer pause.
- The menu item Klima starten on the sender uses the sender's own remembered target and duration (20 degC, 120 min after every reset). A `ClimateSet` from the PWA does not update them, and only the serial command `climate <C> <min>` does. Decide whether the sender should adopt the values of the last BLE `ClimateSet` or the receiver's stored session.
- The receiver menu sends commands without reporting their result. The overlay reads Gesendet whenever the command was queued, also when the heater later refuses it.
- With `UI_LANG_EN` these texts stay German or mixed: the failure reasons of a sender job (nicht uebernommen, nicht unterstuetzt, kein Bus), and the range test screen (Ping, ok, RTT). Route them through `UI_TXT`.
- A Query from the menu, BLE or MQTT before any sender packet has arrived since boot transmits one status (`shouldSendStatus` with `forceNow` and `everRequested` false, covered by `test_force_without_any_request_sends_ack`). Decide whether the receiver should stay silent until a sender has spoken.
- Core, priority and stack of the sender `loopTask` are not set in the repository. Read them from the running firmware (`uxTaskPriorityGet`, `rt::logStackWatermarks`) and record them.

## W-BUS ([wbus.md](wbus.md))

- QueryStatus over W-BUS does not poll the bus. `CommandRouter::route` (`src/receiver/command_router.cpp`) only forces a LoRa status and reports Ok. To make Query useful in the `receiver_wbus` build, submit a heater request that triggers one `pollOnce` and opens a short poll window, so the answer reflects the heater and not the last poll.
- The W-BUS build has not been built or run since the move to ESP-IDF (`[env:receiver_wbus]`). Build it, fix what broke, run it against the bench simulator, then against a real heater.
- Keep-alive (`0x44`) and renewal are implemented in `WBusSimple` (`needsKeepAlive` every 10 s, `needsRenewal` under 30 s remaining) but `HeaterWBus` never calls them. Decide whether a heater needs them for runs longer than its own timeout, test on hardware, then wire them into `wbusTask` or delete the code.
- Ventilation (`0x22`) is implemented in `WBusSimple::startVentilation` and handled in `HeaterWBus`, but no command source produces `CmdKind::Vent` (`rt::CmdType` has no ventilation entry). Add the command path (LoRa, BLE, MQTT, menu) or remove the code.
- Map more of the status to the snapshot: heating power (TLV ID `0x11`, scale unknown), flame, fuel, error codes, and the page `0x03`, `0x04`, `0x06` readers that exist but are not called. Needs captures from a real heater to fix the scales.
- Operating state labels in `WBusSimple::opStateToStr` are unverified, and the receiver maps every code except `0x04` and `0x00` to Heating, so Cooling and ventilation read as heating. Map the codes from a heater capture.

## MQTT and Home Assistant ([mqtt-ha.md](mqtt-ha.md))

- Add discovery entities for the climate status (`state.climate`: off, idle, starting, heater_running, pause, sensor_fault, low_voltage, failed) and the remaining session time (`state.remaining`, min). The JSON already carries both, so the dashboard cannot show "Klima pausiert" or "Klima bis ..." only for lack of entities.
- The template documents only WPA2-Enterprise credentials (`MQTT_WIFI_*`). `MQTT_WIFI_IDENTITY` is defined there but not read by the code.
- `MQTT_USERNAME` and `MQTT_PASSWORD` go over plain TCP. Add TLS (port 8883) if the broker is not on a trusted network.

## BLE and PWA ([ble-pwa.md](ble-pwa.md))

- Measure the PWA handshake on Android (Chrome) against a real receiver and sender: connect time, handshake time, free heap after connect.
- Test a wrong passphrase in the PWA end to end (expected: "Passphrase falsch", no retry loop).
- Test two phones connected at once (`CONFIG_BT_NIMBLE_MAX_CONNECTIONS` is 2, `BleServer` has 3 session slots), including notifications per connection and a history download while the second phone is connected.
- Test a full history download from the PWA on a device (`OP_HISTORY_GET` with `maxAgeMin` 0).
- Confirm that the Chrome flag `enable-web-bluetooth-new-permissions-backend` enables `getDevices()` and `watchAdvertisements()` on Android Chrome.
- Re-test PWA install and offline start from GitHub Pages after the profile v2 change.
- Test the automatic reconnect of the PWA (Chrome on Android) against both roles (`Webasto-RX-XXXX`, `Webasto-TX-XXXX`).

## Hardware ([hw/README.md](hw/README.md))

- `CAN_RS_PIN` defaults to -1 in `include/project_config.h` and is 33 only through `[env:receiver]`. Other builds that use the CAN driver without that flag leave Rs unwired. Consider making 33 the default for the receiver role.
- The external VBAT divider on GPIO35 and the DS18B20 on GPIO13 are described from the code and the pin comments. The power measurements in [power.md](power.md) were taken without them connected. Measure with both fitted.
- Check stack watermarks and free heap with BLE, WiFi, MQTT and LoRa running together, and check that LoRa timing does not shift.

### Receiver dash case (hw/case)

- Measure the VW T5.2 dash frame thickness `t`, then set `HOOK_Z = FLANGE_T + t` and `END = HOOK_Z + 1.2`. The clips reach only 1.5 mm past the 12 mm walls, so check that they latch on the real dash.
- Check the 66.5 mm wide walls against the 62 mm dash opening with a test print up to z = 14 mm before the full print.
- Print the current version and measure the tab stiffness (estimate: about 0.8 N per mm of travel). Adjust `BEAM_L` and `BEAM_W` afterwards.
- Look at a cross-section of the tabs and clips. Only numbers and screenshots have checked them so far.
- Check button and USB positions against the real board (they come from a product photo).
