# VW T5.2 Komfort-CAN: IDs, vehicle signals, overrun charging

Status 2026-11-30. This file replaces `can-t5-id-reference.md` and `can-t5-vehicle-signals.md`.
It is the one place for every CAN ID seen at our tap point, the vehicle signals decoded from
them, the signals that are not on the bus, and the plans that depend on them (trip log, overrun
charging). The heater frames (0x3E5, 0x5D3, 0x3E3) have their evidence in `can-t5-webasto.md`.
Update this file whenever an ID is decoded or a meaning is ruled out.

Data: stationary test in the car with the engine running (capture `session_2026-11-29_baseline`,
28 markers, every value checked against a reference by the user) and a short drive (capture
`fahrt_2026-11-29`, overrun phases marked by the passenger with `tools/overrun_marker.py` in
`fahrt_2026-11-29.overrun.jsonl`). **Speed is on the bus, an engine load or accelerator signal
is not.** On 2026-11-30 the undecoded IDs were compared with public sources, see "Research
2026-11-30".

## Conventions and setup facts

- **Bus:** Komfort/Infotainment-CAN, 100 kbit/s, 11-bit IDs, tapped at the radio Quadlock
  (A9 CAN-H, A10 CAN-L, GND, no terminator). Low-speed fault-tolerant CAN: asleep, CAN-L sits
  high (5-12 V) and CAN-H at 0 V; that is normal.
- **Byte numbering:** d0 is the first data byte (0-based). The VW forum numbers from 1, so
  their "Byte 1" is our d0.
- **u16 LE:** `d1..d2` means `d1 + 256*d2`.
- **Bit numbering:** bit 0 = LSB (`0x01`), bit 7 = MSB (`0x80`).
- **Confidence:**
  - **confirmed**: compared against a reference (cluster, multimeter, user action) at least
    twice, or once with an exact match and a plausible trend.
  - **one point**: one matching reference reading.
  - **likely / candidate**: layout or meaning taken from another VW model or a DBC and matching
    our observation, not tested in the T5.
  - **observed**: follows an action, meaning inferred.
  - **unknown**: only period and DLC are known.
- **Period and presence:** measured on 2026-11-29 in three states. "ign off" means ignition
  off with the bus awake (it sleeps about 20 s after the last activity).
  - `session_2026-11-29_baseline`: ignition on, engine idling, stationary.
  - `fahrt_2026-11-29`: driving.
  - `vent_tests_2026-11-29`: ignition off, bus awake.
- **Firmware:** decoders live in `lib/webasto_core/can_frames.cpp`. "fw" in the tables means
  the receiver decodes the signal.
- The Android head unit decodes speed, RPM, odometer and fuel through a SimpleSoft CAN box on
  the **same line**; the user taps the box connector. So these values travel on this bus, at
  least in the right vehicle state.
- Our captures so far:

  | State | Captures |
  |---|---|
  | ignition on (`0x575` d0 = `87`), engine off | `baseline_radio_awake`, `roof_panel_actions*`, `tx_test_heat` |
  | ignition off, bus awake | `ign_off_sleep`, `heat_2min`, `vent_manual`, `bit7_tests`, `off_retry`, `panel_vent` |
  | ignition on, engine idling, stationary (2026-11-29) | `session_2026-11-29_baseline` |
  | driving up to about 35 km/h in gears 1-3, 4 marked overrun phases (2026-11-29) | `fahrt_2026-11-29` |

  Before 2026-11-29 the engine never ran and the car never moved. IDs sent only with a running
  engine or while driving are missing for the same reason. **The absence of 0x280, 0x1A0, 0x320
  and 0x353 is therefore not evidence that the data is not on the bus.**
- The PQ DBC (opendbc `vw_pq.dbc`, 86 messages) is for the Antrieb-CAN and Kombi messages.
  Only 0x470, 0x497, 0x550 and 0x60E of our 66 IDs appear in it (see "Research"). For the
  Komfort-CAN we rely on reverse-engineering notes from other VW models (Touran, Polo 9N,
  Passat B6/B7, Audi, e-Up). **Nothing exists for the T5.2.**

## Decoded IDs

