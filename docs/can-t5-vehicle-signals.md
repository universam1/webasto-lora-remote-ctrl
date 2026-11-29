# VW T5.2 Komfort-CAN: vehicle signals (climate control, trip log, overrun charging)

Status 2026-11-29: stationary test in the car with the engine running (capture
`session_2026-11-29_baseline`, 28 markers, every value checked against a reference by the
user). A short drive followed (capture `fahrt_2026-11-29`, overrun phases marked by the passenger
with `tools/overrun_marker.py` in `fahrt_2026-11-29.overrun.jsonl`). **Speed is on the bus,
an engine load or accelerator signal is not.** The heater frames (0x3E5, 0x5D3, 0x3E3) are
documented in `can-t5-webasto.md`.

All known IDs in one place: `can-t5-id-reference.md`.

## Setup facts

- Our sniffer sits at the radio Quadlock (A9 CAN-H, A10 CAN-L), Komfort-CAN, 100 kbit/s.
- The Android head unit decodes speed, RPM, odometer and fuel through a SimpleSoft CAN box on
  the **same line**; the user taps the box connector. So these values travel on this bus,
  at least in the right vehicle state.
- Our captures so far:

  | State | Captures |
  |---|---|
  | ignition on (`0x575` d0 = `87`), engine off | `baseline_radio_awake`, `roof_panel_actions*`, `tx_test_heat` |
  | ignition off, bus awake | `ign_off_sleep`, `heat_2min`, `vent_manual`, `bit7_tests`, `off_retry`, `panel_vent` |
  | ignition on, engine idling, stationary (2026-11-29) | `session_2026-11-29_baseline` |
  | driving up to about 35 km/h in gears 1–3, 4 marked overrun phases (2026-11-29) | `fahrt_2026-11-29` |

  Before 2026-11-29 the engine never ran and the car never moved. IDs sent only with a running engine or while driving
  are missing for the same reason. **The absence of 0x280, 0x1A0, 0x320 and 0x353 is
  therefore not evidence that the data is not on the bus.**
- The PQ DBC (opendbc `vw_pq.dbc`) is for the Antrieb-CAN and Kombi messages. Almost none of
  our 56 IDs are in it. For the Komfort-CAN we rely on reverse-engineering notes from other
  VW models (Touran, Polo 9N, Passat B6/B7, Audi, e-Up). **Nothing exists for the T5.2.**

## Signals

