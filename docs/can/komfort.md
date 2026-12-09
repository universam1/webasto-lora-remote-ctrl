# VW T5.2 Komfort-CAN: IDs, vehicle signals, overrun detection

Status 2026-12-04. All IDs at the radio tap; heater evidence is in [webasto.md](webasto.md).

## Conventions and setup facts

- Bus: Komfort/Infotainment-CAN, 11-bit IDs, tapped at the radio Quadlock. Wiring, bit rate and bus levels are in [webasto.md](webasto.md).
- Byte numbering: d0 is the first data byte (0-based). The VW forum numbers from 1, so their "Byte 1" is our d0.
- u16 LE: `d1..d2` means `d1 + 256*d2`.
- Bit numbering: bit 0 = LSB (`0x01`), bit 7 = MSB (`0x80`).
- Confidence levels:
  - confirmed: compared against a reference (cluster, multimeter, user action) at least twice, or once with an exact match and a plausible trend.
  - one point: one matching reference reading.
  - likely / candidate: layout or meaning taken from another VW model or a DBC and matching our observation, not tested in the T5.
  - observed: follows an action, meaning inferred.
  - unknown: only period and DLC are known.
- Firmware: decoders live in `lib/webasto_core/can_frames.cpp`. "fw" in the tables means the receiver decodes the signal.
- Period and presence are measured in three states. "ign off" means ignition off with the bus awake (it sleeps about 20 s after the last activity).
- The radio (RCD 310) was removed. An Android head unit (type "ZA001", CAN box Simple Soft XP, profile "VW Polo XP01") sits in its place. Switching the box profile to "universal all_xp01" changed nothing on the bus (no ID new or gone, 0x66C and 0x66F identical). The cluster is a 7E0920870G (software H060605, coding 160E01); VCDS address 17 has no adaptation channels for the radio or audio menu. It decodes speed, RPM, odometer and fuel from the same line, so these values travel on this bus in the right vehicle state.
- The PQ DBC (opendbc `vw_pq.dbc`, 86 messages) is for the Antrieb-CAN and Kombi messages. Only 0x470, 0x497, 0x550 and 0x60E of our 66 IDs appear in it. For the Komfort-CAN the only references are reverse-engineering notes from other VW models (Touran, Polo 9N, Passat B6/B7, Audi, e-Up). Nothing exists for the T5.2.
- The same ID means different things on different platforms: 0x65D is the odometer on the e-Up and the T5, "date and time" in a Passat B6 note and `ESP_20` on the ID.4. 0x658 is `Licht_vorne_01` on the ID.4. 0x550 is `Airbag_2` in the PQ DBC. IDs and layouts can also differ between software versions of the same module. A number from another platform counts only after it matches a measurement of ours.

Captures:

| State | Captures |
|---|---|
| ignition on (`0x575` d0 = `87`), engine off | `baseline_radio_awake`, `roof_panel_actions*`, `tx_test_heat` |
| ignition off, bus awake | `ign_off_sleep`, `heat_2min`, `vent_manual`, `bit7_tests`, `off_retry`, `panel_vent`, `vent_tests_2026-11-29` |
| ignition on, engine idling, stationary | `session_2026-11-29_baseline` (28 markers, every value checked against a reference by the user) |
| driving up to about 35 km/h in gears 1-3, 4 marked overrun phases | `fahrt_2026-11-29` (phases marked by the passenger with `tools/overrun_marker.py`, edges in `fahrt_2026-11-29.overrun.jsonl`) |

The other captures have no running engine and no movement, so IDs sent only then are missing from them.

## Decoded IDs