| ID | DLC | Period | Present | Content | Confidence | fw |
|---|---|---|---|---|---|---|
| 0x359 | 8 | 100 ms | always (bus awake) | **Vehicle speed** km/h = (d1..d2 u16 LE - 1) / 190. d2 = `FF` is invalid (seen about 1 s at the start of a drive). Constant while stationary. | signal confirmed, scale one point (about 30 km/h; /190 vs /200 not settled) | yes |
| 0x35B | 8 | 100 ms | always | **Engine:** d1..d2 u16 LE x 0.25 = rpm. d3 x 0.75 - 48 = coolant degC (same scale as 0x3E5 d5). d4 bit 3 = clutch (1 released, 0 pressed). d4 bits 0 and 1 = brake pedal (both 1 when pressed; probably brake light and brake test switch). d4 also had `20..2B` during cranking. d7 bit 7 went to 1 after about 5 min idle, meaning unknown. | rpm, clutch, brake, coolant confirmed | yes |
| 0x3E1 | 8 | 100 ms | always | **Climatic.** d0 `20` blower off, `02` blower on (ign on); `C0`/`E0` at wake-ups with ign off. d4 `00` off, `3E` blower step 1, `FA` step 2-4; with the engine running this coincided with the heater starting as Zuheizer, so d4 is probably the heat request, not the blower step. d2 flips `13/14/15` (fast while the Zuheizer runs), same as 0x58C d4; meaning unknown. | observed | no |
| 0x3E3 | 8 | 800 ms (ign on) | always | **Heater echo:** d4 `01` while the heater is active, `00` otherwise; 40-120 ms after 0x3E5. Not the interior temperature (e-Up formula does not apply, d2 is 0). | observed | no |
| 0x3E5 | 8 | 200 ms | always | **Heater status** (Webasto). d0 radio/start bits (always `00` in normal operation). d1: b0 vehicle blower, b1 control LED, b2 combustion, b3 water pump, b4-6 error code, b7 error stored. d2..d3 u16 LE: low 14 bits fuel ml, b14 parking heater, b15 Kl.30 lost. d4 heating power raw (`F1` full load). d5 x 0.75 - 48 = coolant degC. d6 b0 dosing pump, b1 water warm. d7 b0 ventilation active. Zuheizer run (engine on): d0 `00`, d1 `0C` (combustion + pump), LED clear. **The roof unit follows the LED bit (d1 b1) to decide its own state** (test F). Full layout in `can-t5-webasto.md`. | confirmed | yes |
| 0x400 | 8 | 233 ms | always | OSEK network management (0x400 + node number). d4 bit 7 = brake pedal (0.1-0.4 s later than 0x35B), d4 bit 6 = low beam. | brake confirmed, low beam one point | no (0x35B used) |
| 0x40C, 0x427, 0x438, 0x43A | 8 | 233 ms | always | OSEK network management of other nodes. 0x438 is often the first frame when another ECU wakes the bus; 0x427 when the heater wakes it during run-on. | observed | no |
| 0x470 | 8 | 50 ms | always | **Body / cluster (BSG_Kombi).** vw_pq.dbc defines this ID with DLC 5 and our bytes match it where tested. d0: b0 turn lamp left, b1 turn lamp right, b2 trailer lamp, b3 hazard mode, b4 alarm battery, **b5 reverse light** (`40` -> `60`), b7 charge lamp (`C0` -> `40` at ignition off). d1: **b0 driver door open**, b1 passenger door, b2 rear left, b3 rear right, b4 bonnet, b5 tailgate, b7 undervoltage. d2 b0-6 = **terminal 58d dimming in %** (`00` -> `50` = 0 -> 80 %), b7 error flag. d3 b0-6 = terminal 58s dimming in % (`46` -> `50` = 70 -> 80 %), b7 error flag. d4 b0 power steering fault lamp, b2/b3 rear backrest left/right locked. d5..d7 are not in the DBC (d5 bits 0 and 3 changed with the low beam). Handbrake: **not** in here. | reverse, driver door, dimming confirmed by one cycle each; the other DBC bits are candidates, untested | yes |
| 0x527 | 8 | 200 ms | always | **Outside temperature** degC = d5 / 2 - 50. d6 drifts with it. | confirmed | yes |
| 0x571 | 6 | 500 ms | always | **Starter battery voltage** V = d0 x 0.05 + 5 (measured behind the wiring, up to 0.15 V below the poles). d1..d4 `0F 00 08 04` with ign on and engine stopped, `00 00 00 00` otherwise; meaning unknown. The board battery is not on this bus. | confirmed (4 multimeter points) | yes |
| 0x575 | 4 | 200 ms | always | **Ignition / engine:** d0 `00` or `01` key off (`01` with the key in), `87` ignition on and engine stopped, `07` engine running, `05` briefly while stopping. Ignition on = bit 1. | confirmed | yes |
| 0x5D3 | 2 | 500 ms | always | **Roof unit heater mode** (7E7906453C). d0: `00` off, `02` heat, `04` ventilate, plus bit 7 = **fault stored in the roof unit** (`80/82/84`; cleared with VCDS, set again by a foreign ventilate command), which commands must mirror. d1 always `00`. A frame wakes a sleeping bus. Commands are adopted only as far as the heater's LED (0x3E5) agrees: heat and off work, ventilate never (also not with radio-remote codings). | confirmed | yes (TX) |
| 0x5E1 | 7 | 200 ms | always | **Cabin blower:** d0 `80` off, `00` on, only valid with the ignition on (with ign off d0 is often `00` regardless). | confirmed | yes |
| 0x621 | 8 | 100 ms | ign on only | **Fuel level** litres = d3. d0 bit 5 toggles; d5..d6 drift like temperatures (d6 equals 0x635 d2). A Golf 6 source says d3 bit 7 is a low-fuel flag below 10 l; the firmware masks it (`d3 & 0x7F`, see "Research"). | one point (33 l) | yes |
| 0x635 | 3 | 200 ms | always | d2 equals 0x621 d6, drifts slowly; probably a temperature. Golf 6 / Passat B6 use this ID for lights-on and dash illumination (d0), untested here. | observed | no |
| 0x65D | 8 | 1 s | always | **Odometer** km = ((d3 & 0x0F) << 16) \| (d2 << 8) \| d1. d6..d7 count. The 16-bit variant from OVMS is wrong for this car. (A Passat B6 source calls this ID date and time.) | confirmed (296 314, 296 655 km) | yes |
| 0x65F | 8 | 200 ms | ign on | **VIN** in ASCII (`WV1ZZZ7HZD...`), three frames in rotation, d0 = index 00/01/02. | confirmed | no |
| 0x665 | 7 | 1 s | always | d0 `00` -> `80` at every wake-up, `80` throughout with ign on. | observed | no |

### Evidence per signal