| Signal | ID | Layout (byte 0 = d0) | Status | Evidence |
|---|---|---|---|---|
| Ignition, engine | 0x575 | d0 `01` key off (2026-11-29; `00` in older captures), `87` ignition on and engine stopped, `07` engine running, `05` briefly while stopping | **confirmed** | 2026-11-29: `87` → `01` at ignition off, `07` with the engine running, `07` → `05` → `01` when the engine was switched off. Also `0x470` d0 `C0` → `40`. |
| Engine speed | 0x35B | d1..d2 u16 LE × 0.25 rpm | **confirmed (user)** | 1547 rpm on CAN against 1548 read by the user, 864 against 863. The crank shows as 0 → 121 → 389 → 1184 rpm overshoot → about 900 rpm idle. Not 0x353 as the Audi notes suggest; 0x353 never appeared. |
| Engine coolant temperature | 0x35B | d3 × 0.75 − 48 °C | **confirmed** | After the night (engine and heater cold) d3 = 82 and 0x3E5 d5 = 82, so both use the same scale, the heater's known × 0.75 − 48 → 13.5 °C. While warming up with the heater running as auxiliary heater, the heater circuit runs ahead of the engine (61.5 °C vs 58.5 °C). The user called the value plausible against the gauge. The older `d3 − 64` matched only by chance (d3 = 73 vs heater 76 in one capture). |
| Clutch pedal | 0x35B | d4 bit 3: 1 released, 0 pressed | **confirmed (user)** | Two presses, about 4 s each, in the dedicated test; also 0 while engaging reverse. |
| Brake pedal | 0x35B, 0x400 | 0x35B d4 bits 0 and 1 (both 1 = pressed); 0x400 d4 bit 7 | **confirmed (user)** | Two presses in the dedicated test, plus while cranking, during the handbrake test and at reverse. 0x35B reacts 0.1–0.4 s before 0x400. The two bits are probably the brake light switch and the brake test switch. |
| Board voltage (starter battery) | 0x571 | d0 × 0.05 + 5 V | **confirmed (user)** | Four multimeter readings at the starter battery poles on 2026-11-29: 12.1 V / CAN 12.2 V (ignition off), 12.4 / 12.25 (ignition on, CAN measures behind the wiring), 14.5 / 14.45 (idle), 12.6 / 12.55 (just after engine off). d1..d4 are `0F 00 08 04` with the ignition on and engine stopped and `00 00 00 00` otherwise; meaning unknown. |
| Outside temperature | 0x527 | d5 / 2 − 50 °C | **confirmed (user)** | d5 = `6D` gives 4.5 °C, the cluster showed 4.5 °C. |
| Odometer | 0x65D | km = ((d3 & 0x0F) << 16) \| (d2 << 8) \| d1 | **confirmed (user)** | `7A 85 F4` = 296 314 km (2026-11-22) and `CF 86 F4` = 296 655 km (2026-11-29), both equal to the cluster. The 16-bit variant from OVMS is wrong for this car. |
| Fuel level | 0x621 | d3 = litres | likely (one point) | d3 = `21` = 33 l, the cluster showed 33 l. Needs a second reading at another level. |
| Driver door | 0x470, 0x381 | 0x470 d1 bit 0; 0x381 d0 bit 0 | **confirmed (user)** | Open from 8.3 s to 12.9 s in the test. The other doors were not tested; the other d1 bits are the candidates. |
| Low beam | 0x470, 0x400 | 0x470 d2 `00` → `50`, d3 `46` → `50`, d5 bits 0 and 3; 0x400 d4 bit 6 | **confirmed (user)** | One on/off cycle. Turn signals were not tested. |
| Reverse gear | 0x470 | d0 bit 5 (`40` → `60`) | **confirmed (user)** | One cycle. |
| Cabin blower on/off | 0x5E1, 0x3E1 | 0x5E1 d0 `80` off, `00` on; 0x3E1 d0 `20` off, `02` on | **confirmed (user)** | Blower steps 0 → 4 → 0, step by step with a marker each. |
| Climatic heat request (hypothesis) | 0x3E1 | d4: `00` blower off, `3E` step 1, `FA` steps 2–4 | observed | Only three values for five steps, so this is not the blower step. It appeared together with the heater starting as an auxiliary heater (see `can-t5-webasto.md`), so it is probably the heat request to the heater. |
| Vehicle speed | 0x359 | (d1..d2 u16 LE − 1) / 190 km/h; d2 = `FF` is invalid (seen for about 1 s after the start of the drive, `A8 AB FF …`) | **likely** (signal confirmed, scale not) | 31–34 km/h on CAN in the first overrun phase, the user read about 30 km/h. That reading cannot tell /190 from /200 (5 %); needs a steady GPS reference at 50 or 80 km/h. Same formula as 0x351 in the Touran/Audi notes, but on ID 0x359; 0x351 and 0x320 never appeared. 0x359 is constant while stationary, which is why it was not noticed before. |
| Gear (derived) | 0x35B / 0x359 | rpm / (km/h): about 138 in 1st, 72 in 2nd, 42.7 in 3rd | measured | Constant within ±2 % while the clutch is engaged. Gears 4 and 5 were not driven. |
| Engine load, torque, accelerator, injection | none found | – | **not on the bus** | Bytes compared between the marked overrun phases and driving with the clutch engaged above 8 km/h: no byte separates them better than 51 % (the best ones are outside temperature, coolant, speed and counters). VW sends these in Motor_1 (0x280) on the Antrieb-CAN; the gateway forwards only RPM, coolant, clutch and brake (0x35B). |
| Handbrake | none found | – | **not on the bus** | Released and pulled twice; no bit followed it. The warning lamp is probably wired directly. |
| Temperature setpoint (Climatic) | none found | – | **not on the bus** | 18 → 22 → 18 °C in 0.5 °C steps; nothing followed it. |
| Blower step | none found | – | **not on the bus** | Only on/off and the three 0x3E1 d4 values, see above. |
| Interior temperature | none found | – | **not on the bus (likely)** | The Climatronic evaluates its sensor locally (diagnostic measuring block only). The e-Up formula for `0x3E3` does not apply (`0x3E3` d2 is 0 here). |
| Overrun (coasting) | none | – | not on this bus | See "Overrun". |
| Second battery (voltage, current) | none | – | **not on the bus** | 0x570, 0x578 and 0x392 never appeared, not even with the engine running and the relay closed. |