| ID | DLC | Period | Present | Content | Confidence | fw |
|---|---|---|---|---|---|---|
| 0x359 | 8 | 100 ms | always (bus awake) | Vehicle speed, km/h = (d1..d2 u16 LE - 1) / 190. d2 = `FF` is invalid (about 1 s at the start of a drive). Constant while stationary. | signal confirmed, scale unresolved (/190 vs /200) | yes |
| 0x35B | 8 | 100 ms | always | Engine: d1..d2 u16 LE x 0.25 = rpm. d3 x 0.75 - 48 = coolant degC (same scale as 0x3E5 d5). d4 bit 3 = clutch (1 released, 0 pressed). d4 bits 0 and 1 = brake pedal (both 1 when pressed; probably brake light switch and brake test switch; the firmware tests either bit). d4 also had `20..2B` during cranking. d7 bit 7 went to 1 after about 5 min idle, meaning unknown. | rpm, clutch, brake, coolant confirmed | yes |
| 0x3E1 | 8 | 100 ms | always | Climatic. d0 `20` blower off, `02` blower on (ign on); `C0`/`E0` at wake-ups with ign off. d4 `00` / `3E` / `FA`: three values for five blower steps, so not the blower step. With the engine running it coincided with the heater starting as Zuheizer, so probably the heat request. d2 flips `13/14/15` (fast while the Zuheizer runs, otherwise every few seconds), same as 0x58C d4; meaning unknown. | observed | no |
| 0x3E3 | 8 | 800 ms (ign on) | always | Heater echo: d4 `01` while the heater is active, `00` otherwise, 40-120 ms after 0x3E5. Not the interior temperature (the e-Up formula does not apply, d2 is 0). | observed | no |
| 0x3E5 | 8 | 200 ms | always | Heater status, layout and evidence in [webasto.md](webasto.md). The roof unit follows the LED bit (d1 b1) to decide its own state. | confirmed | yes |
| 0x400 | 8 | 233 ms | always | OSEK network management (0x400 + node number). d4 bit 7 = brake pedal (0.1-0.4 s later than 0x35B), d4 bit 6 = low beam. | brake confirmed, low beam one point | no (0x35B used) |
| 0x40C, 0x427, 0x438, 0x43A | 8 | 233 ms | always | OSEK network management of other nodes. 0x438 is often the first frame when another ECU wakes the bus; 0x427 when the heater wakes it during run-on. | observed | no |
| 0x470 | 8 | 50 ms | always | Body / cluster (`BSG_Kombi` in `vw_pq.dbc`, DLC 5; our bytes match where tested). d0: b0 turn lamp left, b1 turn lamp right, b2 trailer lamp, b3 hazard mode, b4 alarm battery, b5 reverse light (`40` -> `60`), b7 charge lamp (`C0` -> `40` at ignition off). d1: b0 driver door open, b1 passenger door, b2 rear left, b3 rear right, b4 bonnet, b5 tailgate, b7 undervoltage. d2 b0-6 = terminal 58d dimming in % (`00` -> `50` = 0 -> 80 %), b7 error flag. d3 b0-6 = terminal 58s dimming in % (`46` -> `50` = 70 -> 80 %), b7 error flag. d4 b0 power steering fault lamp, b2/b3 rear backrest left/right locked. d5..d7 are not in the DBC (d5 bits 0 and 3 changed with the low beam). The handbrake is not in here. | reverse, driver door, dimming confirmed by one cycle each; the other DBC bits are candidates | yes |
| 0x497 | 8 | 100 ms | ign on and drive, absent with ign off | Coarse PDC state (`Parkhilfe_01` in the DBC, DLC 8). d2 `A0` = rear buzzer active (b5) and audio ducking (b7); `A2` adds rear display on (b1); `82` = display on and ducking. d5 `80`/`C0` while the sensors report an obstacle, d1 `A0` when it ends. d7 `20` -> `24` around engaging reverse. Distance is in 0x6DA, see "BAP". | confirmed | no |
| 0x527 | 8 | 200 ms | always | Outside temperature degC = d5 / 2 - 50. d6 drifts with it. | confirmed | yes |
| 0x571 | 6 | 500 ms | always | Starter battery voltage V = d0 x 0.05 + 5 (measured behind the wiring, up to 0.15 V below the poles). d1..d4 `0F 00 08 04` with ign on and engine stopped, `00 00 00 00` otherwise; meaning unknown. The board battery is not on this bus. | confirmed (4 multimeter points) | yes |
| 0x575 | 4 | 200 ms | always | Ignition / engine: d0 `00` or `01` key off (`01` with the key in), `87` ignition on and engine stopped, `07` engine running, `05` briefly while stopping. Ignition on = bit 1. The e-Up uses d3 `00`/`10` for the windscreen heater (untested here). | confirmed | yes |
| 0x5D3 | 2 | 500 ms | always | Roof unit heater mode, evidence in [webasto.md](webasto.md). d0 bit 7 = fault stored in the roof unit (`80/82/84`), which commands must mirror. | confirmed | yes (TX) |
| 0x5E1 | 7 | 200 ms | always | Cabin blower: d0 `80` off, `00` on, only valid with the ignition on (with ign off d0 is often `00` regardless). | confirmed | yes |
| 0x621 | 8 | 100 ms | ign on only | Fuel level litres = d3. d0 bit 5 toggles; d5..d6 drift like temperatures (d6 equals 0x635 d2). A Golf 6 source says d3 bit 7 is a low-fuel flag below 10 l and d0 b2 the wiper state; the firmware masks it (`d3 & 0x7F`). | one point (33 l) | yes |
| 0x635 | 3 | 200 ms | always | d2 equals 0x621 d6, drifts slowly; probably a temperature. Golf 6 uses d0 b0 for lights on, Passat B6 (DLC 4) d0 for dash illumination in %. Untested here. | observed | no |
| 0x65D | 8 | 1 s | always | Odometer km = ((d3 & 0x0F) << 16) \| (d2 << 8) \| d1. d6..d7 count. | confirmed (296 314 and 296 655 km) | yes |
| 0x65F | 8 | 200 ms | ign on | VIN in ASCII (`WV1ZZZ7HZD...`), three frames in rotation, d0 = index 00/01/02. | confirmed | no |
| 0x665 | 7 | 1 s | always | d0 `00` -> `80` at every wake-up, `80` throughout with ign on. | observed | no |

### Evidence per signal