| Signal | ID | Evidence |
|---|---|---|
| Ignition, engine | 0x575 | 2026-11-29: `87` -> `01` at ignition off, `07` with the engine running, `07` -> `05` -> `01` when the engine was switched off. `00` in older captures. Also `0x470` d0 `C0` -> `40`. |
| Engine speed | 0x35B | 1547 rpm on CAN against 1548 read by the user, 864 against 863. The crank shows as 0 -> 121 -> 389 -> 1184 rpm overshoot -> about 900 rpm idle. Not 0x353 as the Audi notes suggest; 0x353 never appeared. |
| Coolant temperature | 0x35B | After the night (engine and heater cold) d3 = 82 and 0x3E5 d5 = 82, so both use the same scale, the heater's known x 0.75 - 48 -> 13.5 degC. While warming up with the heater running as auxiliary heater, the heater circuit runs ahead of the engine (61.5 vs 58.5 degC). The user called the value plausible against the gauge. The older `d3 - 64` matched only by chance (d3 = 73 vs heater 76 in one capture). |
| Clutch pedal | 0x35B | Two presses, about 4 s each, in the dedicated test; also 0 while engaging reverse. |
| Brake pedal | 0x35B, 0x400 | Two presses in the dedicated test, plus while cranking, during the handbrake test and at reverse. 0x35B reacts 0.1-0.4 s before 0x400 (d4 bit 7). The two bits of 0x35B are probably the brake light switch and the brake test switch. |
| Board voltage | 0x571 | Four multimeter readings at the starter battery poles on 2026-11-29: 12.1 V / CAN 12.2 V (ignition off), 12.4 / 12.25 (ignition on, CAN measures behind the wiring), 14.5 / 14.45 (idle), 12.6 / 12.55 (just after engine off). Same scale as the Golf 5/6 notes. |
| Outside temperature | 0x527 | d5 = `6D` gives 4.5 degC, the cluster showed 4.5 degC. Same formula in the e-Up and Golf 6 notes. |
| Odometer | 0x65D | `7A 85 F4` = 296 314 km (2026-11-22) and `CF 86 F4` = 296 655 km (2026-11-29), both equal to the cluster. Same layout as the e-Up. |
| Fuel level | 0x621 | d3 = `21` = 33 l, the cluster showed 33 l. Needs a second reading at another level. |
| Driver door | 0x470, 0x381 | 0x470 d1 bit 0; 0x381 d0 bit 0. Open from 8.3 s to 12.9 s in the test. The other doors were not tested. |
| Low beam | 0x470, 0x400 | 0x470 d2 `00` -> `50`, d3 `46` -> `50`, d5 bits 0 and 3; 0x400 d4 bit 6. One on/off cycle. Turn signals were not tested. d2/d3 are the instrument dimming percentages (see 0x470), the firmware tests `d2 != 0`. |
| Reverse gear | 0x470 | d0 bit 5 (`40` -> `60`). One cycle; the DBC names this bit "Rueckfahrlicht". |
| Cabin blower on/off | 0x5E1, 0x3E1 | 0x5E1 d0 `80` off, `00` on; 0x3E1 d0 `20` off, `02` on. Blower steps 0 -> 4 -> 0, step by step with a marker each. |
| Climatic heat request (hypothesis) | 0x3E1 | d4 `00` blower off, `3E` step 1, `FA` steps 2-4. Only three values for five steps, so this is not the blower step. It appeared together with the heater starting as an auxiliary heater, so it is probably the heat request to the heater. The e-Up lists seven values (57, 66, 7D, 98, BB, DE, FA) for its blower speed, so this field may be a power scale. |
| Vehicle speed | 0x359 | 31-34 km/h on CAN in the first overrun phase, the user read about 30 km/h. That reading cannot tell /190 from /200 (5 %); needs a steady GPS reference at 50 or 80 km/h. Same formula as 0x351 (Golf, Touran, Audi) and 0x320 (e-Up), but on ID 0x359; 0x351 and 0x320 never appeared. 0x359 is constant while stationary, which is why it was not noticed before. |
| Gear (derived) | 0x35B / 0x359 | rpm / (km/h): about 138 in 1st, 72 in 2nd, 42.7 in 3rd. Constant within +-2 % while the clutch is engaged. Gears 4 and 5 were not driven. |

## Signals looked for and not on this bus

| Signal | Test | Result |
|---|---|---|
| Engine load, torque, accelerator, injection | Bytes compared between the marked overrun phases and driving with the clutch engaged above 8 km/h | No byte separates them better than 51 % (the best ones are outside temperature, coolant, speed and counters). VW sends these in Motor_1 (0x280) on the Antrieb-CAN; the gateway forwards only RPM, coolant, clutch and brake (0x35B). |
| Handbrake | Released and pulled twice (2026-11-29) | No bit followed; the warning lamp is probably wired directly. |
| Temperature setpoint (Climatic) | 18 -> 22 -> 18 degC in 0.5 degC steps | Nothing followed. |
| Blower step 0-4 | Stepwise with a marker each | Only off / step 1 / step >= 2 (0x3E1 d4). |
| Interior temperature | Captures since 2026-11-22 | Not found; the Climatronic evaluates its sensor locally (diagnostic measuring block only). The e-Up formula for 0x3E3 does not apply. |
| Overrun (coasting) | none | Not on this bus, see "Detecting overrun". |
| Second battery (voltage, current), relay state | Engine running, relay closed, 50 A | 0x570, 0x578 and 0x392 never appear. |
| Speed in 0x351 / 0x320, rpm in 0x353 (other VW models) | Drive | These IDs never appear; speed is 0x359, rpm 0x35B. |

## IDs not decoded yet

Period and presence as measured on 2026-11-29. "-" in a column means the ID did not appear in
that state. "Notes" are observations, not meanings. "Candidate" is the result of the research
below.