Other IDs identified in our data:

| ID | Meaning |
|---|---|
| 0x65F | VIN, ASCII `WV1ZZZ7HZD…`, three frames in rotation |
| 0x400, 0x40C, 0x427, 0x438, 0x43A | OSEK network management (ID = 0x400 + node number); this is the sleep/wake coordination |
| 0x62C, 0x63B, 0x66F, 0x6D2, 0x6DA | cyclic index/identification tables, unchanged for hours |
| 0x62B, 0x62D | byte 4 counts +1 per minute while the ignition is on |
| 0x62C, 0x63B, 0x66C, 0x66F, 0x67D, 0x6C7, 0x6D2, 0x6DA | multi-frame payloads (first byte `80`/`C0`/`3x`), repeat the same 7–17 variants about every 10 s; they hide no control input from the tests above |
| 0x3E1 d2, 0x58C d4 | flip between `14` and `15` (20/21); fast while the heater runs as auxiliary heater, otherwise every few seconds; meaning unknown |

## Design decisions that follow

- **Interior temperature:** use our own sensor on the ESP32 (DS18B20, SHT3x or BME280),
  mounted away from the sun and the heater outlet.
- **Charging decision:** measure the board battery voltage with the ESP32 ADC at the pole
  (not at a distribution point). The CAN voltage has only 0.05 V resolution and comes from the
  starter battery side only.
- **Engine running:** 0x575 d0 = `07` or RPM from 0x35B, both without the Antrieb-CAN.
- **Overrun:** RPM, clutch and brake are on the Komfort-CAN (0x35B), speed still needs the
  drive. The accelerator pedal is not. The engine messages (Motor_1 `0x280`: pedal, idle flag, driver torque) live on
  the Antrieb-CAN (500 kbit/s). There is no fuel-cut flag in the DBC; coasting has to be
  derived (pedal 0 %, idle flag set, RPM above idle, speed above 0). If speed and RPM show up
  on the Komfort-CAN during the drive test, "speed > 0, RPM above idle and no accelerator
  input" may be derived without the Antrieb-CAN. A T5.2 probably has no recuperation
  signalling; this is not proven.
- **Trip log:** speed and odometer from the Komfort-CAN if the test finds them. Otherwise
  GPS.
- Tapping the Antrieb-CAN is the last resort: 500 kbit/s, airbag-relevant, and a bad tap can
  disturb the bus. Forum hint (unverified): cluster connector T32a pins 19/20, Komfort 8/9,
  Infotainment 15/16.

## Board battery charging in overrun (user's plan)

Measured on 2026-11-29 (engine idling, see capture markers):
- The board battery is **LiFePO4**. Rest voltage 13.2–13.3 V, the starter battery 12.1–12.6 V.
- The separation relay clicks at engine start and closes. About **50 A** then flow into the
  board battery (clamp meter), at 14.5 V on the starter battery and 13.5 V on the board
  battery. 1 V at 50 A is about 20 mΩ between the batteries, roughly half of it in contacts,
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
3. **Minimum on-time and off-time** (for example 5–10 s) with hysteresis. Overrun phases are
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
| A. Antrieb-CAN, passive (500 kbit/s) | Motor_1 `0x280`: pedal byte 5 (0.4 %), idle flag byte 0 bit 0, indicated torque byte 1, driver torque request byte 7, clutch switch byte 0 bit 3; RPM bytes 2–3 × 0.25. Motor_2 `0x288` bit 16: brake light switch | In the DBC. Not seen at the radio. Needs a tap on an airbag-relevant bus. |
| B. Komfort-CAN, derived | RPM, clutch, brake (0x35B), speed (0x359), all confirmed 2026-11-29 | **Too weak, tested.** No accelerator or load information. Deceleration alone is **not** proof: uphill with the pedal pressed also slows the car. |
| C. OBD-II PIDs | fuel rate `0x5E`, engine load `0x04` | A T5 from 12/2013 gave almost no data through an ELM327. Active requests on the diagnostic CAN. |
| D. Own sensor | pedal sensor tap, accelerometer | Hardware work on the engine wiring. |