| Signal | ID | Evidence |
|---|---|---|
| Ignition, engine | 0x575 | `87` -> `01` at ignition off, `07` with the engine running, `07` -> `05` -> `01` when the engine was switched off. Also 0x470 d0 `C0` -> `40`. |
| Engine speed | 0x35B | 1547 rpm on CAN against 1548 read by the user, 864 against 863. |
| Coolant temperature | 0x35B | After the night d3 = 82 and 0x3E5 d5 = 82, both 13.5 degC with the scale x 0.75 - 48. While warming up with the heater running as auxiliary heater, the heater circuit runs ahead of the engine (61.5 vs 58.5 degC). |
| Clutch pedal | 0x35B | Two presses of about 4 s each in the dedicated test; also 0 while engaging reverse. |
| Brake pedal | 0x35B, 0x400 | Two presses in the dedicated test, also while cranking, in the handbrake test and at reverse. 0x35B reacts 0.1-0.4 s before 0x400. |
| Starter battery voltage | 0x571 | Four multimeter readings at the starter battery poles, tolerance +-0.15 V: 12.1 V / CAN 12.2 V (ignition off), 12.4 / 12.25 (ignition on), 14.5 / 14.45 (idle), 12.6 / 12.55 (just after engine off). Same scale as the Golf 5/6 notes. |
| Outside temperature | 0x527 | d5 = `6D` gives 4.5 degC, the cluster showed 4.5 degC. Same formula in the e-Up and Golf 6 notes. |
| Odometer | 0x65D | `7A 85 F4` = 296 314 km and `CF 86 F4` = 296 655 km, both equal to the cluster. Same layout as the e-Up. |
| Fuel level | 0x621 | d3 = `21` = 33 l, the cluster showed 33 l. |
| Driver door | 0x470, 0x381 | 0x470 d1 bit 0; 0x381 d0 bit 0. Open from 8.3 s to 12.9 s in the test. The other doors were not tested. |
| Low beam | 0x470, 0x400 | 0x470 d2 `00` -> `50`, d3 `46` -> `50`, d5 bits 0 and 3; 0x400 d4 bit 6. One on/off cycle. Turn signals were not tested. The firmware tests `d2 != 0`. |
| Reverse gear | 0x470 | d0 bit 5 (`40` -> `60`). One cycle; the DBC names this bit "Rueckfahrlicht". |
| Cabin blower on/off | 0x5E1, 0x3E1 | 0x5E1 d0 `80` off, `00` on; 0x3E1 d0 `20` off, `02` on. Blower steps 0 -> 4 -> 0, step by step with a marker each. |
| Vehicle speed | 0x359 | 31-34 km/h on CAN in the first overrun phase, the user read about 30 km/h. That reading cannot tell /190 from /200 (5 %). Same formula as 0x351 (Golf, Touran, Audi) and 0x320 (e-Up), but on ID 0x359. Signal confirmed, scale unresolved. |
| Gear (derived) | 0x35B, 0x359 | rpm / (km/h): about 138 in 1st, 72 in 2nd, 42.7 in 3rd, constant within +-2 % while the clutch is engaged. Gears 4 and 5 were not driven. The firmware derives the gear with +-5 % tolerance, needs the clutch released and more than 5 km/h, and reports "higher" for a ratio below 42.7 x 0.95 and at least 15 with rpm of at least 1100. |

## Signals looked for and not on this bus

| Signal | Test | Result |
|---|---|---|
| Engine load, torque, accelerator, injection | Bytes compared between the marked overrun phases and driving with the clutch engaged above 8 km/h | No byte separates them better than 51 % (the best ones are outside temperature, coolant, speed and counters). VW sends these in Motor_1 (0x280) on the Antrieb-CAN; the gateway forwards only RPM, coolant, clutch and brake (0x35B). |
| Handbrake | Released and pulled twice | No bit followed; the warning lamp is probably wired directly. |
| Temperature setpoint (Climatic) | 18 -> 22 -> 18 degC in 0.5 degC steps | Nothing followed. |
| Blower step 0-4 | Stepwise with a marker each | Only off / step 1 / step >= 2 (0x3E1 d4). |
| Interior temperature | All captures | Not found; the Climatronic evaluates its sensor locally (diagnostic measuring block only). |
| Overrun (coasting) | none | Not on this bus, see "Detecting overrun". |
| Second battery (voltage, current), relay state | Engine running, relay closed, 50 A | 0x570, 0x578 and 0x392 never appear. |
| Speed in 0x351 / 0x320, rpm in 0x353 (other VW models) | Drive | 0x320, 0x353 and 0x351 do not appear; speed is 0x359, rpm 0x35B. |
| Engine messages 0x280 (Motor_1) and 0x1A0 | Drive with the engine running | 0x280 is not on this bus, it needs the Antrieb-CAN (see "Detecting overrun"). 0x1A0 is not among the 66 IDs seen. |

## Zuheizer (heater started by the engine side)

With the engine running and the coolant cold, switching the cabin blower on made the heater start by itself as auxiliary heater (Zuheizer). Observed in `session_2026-11-29_baseline`:

- 0x3E5 d0 stayed `00` and 0x5D3 stayed `80 00`, so neither shows this mode.
- 0x3E5 d1 went `00` -> `0C` (combustion and water pump) within 0.2 s of the blower request (0x3E1 d0 `20` -> `02`, d4 `3E`/`FA`). d4 rose to `F1` (full load) and d5 went from 13.5 degC to 63 degC in about 12 min.
- With the blower at 0, d1 became `08` (run-on, water pump) and `00` about 60 s later, after the engine was switched off. The user confirmed that the heater was running.

The firmware marks a heating phase as auxiliary heater when combustion is on, the control LED (d1 b1) is clear, d0 is `00` and no panel command is fresh (`isAuxHeaterRun` in `can_frames.cpp`). It must not be reported as "heating by remote".