| ID | DLC | Period | ign on | drive | ign off | Notes | Candidate |
|---|---|---|---|---|---|---|---|
| 0x151 | 4 | 100 ms | yes | yes | yes | d2/d3 high nibble counts (16 values): alive counter | |
| 0x2C1 | 6 | 100 ms | yes | yes | yes | static so far | |
| 0x367 | 8 | 200 ms | yes | yes | yes | static so far | |
| 0x369 | 8 | 100 ms | yes | yes | yes | d2..d5 change while driving (`22/33/00`), not a load signal | |
| 0x381 | 6 | 100 ms | yes | yes | yes | d0 bit 0 = driver door (duplicate of 0x470 d1 bit 0) | d0 bit 1 = doors locked (e-Up) |
| 0x397 | 8 | 100 ms | yes | yes | yes | static so far | |
| 0x3B5 | 6 | 100 ms | yes | yes | yes | static so far | |
| 0x3C3 | 8 | 100 ms | yes | yes | yes | d5/d7 nibble counter; d1 varies while driving (`00`, `80`-`9A`), not overrun | |
| 0x457 | 3 | 100 ms | yes | yes | yes | static so far | |
| 0x497 | 8 | 100 ms | yes | yes | - | d2 `00` -> `A0/A2/82` and d7 `20` -> `24` around engaging reverse | **Parkhilfe_01 (PDC)**, likely |
| 0x4B9 | 6 | 100 ms | yes | yes | yes | static so far | |
| 0x4BD | 6 | 100 ms | yes | yes | yes | static so far | |
| 0x531 | 4 | 50 ms | yes | yes | yes | d2/d3 high nibble counter; d1 bit 6 toggled once | lights / turn signals (d2 low bits or d0), candidate |
| 0x550 | 8 | 200 ms | yes | yes | - | static so far | not Airbag_2 (DBC DLC 2) |
| 0x555 | 8 | 100 ms | yes | yes | yes | d1 rises slowly with time (temperature?), d7 counts up slowly, d3/d4 small changes | |
| 0x58C | 8 | 100 ms | yes | yes | - | d4 mirrors 0x3E1 d2 (`13/14/15`) | cluster lamps (Up! notes: d0 start/stop text, d7 bit 0 brake pedal lamp, bits 6/7 cruise lamp), weak |
| 0x591 | 8 | 200 ms | yes | yes | yes | static so far | |
| 0x5B5 | 8 | 200 ms | yes | yes | yes | d0/d1 alternate in pairs (`08/07`, `0E/01`, `02/0D`) | |
| 0x5BF | 4 | sporadic | yes | - | - | seen briefly | steering wheel buttons?, weak |
| 0x5C1 | 4 | sporadic | yes | - | - | seen briefly | **steering wheel buttons (MFL)**, likely |
| 0x5D1 | 2 | 200 ms | yes | yes | yes | static so far (`10 00`) | |
| 0x5F5 | 8 | 500 ms | yes | yes | yes | static so far | |
| 0x60E | 2 | 1 s | yes | yes | - | static so far | Einheiten_1 (units, d0 bit 0), candidate |
| 0x629 | 8 | 1 s | yes | yes | - | d2 bits 1/3 toggle | |
| 0x62B | 8 | 1 s | yes | yes | - | d0 counts up about 1-2 per 6 s; d4 +1 per minute with ign on | d4 may be a clock minute counter |
| 0x62D | 8 | 1 s | yes | yes | - | d4 +1 per minute with ign on | d4 may be a clock minute counter |
| 0x64F | 8 | 500 ms | yes | yes | yes | static so far | |
| 0x651 | 8 | 100 ms | yes | yes | yes | static so far | |
| 0x653 | 4 | 500 ms | yes | yes | yes | static so far | |
| 0x655 | 8 | 500 ms | yes | yes | yes | static so far | |
| 0x658 | 8 | 100 ms | yes | yes | yes | static so far | |
| 0x661 | 8 | 620 ms | yes | yes | short | static so far | radio on/off (RNS-510 notes), weak |
| 0x67A | 4 | 620 ms | sporadic | yes | - | | BAP request of the radio, see below |
| 0x680 | 3-8 | sporadic | rare | - | rare | | |
| 0x6CA | 3-4 | sporadic | rare | rare | - | d1/d2 changed once around reverse | BAP request of the radio to the rear-view camera, likely |
| 0x6CB | 2 | 100 ms | short | - | - | seen briefly | BAP request of the radio to the Climatronic |

**Multi-frame payloads** (variable DLC, first byte `80`/`C0` start or `3x`/`4x`/`9x` follow-up):
0x62C, 0x63B, 0x66C, 0x66F, 0x67C, 0x67D, 0x6C7, 0x6D2, 0x6DA. They repeat the same 7-17
variants about every 10 s, hide no control input from the tests above (handbrake, setpoint,
blower step), and are **BAP traffic** (see "Research"). Cyclic index/identification tables,
unchanged for hours: 0x62C, 0x63B, 0x66F, 0x6D2, 0x6DA; multi-frame also 0x66C, 0x67D, 0x6C7.
Not BAP, but counters: 0x62B and 0x62D (d4 +1 per minute while the ignition is on).
0x3E1 d2 and 0x58C d4 flip between `14` and `15` (20/21): fast while the heater runs as
auxiliary heater, otherwise every few seconds; meaning unknown.

## Research 2026-11-30

Sources are listed at the end. Everything here comes from other VW models or from the PQ DBC;
**nothing was tested on the T5**. A candidate becomes decoded only after a test or a matching
check against the captures (listed per row under "check").

### Matches and candidates

| ID | Finding | Confidence | Check |
|---|---|---|---|
| 0x470 | Same ID as `BSG_Kombi` (1136) in `vw_pq.dbc`, DLC 5. Reverse light (d0 b5), driver door (d1 b0) and the dimming bytes match what we measured. Gives candidates for turn lamps (d0 b0/b1), hazard (b3), other doors, bonnet and tailgate (d1 b1-b5). | reverse, door: strong; rest candidate | test 4b: open each door, bonnet, tailgate, turn signals, hazard lights; the T5 sliding doors may map to rear left/right |
| 0x497 | Same ID as `Parkhilfe_01` (1175), DLC 8. d2 `A0` = rear buzzer active (b5) + audio ducking (b7); `A2` adds rear display on (b1); `82` = display on + ducking. d7 `20` -> `24`: Display_Kundenwunsch (b5) then Systemzustand (b2) changes. This fits what we saw when reverse was engaged (the T5 has PDC at the rear). A Golf log also lists d1 and d7 as parktronic. | likely | drive towards an obstacle in reverse: d4 (rear tone frequency/volume) and d5 (front) should change |
| 0x5C1 | Steering wheel buttons on Golf 5/6, Passat B7 (DLC 1 on Golf 5, 4 on Golf 6 and ours). Golf 6: `06 00 00 60` vol up, `07` vol down, `03` left, `02` right, `2A` mic, `1A` phone, `29` return, `01` change input, `0A` menu, `22` up, `23` down, `28` ok, `2B` mute. | likely (DLC and sporadic presence match) | read d0 of the 0x5C1 frames in the captures, press the wheel buttons with markers |
| 0x5BF | A forum thread title lists 0x5C1 and 0x5BF together as steering wheel frames of a MQB MIB2; the page could not be read. | weak | same test as 0x5C1 |
| 0x381 | e-Up: d0 `02` = doors locked. Ours: d0 b0 = driver door. | candidate | lock and unlock with the key, mark it |
| 0x531 | Passat B6 wiki: DLC 4, d2 low bits = turn signals (`01` left, `02` right, `03` both), d2 also holds other data. e-Up: d0 `00` = headlights off. Ours: d2/d3 high nibble is a counter, d1 b6 toggled once. | candidate | test 4b: turn signals and hazard lights |
| 0x635 | Golf 6: d0 b0 lights on. Passat B6: DLC 4, d0 = dash illumination in %. Ours: DLC 3, d2 = temperature-like. | candidate | switch the lights while the marker runs, read d0 |
| 0x60E | Same ID as `Einheiten_1` (1550) in the DBC, DLC 2 (one bit: speed unit). Same DLC and static, as expected for a setting. | candidate | read d0 b0 in the captures |
| 0x6CA | BAP request ID of the radio (`BAP_ASG_04`) to the rear-view camera, "does not cross the gateway". Ours appears around reverse. | likely | none, it is not useful for the receiver |
| 0x6CB | BAP request ID of the radio (`BAP_ASG_05`) to the Climatronic (LSG 0x01/0x02), crosses the gateway to the Komfort-CAN. | likely | none |
| 0x67A | BAP request ID of the radio (`BAP_Anzeige_02`) for PDC, hybrid and sign recognition. | likely | none |
| 0x661 | RNS-510 notes (from two community projects): radio on/off message. Ours: DLC 8, 620 ms, static. | weak | none |
| 0x58C | Up! cluster project: d0 start/stop messages, d7 b0 green brake pedal lamp, b6/b7 cruise indicator. The T5.2 has no start/stop; our d4 mirrors 0x3E1 d2, which this layout does not explain. | weak | read d0 and d7 in the captures |
| 0x62B, 0x62D | d4 counts +1 per minute while the ignition is on. Hypothesis: clock minutes. | hypothesis | does it wrap at 59/60 or at 255? |
| 0x621 | Golf 6: d3 = fuel litres, **bit 7 of d3 = low-fuel flag (below 10 l)**, d0 b2 = wiper state. Without masking the value would jump above 128 l when the tank is nearly empty; `decodeFuelLevel` now masks `d3 & 0x7F` (2026-11-30, harmless if the flag does not exist). | likely | read d3 at a low tank level, test 9 |
| 0x575 | e-Up: d3 `00`/`10` = windscreen heater off/on, d0 = key position. | candidate | check d3 b4 with the windscreen heater |
| 0x550 | `Airbag_2` (1360) has the same ID, but DLC 2 in the DBC; ours is DLC 8 and static. **Not the same message.** The DBC is for another bus. | ruled out | |