Proposed rule for B (hypothesis, to be validated, **not tested**):
speed above 20 km/h, RPM above idle + 300, clutch released (0x35B d4 bit 3 = 1) and
RPM/speed matching a gear ratio within 5 %, deceleration below −0.3 m/s², and no accelerator information to the
contrary. A false positive only costs a little fuel and is no safety problem, because the
factory behaviour is "always connected when the engine runs".

Result of rule B on `fahrt_2026-11-29` (clutch engaged, gear ratio matching, RPM above
1000, speed falling faster than 1 km/h per s; samples within 0.5 s of a marker edge skipped):
precision 0.92, but recall 0.19. The rule rarely fires wrongly but misses four out of five
overrun samples, because in overrun the speed often stays level or rises (downhill: 31 → 34
km/h in the first phase). Without a pedal or torque signal, level overrun cannot be told
from light cruising. Only gears 1–3 up to 35 km/h were covered.

**Decision basis:** reliable overrun detection needs the Antrieb-CAN (Motor_1 0x280: pedal,
idle flag, torque) through a second listen-only sniffer, or another load source (OBD, pedal
sensor). Rule B is only usable as a cheap approximation that catches downhill braking.

Approach (before 2026-11-29): take the Komfort-CAN drive test first. If it shows speed and RPM there, check how
well the rule B holds. If pedal or idle information is missing and rule B is too unreliable,
tap the Antrieb-CAN with a **second** sniffer (ESP32 + SN65HVD230, listen-only). Record both
buses in the same drive with a `mark_event` at the same moments. Pedal, idle flag and
torque from the Antrieb-CAN are then the ground truth for rule B.

## Protocol for the next session (drive test)

Write down, for every step: time, outside temperature (cluster), odometer, fuel level,
voltage at the 12 V socket (multimeter), coolant gauge, interior temperature (thermometer at
head height). Set a `mark_event` before every action.

| # | Action | Look at | Done |
|---|---|---|---|
| 1–6 | Ignition, voltage, engine start, 2000 rpm, driver door, low beam, reverse, clutch, brake, setpoint, blower | see the signal table | 2026-11-29, stationary |
| 4b | Other doors, bonnet, tailgate, turn signals, hazard lights | `0x470` d1, d0, d2, d3 | open |
| 7 | Drive at a steady 30, 50 and 80 km/h, with GPS speed as reference | 0x359 | 30 km/h done 2026-11-29; 50/80 km/h and gears 4–5 open |
| 8 | Overrun: in gear, clutch engaged, foot off the accelerator, the car drives the engine and the injection is cut. A passenger holds the space bar in `tools/overrun_marker.py` for exactly these phases; declutching, accelerating or standstill end them. Include braking in gear (still overrun) and declutched rolling (not overrun) as contrasts | which signals separate the held phases from the rest: RPM and speed (gear ratio), clutch bit, brake, `0x571` | 2026-11-29: 4 phases in gears 1–3, no load signal found (see "Detecting overrun") |
| 9 | Fuel level at another level | `0x621` d3 against the cluster | open |

To decide afterwards:

| Result | Next step |
|---|---|
| Speed is on the Komfort-CAN (RPM is, since 2026-11-29) | no second tap is needed for the trip log; overrun still needs one (2026-11-29) |
| Only speed is there | RPM from the Antrieb-CAN, or an alternative |
| Neither | GPS for the trip log; Antrieb-CAN tap only if overrun charging is still wanted |

## Sources

- https://forum.macchina.cc/t/some-vw-can-stuff-to-help-out-people-with-mk5-and-some-mk6-type-platform-vehicles/660
- https://docs.openvehicles.com/en/latest/components/vehicle_vweup/docs/index_t26.html
- https://www.hackster.io/databus100/digital-speedometer-to-car-s-instrument-cluster-via-can-bus-66e273
- https://raw.githubusercontent.com/commaai/opendbc/master/opendbc/dbc/vw_pq.dbc
- https://tx-board.de/threads/can-bus-im-volkswagen.20100
- https://wiki.pq35.de/General_Info/Can_Bus