## BAP (multi-frame IDs)

BAP (Bedien- und Anzeigeprotokoll, operating and display protocol) is the VW protocol between function modules (phone, parking, Climatronic, tyre pressure, aux heater, amplifier, rear camera) and the display module (cluster or radio). It uses 11-bit IDs in the 0x61D-0x6FD range, frames with a 2-byte header, and segments longer messages (start byte `80`/`C0`, then `3x`/`4x`/`9x`). Names after the community CAN ID map (BAP_RE, PQ, cluster Passat B7):

| ID | BAP name | Meaning |
|---|---|---|
| 0x62C | BAP_MDI_02 | phone module (MDI) to the radio, LSG 0x30 |
| 0x63B | BAP_Telefon_03 | phone book to the radio, LSG 0x29 (with 0x6D5) |
| 0x66C | BAP_AUDIO | radio to the cluster, audio info, LSG 0x31 |
| 0x66F | BAP_Telefon_04 | phone module to the cluster, LSG 0x2B |
| 0x67A | BAP_Anzeige_02 | radio asks PDC, hybrid, sign recognition (DLC 4, 620 ms, sporadic with ign on) |
| 0x67C | BAP_ASG_07 | cluster asks the infotainment modules (phone, audio, navigation) |
| 0x67D | BAP_NAVI | navigation/compass to the cluster, LSG 0x32 |
| 0x6C7 | BAP_ASG_03 | radio asks phone, TV and amplifier (LSG 0x28, 0x2D) |
| 0x6CA | BAP_ASG_04 | radio asks the rear-view camera (DLC 3-4, sporadic, changed once around reverse) |
| 0x6CB | BAP_ASG_05 | radio asks the Climatronic (DLC 2, 100 ms, seen briefly) |
| 0x6D2 | BAP_Telefon_01 | phone module to the radio, LSG 0x28 |
| 0x6DA | BAP_OPS | parking (PDC/PLA) to the cluster, LSG 0x0A |

The IDs 0x62C, 0x63B, 0x66C, 0x66F, 0x67C, 0x67D, 0x6C7, 0x6D2 and 0x6DA repeat the same 7-17 variants about every 10 s and hide no control input from the handbrake, setpoint and blower tests.

Absent BAP IDs that the community lists: 0x66E (aux heater, LSG 0x03), 0x6DB (Climatronic), 0x6C8 and 0x6C9 (cluster requests), 0x6DD (tyre pressure), 0x6DF and 0x6DE (lights, comfort settings). The heater state is therefore only in 0x3E5.

Tools:

- `lib/webasto_core/bap_reassembly.h` reassembles single, start and continuation frames (four channels per CAN ID, 500 ms timeout; native tests in `test/test_bap_reassembly/`, including the 39-byte RDK message of the BAP_RE documentation). Only the `cansniffer_bap` firmware uses it; the receiver does not.
- `tools/bap_decode.py CAPTURE.log` applies the same rules to a `candump -L` capture (summary per ID/LSG/function, or `--id 6DA --lsg 0x0A --fct 0x13 --changes` for one stream).

### Decoding result (capture `fahrt_2026-11-29`)

Almost all BAP traffic is heartbeat status of constant values (identity, version, state) and carries no vehicle data. Only these streams change:

| Stream | Meaning | Evidence |
|---|---|---|
| 0x6DA LSG 0x0A (OPS) function 0x13, Status, 4 bytes | PDC distance per rear sensor, `ff` = no obstacle. Our T5 reports bytes 1 and 2 first, then 0 and 1 (outer sensors) | Idle at `ff ff ff ff`. In the second reverse run (reverse light on at 229.5 s, off at 255.4 s) it falls `ff 82 ff ff` (252.4 s) -> `ff 56 86 ff` -> `ff 1d 39 ff` -> `17 17 41 ff` (254.2 s), 17 distinct values. Looks like centimetres (0x82 = 130, 0x17 = 23) at about 0.5 m/s, not verified with a tape measure |
| 0x6DA function 0x14 (Status, 2 bytes `xx 01`/`xx 00`) and 0x16 (1 byte) | PDC active: `01` from about 0.5 s before reverse is engaged, `00` a few seconds after it ends | `0x16` 01 at 74.8 s and 228.9 s, 00 at 101.6 s and 254.5 s; reverse light 75.4 s and 229.5 s |
| 0x67A function 0x14, SetGet | radio switches the PDC display on (`01 ff`) and off (`00 ff`) | 0.0, 26.7, 154.4, 179.8 s |
| 0x66C LSG 0x31 (audio) function 0x12, Status, 2 bytes | audio state of the radio: `04 01`/`05 01` -> `05 00` | 75.5 s, 93.5 s, 229.5 s, in step with the PDC (audio ducking) |

The other streams (0x62C, 0x63B, 0x66F, 0x67D, 0x6C7, 0x6D2) are cyclic heartbeat with one distinct payload per function and carry nothing for the heater receiver. 0x497 d2/d5/d1 change in step with the PDC streams: 0x497 is the coarse PDC state, 0x6DA function 0x13 the distance.

### Experiment: display in the cluster through BAP