### The multi-frame IDs are BAP

BAP (Bedien- und Anzeigeprotokoll, operating and display protocol) is the VW protocol between
function modules (phone, parking, Climatronic, tyre pressure, aux heater, amplifier, rear
camera) and the display module (cluster or radio). It uses 11-bit IDs in the 0x61D-0x6FD
range, frames with a 2-byte header, and segments longer messages (start byte `80`/`C0`, then
`3x`/`4x`/`9x`). Table of our IDs against the community CAN ID map (PQ, cluster `Passat B7`):

| ID | BAP name | Meaning |
|---|---|---|
| 0x62C | BAP_MDI_02 | phone module (MDI) to the radio, LSG 0x30 |
| 0x63B | BAP_Telefon_03 | phone book to the radio, LSG 0x29 (with 0x6D5) |
| 0x66C | BAP_AUDIO | radio to the cluster, audio info, LSG 0x31 |
| 0x66F | BAP_Telefon_04 | phone module to the cluster, LSG 0x2B |
| 0x67C | BAP_ASG_07 | cluster asks the infotainment modules (phone, audio, navigation) |
| 0x67D | BAP_NAVI | navigation/compass to the cluster, LSG 0x32 |
| 0x6C7 | BAP_ASG_03 | radio asks phone, TV and amplifier (LSG 0x28, 0x2D) |
| 0x6D2 | BAP_Telefon_01 | phone module to the radio, LSG 0x28 |
| 0x6DA | BAP_OPS | parking (PDC/PLA) to the cluster, LSG 0x0A |
| 0x67A | BAP_Anzeige_02 | radio asks PDC, hybrid, sign recognition |
| 0x6CA | BAP_ASG_04 | radio asks the rear-view camera |
| 0x6CB | BAP_ASG_05 | radio asks the Climatronic |

`lib/webasto_core/bap_reassembly.h` reassembles these frames (single, start and continuation
frames, four channels per CAN ID, 500 ms timeout; native tests in `test/test_bap_reassembly/`,
including the 39-byte RDK message of the BAP_RE documentation). It is **not wired into the
firmware**. `tools/bap_decode.py CAPTURE.log` applies the same rules to a `candump -L` capture
(summary per ID/LSG/function, or `--id 6DA --fct 0x13 --changes` for one stream).

#### Decoding result (capture `fahrt_2026-11-29`, 2026-12-01)

Almost all BAP traffic is **heartbeat status of constant values** (identity, version, state); it
carries no vehicle data. Only three streams change:

| Stream | Meaning | Evidence |
|---|---|---|
| 0x6DA LSG 0x0A (OPS) function 0x13, Status, 4 bytes | **PDC distance per rear sensor**, `ff` = no obstacle. Our T5 reports bytes 1 and 2 first, then 0 and 1 (outer sensors) | Idle at `ff ff ff ff`. In the second reverse run (reverse light on at 229.5 s, off at 255.4 s) it falls `ff 82 ff ff` (252.4 s) -> `ff 56 86 ff` -> `ff 1d 39 ff` -> `17 17 41 ff` (254.2 s), 17 distinct values. Looks like **centimetres** (0x82 = 130, 0x17 = 23) at about 0.5 m/s, **not verified** with a tape measure |
| 0x6DA function 0x14 (Status, 2 bytes `xx 01`/`xx 00`) and 0x16 (1 byte) | PDC active: `01` from about 0.5 s before reverse is engaged, `00` a few seconds after it ends | `0x16` 01 at 74.8 s and 228.9 s, 00 at 101.6 s and 254.5 s; reverse light 75.4 s/229.5 s |
| 0x67A (radio asks PDC, `BAP_Anzeige_02`) function 0x14, SetGet | radio switches the PDC display on (`01 ff`) and off (`00 ff`) | 0.0, 26.7, 154.4, 179.8 s |
| 0x66C LSG 0x31 (audio) function 0x12, Status, 2 bytes | audio state of the radio: `04 01`/`05 01` -> `05 00` | 75.5 s, 93.5 s, 229.5 s, in step with the PDC (audio ducking) |

