# Ideas and open items

Planned work, untested hypotheses and known gaps. The reference docs hold verified facts only and link here.

## Power and battery

- Flash climate in Sleep and try it in the car. Until then the battery life table in [power.md](power.md) rests on the old firmware.
- Solder the GPIO33 wire (`CAN_RS_PIN`) and measure Rs control. Today the receiver runs with Rs tied to GND through R1 = 10 kOhm.
- Measure the Sleep variant: current with BLE and WiFi associated, a full climate session, and the sender in its deep sleep cycle. Recompute the battery life table from those values.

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
- Duty cycle: with SF12 the status takes 1.65 s, so a status every 15 s while the heater runs is about 11 %, above the 10 % limit of the 433 MHz band. Options: a longer running interval (about 17 s for 10 %), or SF11 for the running phase.
- Auto above 10 dBm exceeds the legal 10 mW ERP. The default ceiling is 20 dBm. Decide whether `LORA_TX_POWER_AUTO_MAX=10` should become the default.
- Range test power: pings and pongs go out at the level the radio holds. With Auto on, the level does not step and the receiver does not follow. Decide whether the test should force a fixed level or run its own Auto.
- Measure the real range per profile (SF11 CR4/7 against SF12 CR4/5) and the real sensitivity. No measured figures are in the docs.
- Confirm the regulation reference (Bundesnetzagentur Vfg. 91/2025, 10 mW ERP, 10 % duty cycle, band 433.05 to 434.79 MHz) against the published text. It was taken from the old README and could not be checked from the code.
- Confirm the 868/915 MHz result (RSSI -157 dBm, antenna tuned for 433 MHz) on the current boards.
- Confirm that mbedTLS uses the ESP32 hardware AES engine. `sdkconfig.defaults` does not set it explicitly.
- Stale code comments: `lib/common/lora_link.cpp` says "Wire format (v5)" and "command 12 B" (a command is 13 bytes in v6). `lib/webasto_core/lora_airtime.h` and `test/test_lora_airtime` use 12 bytes for the command. `include/project_config.h` carries km range guesses for SF7/SF11/SF12 and a stale "Poll W-BUS ... every 2s" comment on a 5000 ms constant. The unused enums `MsgType::Ack` and `HeaterState` and the constant `SENDER_CMD_ACK_TIMEOUT_MS` can go.
- `src/loratest/main.cpp` still lists 868E6, 866E6, 915E6 and 869.5 MHz and uses the old SF7 profile. Decide whether to keep it.

## W-BUS ([wbus.md](wbus.md))

- QueryStatus over W-BUS does not poll the bus. `CommandRouter::route` (`src/receiver/command_router.cpp`) only forces a LoRa status and reports Ok. To make Query useful in the `receiver_wbus` build, submit a heater request that triggers one `pollOnce` and opens a short poll window, so the answer reflects the heater and not the last poll.
- The W-BUS build has not been built or run since the move to ESP-IDF (`[env:receiver_wbus]`). Build it, fix what broke, run it against the bench simulator, then against a real heater.
- Keep-alive (`0x44`) and renewal are implemented in `WBusSimple` (`needsKeepAlive` every 10 s, `needsRenewal` under 30 s remaining) but `HeaterWBus` never calls them. Decide whether a heater needs them for runs longer than its own timeout, test on hardware, then wire them into `wbusTask` or delete the code.
- Ventilation (`0x22`) is implemented in `WBusSimple::startVentilation` and handled in `HeaterWBus`, but no command source produces `CmdKind::Vent` (`rt::CmdType` has no ventilation entry). Add the command path (LoRa, BLE, MQTT, menu) or remove the code.
- Map more of the status to the snapshot: heating power (TLV ID `0x11`, scale unknown), flame, fuel, error codes, and the page `0x03`, `0x04`, `0x06` readers that exist but are not called. Needs captures from a real heater to fix the scales.
- Operating state labels in `WBusSimple::opStateToStr` are unverified, and the receiver maps every code except `0x04` and `0x00` to Heating, so Cooling and ventilation read as heating. Map the codes from a heater capture.
- `RECEIVER_WBUS_POLL_INTERVAL_MS` in `include/project_config.h` is unused (the poll period is the constant `kPollMs`, 5000 ms, in `lib/heater/heater_wbus.cpp`). Remove it or use it.

## MQTT and Home Assistant ([mqtt-ha.md](mqtt-ha.md))

- Add discovery entities for the climate status (`state.climate`: off, idle, starting, heater_running, pause, sensor_fault, low_voltage, failed) and the remaining session time (`state.remaining`, min). The JSON already carries both, so the dashboard cannot show "Klima pausiert" or "Klima bis ..." only for lack of entities.
- OTA over MQTT is not usable: `MQTT_ENABLE_OTA` is commented out in `platformio.ini`, and `MQTTClient::setOTAUpdater` is never called, so `ota/update` only returns an error status. Either register an `OTAUpdater` in the receiver (and block OTA while the heater runs) or delete `lib/common/ota_updater.*` and the OTA code in `mqtt_client.cpp`.
- Remove the unused defines `MQTT_CMD_MAX_AGE_SEC`, `MQTT_STATUS_INTERVAL_MS` and `MQTT_WIFI_TIMEOUT_MS` from `include/project_config.h`. No code discards stale commands. Decide whether a stale-command check is wanted (retained command topics replayed after a reconnect would otherwise run old commands).
- Discovery device model reads "TTGO LoRa32 + W-BUS" and sw_version "1.0.0" in `lib/common/mqtt_discovery.h`, and the climate origin URL is `https://github.com/yourusername/webastolora`. Update them to the CAN transport, the firmware version and the real repository.
- Rename `include/credentials.h copy.template` (the space in the name) to `credentials.h.template` and update the references.
- The template documents only WPA2-Enterprise credentials (`MQTT_WIFI_*`). `MQTT_WIFI_IDENTITY` is defined there but not read by the code.
- `MQTT_USERNAME` and `MQTT_PASSWORD` go over plain TCP. Add TLS (port 8883) if the broker is not on a trusted network.
- The `state` topic is not retained, so Home Assistant shows unknown values for up to 60 s after its own restart. Consider publishing it retained.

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