Status: observed read-only in the car, plus one injected audio text message (see below). Komfort-CAN 100 kbit/s, T5.2. The FSG firmware (environment `cansniffer_bap`, needs `tx on`) has host tests only and has not run on a cluster. Captures: `mfa_bap_readonly`, `mfa_phone_menu_markers`, `canbox_profile_wechsel`, `wischer_audio_wiederholung`, `vcds_diag_56_c`.

Goal: a foreign module puts text pages into the cluster's MFA+, either as phone FSG (LSG 0x2B `UHV_SecondaryDisplay`, IDs 0x66F FSG to cluster and 0x67C cluster to FSG) or as audio FSG (LSG 0x31, ID 0x66C). The sources are all from PQ Golf/Passat, none from a T5. The gateway must be coded for it in a car (one source).

Measured in the car:

- The phone FSG (LSG 0x2B) is present and answers completely. It sends a heartbeat in a 1 s grid (header `0x3A..`). The cluster selects the page with 0x67C function 0x15 (values 1, 2, 3, 5). The FSG answers with segmented FrameData (function 0x14) made of cells with UTF-8 text, for example "Benutzer Media Player", "Aktives Gerät", "Gekopp. Gerät", "Suche", "Zurück", "keine gekoppelten Geräte". The cell headers carry type and attribute (`04 83` = menu item). There is no unanswered phone channel. A foreign module on 0x66F/0x67C collides with the existing sender, whose identity is not established.
- 0x67A is not the audio menu. It is only the radio's switch for the PDC display and does not occur in this car's menu captures.
- The audio FSG (LSG 0x31) sends on 0x66C. Without a source, function 0x12 is `05 00` and everything else is heartbeat; the MFA+ then shows no audio menu entry. With music playing, function 0x12 steps through `04 01`, `03 01`, `02 01`, `01 01` to `00 01`, and function 0x15 carries segmented text: source "USB", title line "1-1" and play time "1:20", renewed every second. A cell is a type byte (`03` or `09`), the text, padded with spaces to 24 bytes. The audio menu entry appears as soon as the radio plays music and does not depend on the CAN box profile. The header assignment (`0x4C55` = status function 0x15, `0x4C52`, `0x4C5A` and so on) is derived from the bits and matches the phone headers; the meaning of the type byte is a guess.
- The wiper stalk keys (MFA+ up, down, reset) are plain frames on 0x5BF and 0x5C1 (DLC 4): `22 00 00 00` up, `23 00 00 00` down, `28 00 00 00` reset. These are the Passat B7 codes for up, down and OK. Both IDs carry the same payload, 0x5C1 in bursts of several frames, 0x5BF once. `00 00 00 00` is the idle value. Each of the six presses in `canbox_profile_wechsel` (2 x up, 2 x down, 2 x reset) produced these frames 2.6 to 3.9 s before its marker, because the marker was set after the press. The frame group repeats once about 6 to 7 s later (reason unknown). The keys arrive the same with the audio menu hidden (music stopped), so they do not depend on the menu.
- With the audio menu active, the cluster also forwards up and down to the radio over BAP: 0x67C `2C 57 01 00 00` for up and `2C 57 02 00 00` for down (SetGet, LSG 0x31, function 0x17). The reset key produced no BAP frame (3 presses; nothing on 0x67C besides the heartbeat `0AD701`, nothing new on 0x66C or 0x66F). With the audio menu hidden (music stopped) up and down produced no BAP frame, only the plain frames on 0x5BF/0x5C1.
- Diagnostics (VCDS): address 56 cannot be selected. On the bus the gateway always opens the TP 2.0 channel to logical address 0x52 (0x200: `52 C0 00 10 00 03 01`, answer 0x252: `00 D0 00 03 DA 04 01`, data on 0x4DA/0x300, KWP2000). The device reports F187/F191 = "3TD035156", F189 = "0010", F1A3 = "006", F1A5 = `00 00 06 2C 00 4E`, F197 = "RadioSK46MID" and answers service 0x1A with `7F 1A 11`. The role of 0x52 is unclear; no source explains an address mapping.

Risks (BAP_RE):

- An emulated phone made the cluster's ACC page disappear in two runs.
- A wrong BAP version can store a fault in the cluster (clear with VCDS).
- The cluster drops all data of an LSG 5 s after the heartbeat stops and asks again.
- A FrameStatus echo closes the page.
- Sending on an ID that a module already uses disturbs that module. On 0x66C the audio sender of the head unit and a foreign sender would collide, on 0x66F the phone sender.

Injected text (capture `bap_inject_1796408214`, script `mcp-can-capture/scratch/bap_audio_inject.py`): with music playing and the audio menu showing "1-1" and the play time, one status message LSG 0x31 function 0x15 was sent on 0x66C, in the layout of the box's "USB" line (type byte `03`), with the text "HEIZUNG": `80 18 4C 55 03 48 45 49`, `C0 5A 55 4E 47 00 20 20`, `C1 20 20 20 20 20 20 20`, `C2 20 20 20 20 20 00 00`, 20 ms apart, 4 ms after the end of a box message. No heartbeat or FSG emulation, the CAN box stays the audio FSG. The MFA+ showed "HEIZUNG". The box kept sending as before, `bus_errors` stayed 0.