Everything else (0x62C phone module, 0x63B phone book, 0x66F phone to cluster, 0x67D navigation,
0x6C7 radio asks the amplifier/phone, 0x6D2 phone) is cyclic heartbeat with one distinct payload
per function, so **no useful information for the heater receiver**. No heater, Climatronic or
tyre-pressure BAP IDs exist in any capture. The old 0x497 candidate (`Parkhilfe_01`) changes in step
with it (d2 `A0`/`A2`/`82` while reverse is engaged, d5 `80`/`C0` while the sensors report an
obstacle, d1 `A0` when it ends), so 0x497 is the **coarse PDC state** and 0x6DA function 0x13 the
**distance**.

Next if the PDC is wanted (parking distance on the OLED or in the PWA): measure two or three
distances with a tape measure to confirm the scale, then decode with `decodePdc()` in
`can_frames.cpp` after wiring the reassembler into the receiver.

So these IDs carry display data for the radio and the cluster. The T5.2 radio and cluster talk
over BAP; **0x6DA (parking to the cluster) probably carries the PDC state in more detail than
0x497**. Decoding needs reassembly of the segmented frames. BAP IDs that the community lists
but that never appeared in our data: 0x66E (aux heater, LSG 0x03), 0x6DB (Climatronic), 0x6C8
and 0x6C9 (cluster requests), 0x6DD (tyre pressure), 0x6DF/0x6DE (lights, comfort settings).
None of these heater or Climatronic BAP IDs appeared, so on this T5 the heater state is only
in 0x3E5 (not proven for IDs that are silent while the ignition is on).

### Participants on the Komfort-CAN

PQ platform, `wiki.pq35.de` (diagnostic addresses): 06 passenger seat, 08 Climatronic,
09 central electrics, 0B auxiliary heater, 16 steering column electronics, 36 driver seat,
3D special functions, 42 driver door, 46 comfort system, 52 passenger door, 62/72 rear doors,
69 trailer hitch, 76 parking aid (old), 7D electric auxiliary heater. T5 forum (`tx-board.de`):
instrument cluster (it also forwards the Komfort-CAN), Climatronic, window lifters, navigation,
roof unit, auxiliary heater. The Komfort-CAN keeps working on one wire (single-wire mode) when
one line breaks, which is why the bus tolerates a missing terminator.

### Cross-platform caveats

- The same ID means different things on different platforms: 0x65D is the odometer on the
  e-Up and on the T5, "date and time" in a Passat B6 note and `ESP_20` on the ID.4;
  0x658 is `Licht_vorne_01` on the ID.4; 0x550 is `Airbag_2` in the PQ DBC. Use a number from
  another platform only after it matches a measurement of ours.
- IDs and layouts can differ between software versions of the same module (BAP map note).

### Not found

No public source was found for 0x151, 0x2C1, 0x367, 0x369, 0x397, 0x3B5, 0x3C3, 0x457, 0x4B9,
0x4BD, 0x555, 0x591, 0x5B5, 0x5D1, 0x5F5, 0x629, 0x64F, 0x651, 0x653, 0x655, 0x658, 0x665,
0x680. A search for "T5.2 Komfort CAN" finds only requests for logs and head-unit adapter
forums; the SimpleSoft/Raise CAN boxes decode only a few signals for the T5. The open
possibility is the VW "CAN ID database" of other forums that could not be read here
(`hugovw1976` post, XDA; the CANid database linked from the Dynaudio project).

## Experiment: display in the cluster through BAP

Status 2026-11-30: planned, firmware written (host tests only), **nothing run on a cluster**.
Idea (user): the RCD 310 was removed and an Android head unit sits in its place. That head unit
only listens (CAN box), so the cluster's BAP side towards a radio and a phone module may be
unanswered. A foreign module could take that role and put text pages into the cluster's MFA+.

### What the sources allow (all from PQ Golf/Passat, none from a T5)

- **LSG 0x2B "UHV_SecondaryDisplay"**: the phone module (FSG) sends whole text screens, the
  cluster (ASG) draws them. IDs: phone to cluster `0x66F`, cluster to phone `0x67C`. Needs no
  cluster coding, but the **gateway** must be coded in a car (one source: installation list entry
  "75 telematics"). The user's cluster is coded for radio and phone.
- **Page**: frame 7 is the phone page. On the cluster tested on the bench it has four visible
  cells: 0 top small (about 15 characters), 1 middle large (about 9), 2 and 3 bottom left and
  right (about 8 each). Cells 4 and up are not drawn. Text is UTF-8, icons are private-use
  characters (a wrong one draws a box).
- **Cell types** (0x00 string, 0x01 directory, 0x02 file name, 0x03 phone number, 0x04 menu
  item, 0x05 check box, 0x06 radio button, 0x07 speller, 0x08 sub menu) and attribute bits
  (0x80 visible, 0x08 activated, 0x04 selected, 0x02 focused, 0x01 selectable). Only plain strings
  with 0x80 and 0x00/0x81/0x82 were seen in a car log; how the cluster draws the other types is
  **untested**, which is what the experiment is for.
- **Keys**: the phone module reads the steering wheel on plain CAN `0x5C1` (`[key] 00 [counter]
  60`; Passat B7: up `22`, down `23`, left `09`, right `0A`, OK `28`, back `29`). **The user has
  no steering wheel keys.** The wiper stalk keys (MFA+ up/down/reset) and the cruise control stalk
  are not on `0x5C1` in our captures; their frames must be found first (capture while pressing,
  with markers). The firmware has a key map (`bap keymap`, `bap keybyte`, `bap ids`) for this.
- **Risks** (BAP_RE): an emulated phone made the cluster's ACC page **disappear** in two runs; a
  wrong BAP version can store a fault in the cluster (clear with VCDS); the cluster drops all
  data of an LSG 5 s after the heartbeat stops and asks again; a FrameStatus echo closes the
  page. Do it on a **bench with a spare cluster**, never send on an ID that a module already
  uses, and do not leave it running while driving.

### Firmware