Audio menu without a playing source (script `mcp-can-capture/scratch/bap_audio_hold.py`, captures `opstate_heizung_1796408533`, `bap_audio_hold_1796408693`, `bap_audio_hold_1796409011`, `bap_audio_hold_1796409388`, `bap_audio_hold_1796409525`):

- Function 0x0F (status, 1 byte) switches the audio menu entry: `00` shows it, `01` hides it. The box sends `00` while music plays and `01` when it stops, in its heartbeat about every 9.9 s; no other value differs between the two states. With music stopped, one `66C#4C4F00` plus a type `09` text line made the menu appear until the box's next `3C 4F 01`, under 1 s later.
- Holding the menu: `4C 4F 00` every 500 ms and 5 ms after each box `3C 4F 01`, plus the text line once per second, for 30 s (65 to 181 frames per run, `bus_errors` 0, no warning in the cluster). The menu stayed available and showed the text, but the cluster left the open audio page at every box `01` (seen at about 11, 21 and 29 s on a once-per-second counter), and the page could be opened again right away. A text renewed every second did not prevent this. While the page was held, the cluster forwarded the wiper stalk up and down keys to the audio FSG over 0x67C. With the end of the run the menu entry disappeared. Keeping the page open for good would need the box's `01` to be blocked, for example by a gateway between box and bus.
- Line width: a 20-character type `09` line `1234567890ABCDEFGHIJ` shows as two lines, characters 1 to 9 on the first and 11 to 20 on the second; character 10 is not shown. No scrolling.
- Live values: a line `Kuehl 8C  Auss 8.0C` (coolant 0x35B d3 x 0.75 - 48, outside 0x527 d5 / 2 - 50, renewed every second) showed as "Kuehl 8C" over "Auss 8.0C" and matched the cluster.
- A one-per-second cycle through all decodable signals works too (script `mcp-can-capture/scratch/bap_can_dashboard.py`, capture `bap_can_dashboard_1796410169`): ignition and engine (0x575), starter battery voltage (0x571), coolant and rpm (0x35B), outside (0x527), speed (0x359), fuel (0x621), odometer (0x65D), driver door, lights and reverse (0x470), cabin blower (0x5E1) and heater state (0x3E5), each decoded as in `lib/webasto_core/can_frames.cpp`. Two full cycles showed correct values on the standing car.
- Bus errors from answering the box: sending `4C 4F 00` about 5 ms after each box `3C 4F 01` eventually collides with a box frame. In the dashboard run the controller reported 19 bus errors after about 25 s (two frames on 0x66C at the same 24.56 s), and the script stopped itself. The cluster stored no fault. Holding the page against the box is therefore not safe over minutes from the sniffer; it needs a gateway between box and bus, or sending only in a gap with no box frame on 0x66C.

Navigation page: the navigation FSG on 0x67D (LSG 0x32, probably the CAN box) sends only heartbeat with constant values, function 0x0F = `01` about every 11.2 s. One `67D#4C8F00` (function 0x0F = `00`, capture `navi_opstate_1796409801`) brought no navigation entry into the MFA+ within the 7.7 s until the box's next `01`; the cluster sent nothing to LSG 0x32. The gateway installation list has address 37 (navigation) disabled.

After all send tests, including the dashboard run with 19 bus errors, VCDS showed no fault in addresses 17 and 19.

Open measurements are in [ideas](../ideas.md).

## IDs not decoded yet

Static in every capture (DLC, period): 0x2C1 (6, 100 ms), 0x367 (8, 200 ms), 0x397 (8, 100 ms), 0x3B5 (6, 100 ms), 0x457 (3, 100 ms), 0x4B9 (6, 100 ms), 0x4BD (6, 100 ms), 0x591 (8, 200 ms), 0x5D1 (2, 200 ms, `10 00`), 0x5F5 (8, 500 ms), 0x64F (8, 500 ms), 0x651 (8, 100 ms), 0x653 (4, 500 ms), 0x655 (8, 500 ms), 0x658 (8, 100 ms). 0x680 (DLC 3-8) is rare and sporadic. No public source for any of these static IDs.

Rows with observations. "Seen" lists where the ID appeared. Candidates come from other VW models or the DBC and are untested.

| ID | DLC | Period | Seen | Observation | Candidate |
|---|---|---|---|---|---|
| 0x151 | 4 | 100 ms | all states | d2/d3 high nibble counts (16 values): alive counter | |
| 0x369 | 8 | 100 ms | all states | d2..d5 change while driving (`22/33/00`), not a load signal | |
| 0x381 | 6 | 100 ms | all states | d0 bit 0 = driver door (duplicate of 0x470 d1 bit 0) | d0 `02` = doors locked (e-Up) |
| 0x3C3 | 8 | 100 ms | all states | d5/d7 nibble counter; d1 varies while driving (`00`, `80`-`9A`), not overrun | |
| 0x531 | 4 | 50 ms | all states | d2/d3 high nibble counter; d1 bit 6 toggled once | Passat B6: d2 low bits = turn signals (`01` left, `02` right, `03` both); e-Up: d0 `00` = headlights off |
| 0x550 | 8 | 200 ms | ign on and drive | static | not `Airbag_2` (same ID in the DBC, DLC 2) |
| 0x555 | 8 | 100 ms | all states | d1 rises slowly with time (temperature?), d7 counts up slowly, d3/d4 small changes | |
| 0x58C | 8 | 100 ms | ign on and drive | d4 mirrors 0x3E1 d2 (`13/14/15`) | Up! cluster project: d0 start/stop text, d7 b0 brake pedal lamp, b6/b7 cruise lamp; weak, the T5.2 has no start/stop |
| 0x5B5 | 8 | 200 ms | all states | d0/d1 alternate in pairs (`08/07`, `0E/01`, `02/0D`) | |
| 0x5BF, 0x5C1 | 4 | sporadic | ign on, seen briefly | Steering wheel buttons on Golf 5/6 and Passat B7 (0x5C1; DLC 1 on Golf 5, 4 on Golf 6); 0x5BF only from a forum thread title | in this car the wiper stalk keys (MFA+ up `22`, down `23`, reset `28`) are on both IDs, see "Experiment: display in the cluster through BAP" |
| 0x60E | 2 | 1 s | ign on and drive | static | `Einheiten_1` in the DBC (speed unit, d0 bit 0) |
| 0x629 | 8 | 1 s | ign on and drive | d2 bits 1/3 toggle | |
| 0x62B | 8 | 1 s | ign on and drive | d0 counts up about 1-2 per 6 s; d4 +1 per minute with ign on | d4 clock minute counter (hypothesis) |
| 0x62D | 8 | 1 s | ign on and drive | d4 +1 per minute with ign on | d4 clock minute counter (hypothesis) |
| 0x661 | 8 | 620 ms | ign on and drive, short with ign off | static | radio on/off message (RNS-510 notes), weak |

## Detecting overrun

Overrun (fuel cut-off) is the state that decides charging in overrun.

| Method | Signals | Status |
|---|---|---|
| A. Antrieb-CAN, passive (500 kbit/s) | Motor_1 `0x280`: pedal byte 5 (0.4 %), idle flag byte 0 bit 0, indicated torque byte 1, driver torque request byte 7, clutch switch byte 0 bit 3; RPM bytes 2-3 x 0.25. Motor_2 `0x288` bit 16: brake light switch | In the DBC. Not seen at the radio. Needs a tap on an airbag-relevant bus. |
| B. Komfort-CAN, derived | RPM, clutch, brake (0x35B), speed (0x359) | Too weak, tested. No accelerator or load information. Deceleration alone is not proof: uphill with the pedal pressed also slows the car. |
| C. OBD-II PIDs | fuel rate `0x5E`, engine load `0x04` | A T5 from 12/2013 gave almost no data through an ELM327. Active requests on the diagnostic CAN. |
| D. Own sensor | pedal sensor tap, accelerometer | Hardware work on the engine wiring. |

There is no fuel-cut flag in the DBC. Coasting has to be derived (pedal 0 %, idle flag set, RPM above idle, speed above 0).

Rule B (hypothesis, not implemented in the firmware): speed above 20 km/h, RPM above idle + 300, clutch released (0x35B d4 bit 3 = 1), RPM/speed matching a gear ratio within 5 %, deceleration below -0.3 m/s2, and no accelerator information to the contrary. A false positive only costs a little fuel and is no safety problem, because the factory behaviour is "always connected when the engine runs".

Result of rule B on `fahrt_2026-11-29` (clutch engaged, gear ratio matching, RPM above 1000, speed falling faster than 1 km/h per s; samples within 0.5 s of a marker edge skipped): precision 0.92, recall 0.19. The rule rarely fires wrongly but misses four out of five overrun samples, because in overrun the speed often stays level or rises (downhill: 31 -> 34 km/h in the first phase). Without a pedal or torque signal, level overrun cannot be told from light cruising. Only gears 1-3 up to 35 km/h were covered.

Decision basis: reliable overrun detection needs the Antrieb-CAN (Motor_1 0x280: pedal, idle flag, torque) through a second listen-only sniffer, or another load source (OBD, pedal sensor). Rule B is usable only as a cheap approximation that catches downhill braking.

## Starter battery, board battery and alternator facts

- The car has two batteries with separate voltages. The starter battery is read over the CAN (0x571). The board battery is read over BLE from the Victron charger, and the Webasto hangs on it.
- The board battery is LiFePO4. Rest voltage 13.2-13.3 V, the starter battery 12.1-12.6 V.
- The separation relay clicks at engine start and closes. About 50 A then flow into the board battery (clamp meter), at 14.5 V on the starter battery and 13.5 V on the board battery. 1 V at 50 A is about 20 mOhm between the batteries, roughly half of it in contacts, fuse and lugs. The relay opens again at engine off.
- The T5.2 has no BlueMotion and no start-stop. The alternator does not raise its voltage in overrun (tested by the user). The van is not a California; it has the factory heater and an additional board battery charged through the separation relay.
- Reported fuse rating: about 80 A.
- No source shows the relay as CAN controlled. Retrofit and factory separation relays are driven by a control wire from D+, terminal 75X or a control unit. `BatMan_1` (0x578) in the PQ DBC has relay and charge bits but looks like a status of dual-battery PQ cars and is not in our captures. The battery monitoring unit at the negative pole hangs on LIN at the gateway and is a sensor. Taking over the relay therefore means intercepting its control line.
- Charging only in overrun would move alternator load into fuel-cut phases: about 0.2 l/h, about 3 % of consumption, unmeasured.