- `lib/webasto_core/bap_fsg.h`: the FSG protocol as pure logic (BAP_Config reset, GetAll answer
  with a 44-byte StatusAll, echo of ASG properties 0x10-0x12, FrameStatus answers from the six
  transitions of the car log, segmented FrameData with at most 7 cells per message, heartbeat
  rotation, FrameDataAck, spacing of frames, key frames). Host tests in `test/test_bap_fsg/`,
  including the first screen of the car log (42 bytes).
- `lib/webasto_core/bap_demo.h`: three demo pages (status values, menu with menu items, check box,
  radio buttons and a sub menu, one cell of each type). Host tests in `test/test_bap_demo/`.
- `src/cansniffer/main.cpp`, environment **`cansniffer_bap`** (needs `tx on`): text console
  commands `bap start | stop | status | page n | key up|down|left|right|ok|back | val ... |
  set <cell> <type> <attr> <text> | clear | demo | ids | keybyte | keymap | frame | log on|off`.
  The sniffer frames are still listened to; BAP traffic from the cluster is reassembled and
  logged (`[bap] rx ...`).
- **Not known and guessed in the code**: the heartbeat period and the OperationState value of
  LSG 0x2B (taken from the rear view camera log), the exact StatusAll layout beyond the 44
  bytes, and the FrameStatus rules for situations that are not in the six car-log lines.

### Steps

1. **Read only first** (stock `cansniffer`, with markers): what does the cluster send on `0x67C`
   (`GetAll` and `Get BAP_Config` for LSG 0x2B, repeated bursts every about 20 s mean "no phone
   module here"), who sends `0x66F` and at which period, and which frames the stalk and cruise
   control keys produce (press every key twice with a marker). Use `lib/webasto_core/bap_reassembly.h`
   for the segmented frames.
2. **Bench with a spare cluster** (`cansniffer_bap`, `tx on`, `bap start`): watch `[bap] rx` and
   `bap status` (acks, visible, unknown FrameStatus). Open the phone page in the cluster menu and
   try `bap page 0|1|2`, `bap val`, `bap set`. Note which cell types draw, how many characters
   fit, whether the cluster forgets the page after 5 s without heartbeat.
3. **Keys**: map the frames found in step 1 with `bap keymap`, then move through the menu pages
   from the stalk. Until then `bap key ...` on the console works.
4. **Only then** think about the car: gateway coding, where the foreign FSG listens, what to do
   with the head unit's CAN box that may also send on `0x66F`.

## Design decisions that follow

- **Interior temperature:** use our own sensor on the ESP32 (DS18B20, SHT3x or BME280),
  mounted away from the sun and the heater outlet.
- **Charging decision:** measure the board battery voltage with the ESP32 ADC at the pole
  (not at a distribution point). The CAN voltage has only 0.05 V resolution and comes from the
  starter battery side only.
- **Engine running:** 0x575 d0 = `07` or RPM from 0x35B, both without the Antrieb-CAN.
- **Overrun:** RPM, clutch and brake are on the Komfort-CAN (0x35B), speed still needs the
  drive. The accelerator pedal is not. The engine messages (Motor_1 `0x280`: pedal, idle flag,
  driver torque) live on the Antrieb-CAN (500 kbit/s). There is no fuel-cut flag in the DBC;
  coasting has to be derived (pedal 0 %, idle flag set, RPM above idle, speed above 0). If
  speed and RPM show up on the Komfort-CAN during the drive test, "speed > 0, RPM above idle
  and no accelerator input" may be derived without the Antrieb-CAN. A T5.2 probably has no
  recuperation signalling; this is not proven.
- **Trip log:** speed and odometer from the Komfort-CAN if the test finds them. Otherwise GPS.
- Tapping the Antrieb-CAN is the last resort: 500 kbit/s, airbag-relevant, and a bad tap can
  disturb the bus. Forum hint (unverified): cluster connector T32a pins 19/20, Komfort 8/9,
  Infotainment 15/16.

## Board battery charging in overrun (user's plan)

Measured on 2026-11-29 (engine idling, see capture markers):
- The board battery is **LiFePO4**. Rest voltage 13.2-13.3 V, the starter battery 12.1-12.6 V.
- The separation relay clicks at engine start and closes. About **50 A** then flow into the
  board battery (clamp meter), at 14.5 V on the starter battery and 13.5 V on the board
  battery. 1 V at 50 A is about 20 mOhm between the batteries, roughly half of it in contacts,
  fuse and lugs rather than the cable. The relay opens again at engine off.
- Consequence: a LiFePO4 takes whatever the alternator delivers, also at idle. A DC-DC
  charger (current limit) is more important than the overrun logic; without one the relay,
  the contacts and the alternator carry 50 A continuously.
- Still open: relay type and photo, control wire (D+ or 75X), fuse rating, voltage across the
  relay contacts.

Facts from the user (2026-11-25):
- The T5.2 has **no BlueMotion and no start-stop**. The alternator does **not** raise its
  voltage in overrun; the user tested this.
- Not a California. It has the factory heater and an additional board battery that is
  charged through a separation relay.
- Plan: the ESP32 takes over the relay and closes it only in overrun.

What the research says about the relay (no source found for any of it being CAN controlled):
- Retrofit and factory separation relays are driven by a control wire from D+, terminal 75X
  or a control unit. Nothing proves that a CAN command can switch it.
- `BatMan_1` (0x578) in the PQ DBC has relay and charge bits, but it looks like a status of
  dual-battery PQ cars. It is not in our captures.
- The battery monitoring unit (at the negative pole) hangs on LIN at the gateway; it is a
  sensor, not a relay driver.
- So the ESP32 has to intercept the **control line**, not send a CAN command.

Expected gain (rough estimate, no measurement): 30 A at 14 V is about 420 W electric. With
60 % alternator and 35 % diesel efficiency this is about 0.2 l/h of diesel, about
0.25 l/100 km at 80 km/h, around 3 % of consumption. The gain comes only from moving the
alternator load into fuel-cut phases, since the voltage is not raised.

Requirements for the relay takeover:
1. **Fail-safe:** the factory control signal runs through the NC contact of an ESP32-driven
   relay, so a dead ESP32 gives the factory behaviour.
2. The connection stays open when the engine is off and while cranking, as in the factory.
3. **Minimum on-time and off-time** (for example 5-10 s) with hysteresis. Overrun phases are
   short, and a discharged battery draws tens of amps on closing, so a chattering relay wears
   out.
4. Keep the factory fuse (about 80 A reported) and relay rating, or limit the current with a
   DC-DC charger.
5. Engine-running qualifier: RPM above idle, or `0x571` above about 13.5 V.
6. Stop when the board battery is full. Measure its voltage with the ESP32 ADC at the pole.

## Detecting overrun

Overrun (fuel cut-off) is the one state that decides everything.

| Method | Signals | Status |
|---|---|---|
| A. Antrieb-CAN, passive (500 kbit/s) | Motor_1 `0x280`: pedal byte 5 (0.4 %), idle flag byte 0 bit 0, indicated torque byte 1, driver torque request byte 7, clutch switch byte 0 bit 3; RPM bytes 2-3 x 0.25. Motor_2 `0x288` bit 16: brake light switch | In the DBC. Not seen at the radio. Needs a tap on an airbag-relevant bus. |
| B. Komfort-CAN, derived | RPM, clutch, brake (0x35B), speed (0x359), all confirmed 2026-11-29 | **Too weak, tested.** No accelerator or load information. Deceleration alone is **not** proof: uphill with the pedal pressed also slows the car. |
| C. OBD-II PIDs | fuel rate `0x5E`, engine load `0x04` | A T5 from 12/2013 gave almost no data through an ELM327. Active requests on the diagnostic CAN. |
| D. Own sensor | pedal sensor tap, accelerometer | Hardware work on the engine wiring. |

Proposed rule for B (hypothesis, to be validated, **not tested**): speed above 20 km/h, RPM
above idle + 300, clutch released (0x35B d4 bit 3 = 1) and RPM/speed matching a gear ratio
within 5 %, deceleration below -0.3 m/s2, and no accelerator information to the contrary. A
false positive only costs a little fuel and is no safety problem, because the factory
behaviour is "always connected when the engine runs".

Result of rule B on `fahrt_2026-11-29` (clutch engaged, gear ratio matching, RPM above 1000,
speed falling faster than 1 km/h per s; samples within 0.5 s of a marker edge skipped):
precision 0.92, but recall 0.19. The rule rarely fires wrongly but misses four out of five
overrun samples, because in overrun the speed often stays level or rises (downhill: 31 -> 34
km/h in the first phase). Without a pedal or torque signal, level overrun cannot be told from
light cruising. Only gears 1-3 up to 35 km/h were covered.

**Decision basis:** reliable overrun detection needs the Antrieb-CAN (Motor_1 0x280: pedal,
idle flag, torque) through a second listen-only sniffer, or another load source (OBD, pedal
sensor). Rule B is only usable as a cheap approximation that catches downhill braking.

Approach (before 2026-11-29): take the Komfort-CAN drive test first. If it shows speed and RPM
there, check how well the rule B holds. If pedal or idle information is missing and rule B is
too unreliable, tap the Antrieb-CAN with a **second** sniffer (ESP32 + SN65HVD230,
listen-only). Record both buses in the same drive with a `mark_event` at the same moments.
Pedal, idle flag and torque from the Antrieb-CAN are then the ground truth for rule B.

## Protocol for the next session (drive test)

Write down, for every step: time, outside temperature (cluster), odometer, fuel level, voltage
at the 12 V socket (multimeter), coolant gauge, interior temperature (thermometer at head
height). Set a `mark_event` before every action.

| # | Action | Look at | Done |
|---|---|---|---|
| 1-6 | Ignition, voltage, engine start, 2000 rpm, driver door, low beam, reverse, clutch, brake, setpoint, blower | see the signal table | 2026-11-29, stationary |
| 4b | Other doors, bonnet, tailgate, turn signals, hazard lights; lock and unlock with the key; steering wheel buttons (if any); windscreen heater; reverse towards an obstacle | `0x470` d0-d1, `0x531`, `0x381`, `0x5C1`, `0x575` d3, `0x497` | open |
| 7 | Drive at a steady 30, 50 and 80 km/h, with GPS speed as reference | 0x359 | 30 km/h done 2026-11-29; 50/80 km/h and gears 4-5 open |
| 8 | Overrun: in gear, clutch engaged, foot off the accelerator, the car drives the engine and the injection is cut. A passenger holds the space bar in `tools/overrun_marker.py` for exactly these phases; declutching, accelerating or standstill end them. Include braking in gear (still overrun) and declutched rolling (not overrun) as contrasts | which signals separate the held phases from the rest: RPM and speed (gear ratio), clutch bit, brake, `0x571` | 2026-11-29: 4 phases in gears 1-3, no load signal found (see "Detecting overrun") |
| 9 | Fuel level at another level, ideally below 10 l | `0x621` d3 against the cluster, bit 7 | open |

To decide afterwards:

| Result | Next step |
|---|---|
| Speed is on the Komfort-CAN (RPM is, since 2026-11-29) | no second tap is needed for the trip log; overrun still needs one (2026-11-29) |
| Only speed is there | RPM from the Antrieb-CAN, or an alternative |
| Neither | GPS for the trip log; Antrieb-CAN tap only if overrun charging is still wanted |

## How to decode a new signal

1. Start a capture (`start_capture`) and set a `mark_event` right before each action; let the
   action last a few seconds and repeat it at least twice with pauses.
2. For on/off signals, list every bit that toggles between the markers (2-6 changes) and
   discard the IDs above that change on their own (counters, multi-frame payloads,
   temperatures). An action that appears in only one bit at the expected times is the
   candidate.
3. For values, read a reference (cluster, multimeter, GPS) at the marker and search 8- and
   16-bit fields with common VW scales (x1, x0.25, /2 - 50, x0.75 - 48, (raw - 1)/190).
4. Look the ID up in `vw_pq.dbc` (opendbc) and in the BAP CAN ID map first; a matching ID
   **and** DLC gives the bit layout to test. A matching ID with another DLC is another message.
5. Confirm with a second reference point at a different value before calling it confirmed.
6. For held states (overrun), `tools/overrun_marker.py` records press/release edges with the
   host clock, which lines up with the capture `.log` timestamps.
7. Add the result to the tables above.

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