## Design decisions

- Interior temperature: use an own sensor on the ESP32 (DS18B20, SHT3x or BME280), mounted away from the sun and the heater outlet.
- Charging decision: measure the board battery voltage with the ESP32 ADC at the pole (not at a distribution point). The CAN voltage has only 0.05 V resolution and comes from the starter battery side only.
- Tapping the Antrieb-CAN is the last resort: 500 kbit/s, airbag-relevant, and a bad tap can disturb the bus. Forum hint (unverified): cluster connector T32a pins 19/20, Komfort 8/9, Infotainment 15/16.

Modules on the Komfort-CAN according to community sources (PQ diagnostic addresses on `wiki.pq35.de`, T5 forum `tx-board.de`): instrument cluster (it also forwards the Komfort-CAN), Climatronic (08), central electrics (09), auxiliary heater (0B), doors (42, 52, 62, 72), comfort system (46), window lifters, navigation, roof unit.

## How to decode a new signal

1. Start a capture (`start_capture`) and set a `mark_event` right before each action; let the action last a few seconds and repeat it at least twice with pauses.
2. For on/off signals, list every bit that toggles between the markers (2-6 changes) and discard the IDs above that change on their own (counters, multi-frame payloads, temperatures). An action that appears in only one bit at the expected times is the candidate.
3. For values, read a reference (cluster, multimeter, GPS) at the marker and search 8- and 16-bit fields with common VW scales (x1, x0.25, /2 - 50, x0.75 - 48, (raw - 1)/190).
4. Look the ID up in `vw_pq.dbc` (opendbc) and in the BAP CAN ID map first; a matching ID and DLC gives the bit layout to test. A matching ID with another DLC is another message.
5. Confirm with a second reference point at a different value before calling it confirmed.
6. For held states (overrun), `tools/overrun_marker.py` records press/release edges with the host clock, which lines up with the capture `.log` timestamps.
7. Add the result to the tables above.

When a drive protocol is used, write down for every step: time, outside temperature (cluster), odometer, fuel level, voltage at the 12 V socket (multimeter), coolant gauge, interior temperature (thermometer at head height), and set a `mark_event` before every action.

## Sources

- https://forum.macchina.cc/t/some-vw-can-stuff-to-help-out-people-with-mk5-and-some-mk6-type-platform-vehicles/660
- https://docs.openvehicles.com/en/latest/components/vehicle_vweup/docs/index_t26.html
- https://www.hackster.io/databus100/digital-speedometer-to-car-s-instrument-cluster-via-can-bus-66e273
- https://raw.githubusercontent.com/commaai/opendbc/master/opendbc/dbc/vw_pq.dbc
- https://tx-board.de/threads/can-bus-im-volkswagen.20100
- https://wiki.pq35.de/General_Info/Can_Bus
- https://github.com/MIGINC/BAP_RE (CAN ID map, PQ CAN channels)
- https://github.com/AxesOfEvil/VW_MkVI_Dynaudio (Golf 6: 0x5C1, 0x621, 0x635)
- https://vehicle-reverse-engineering.fandom.com/wiki/Volkswagen (Passat B6: 0x531, 0x65D, 0x635)
- https://github.com/v-ivanyshyn/parse_can_logs/blob/master/VW%20CAN%20IDs%20Summary.md (a Golf log: 0x497, 0x5E0)
- https://github.com/an-ven/VW-Instrument-Cluster-Controller (Up! cluster: 0x58C)
- https://raw.githubusercontent.com/ebjerk01/rns510-re/master/can-bus-findings.md (0x575, 0x661, BAP IDs)
- https://tx-board.de/threads/gesucht-can-bus-komfort-infotainment-daten-von-vw-t5-2-multivan.165849

## Disproved, do not retry

| Claim | Test | Result |
|---|---|---|
| Coolant = d3 - 64 in 0x35B | Capture after a cold night: d3 = 82 and 0x3E5 d5 = 82 | Wrong. Scale x 0.75 - 48 gives 13.5 degC; d3 = 73 against heater 76 in one capture was chance. |
| Odometer 16-bit variant from OVMS | Compared with the cluster | Wrong for this car, the 20-bit layout of 0x65D matches. |
| Engine speed in 0x353 (Audi notes) | Drive and stationary captures | 0x353 never appeared; rpm is in 0x35B. |
| 0x550 is `Airbag_2` | DBC comparison | DBC has DLC 2, ours has DLC 8 and is static; another message on another bus. |
| Rule B alone detects overrun | `fahrt_2026-11-29`, 4 phases | Precision 0.92, recall 0.19, see "Detecting overrun". |
| The phone side of the cluster (0x66F/0x67C) is unanswered in the car | Read-only captures `mfa_bap_readonly`, `mfa_phone_menu_markers` | Wrong. A phone FSG answers with heartbeat and FrameData pages. |
| 0x67A shows the audio menu | Audio menu captures with and without music | Wrong. 0x67A only switches the PDC display; the audio menu is 0x66C (LSG 0x31). |
| The wiper stalk keys are not on 0x5BF/0x5C1 | Captures without a marker per key | Wrong. Up `22`, down `23` and reset `28` are on both IDs. |

Open items: see [ideas](../ideas.md).
