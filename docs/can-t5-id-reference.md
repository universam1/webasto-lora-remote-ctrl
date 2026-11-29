# VW T5.2 Komfort-CAN: ID reference

One entry per CAN ID seen at our tap point, with everything known about it. This file is the
reference for further decoding. The evidence behind each entry is in
`can-t5-webasto.md` (heater: 0x3E5, 0x5D3, 0x3E3) and `can-t5-vehicle-signals.md` (vehicle
signals). Update this file whenever an ID is decoded or a meaning is ruled out.

Status: 2026-11-29.

## Conventions

- **Bus:** Komfort/Infotainment-CAN, 100 kbit/s, 11-bit IDs, tapped at the radio Quadlock
  (A9 CAN-H, A10 CAN-L, GND, no terminator). Low-speed fault-tolerant CAN: asleep, CAN-L sits
  high (5–12 V) and CAN-H at 0 V; that is normal.
- **Byte numbering:** d0 is the first data byte (0-based). The VW forum numbers from 1, so
  their "Byte 1" is our d0.
- **u16 LE:** `d1..d2` means `d1 + 256·d2`.
- **Bit numbering:** bit 0 = LSB (`0x01`), bit 7 = MSB (`0x80`).
- **Confidence:**
  - **confirmed**: compared against a reference (cluster, multimeter, user action) at least twice, or once with an exact match and a plausible trend.
  - **one point**: one matching reference reading.
  - **observed**: follows an action, meaning inferred.
  - **unknown**: only period and DLC are known.
- **Period and presence:** measured on 2026-11-29 in three states. "ign off" means ignition
  off with the bus awake (it sleeps about 20 s after the last activity).
  - `session_2026-11-29_baseline`: ignition on, engine idling, stationary.
  - `fahrt_2026-11-29`: driving.
  - `vent_tests_2026-11-29`: ignition off, bus awake.
- **Firmware:** decoders live in `lib/webasto_core/can_frames.cpp`. "fw" in the tables means
  the receiver decodes the signal.

## Decoded IDs

| ID | DLC | Period | Present | Content | Confidence | fw |
|---|---|---|---|---|---|---|
| 0x359 | 8 | 100 ms | always (bus awake) | **Vehicle speed** km/h = (d1..d2 u16 LE − 1) / 190. d2 = `FF` is invalid (seen about 1 s at the start of a drive). Constant while stationary. | signal confirmed, scale one point (≈30 km/h; /190 vs /200 not settled) | yes |
| 0x35B | 8 | 100 ms | always | **Engine:** d1..d2 u16 LE × 0.25 = rpm. d3 × 0.75 − 48 = coolant °C (same scale as 0x3E5 d5). d4 bit 3 = clutch (1 released, 0 pressed). d4 bits 0 and 1 = brake pedal (both 1 when pressed; probably brake light and brake test switch). d4 also had `20..2B` during cranking. d7 bit 7 went to 1 after about 5 min idle, meaning unknown. | rpm, clutch, brake confirmed; coolant confirmed | yes |
| 0x3E1 | 8 | 100 ms | always | **Climatic.** d0 `20` blower off, `02` blower on (ign on); `C0`/`E0` at wake-ups with ign off. d4 `00` off, `3E` blower step 1, `FA` step 2–4; with the engine running this coincided with the heater starting as Zuheizer, so d4 is probably the heat request, not the blower step. d2 flips `13/14/15` (fast while the Zuheizer runs), same as 0x58C d4; meaning unknown. | observed | no |
| 0x3E3 | 8 | 800 ms (ign on) | always | **Heater echo:** d4 `01` while the heater is active, `00` otherwise; 40–120 ms after 0x3E5. Not the interior temperature (e-Up formula does not apply). | observed | no |
| 0x3E5 | 8 | 200 ms | always | **Heater status** (Webasto). d0 radio/start bits (always `00` in normal operation). d1: b0 vehicle blower, b1 control LED, b2 combustion, b3 water pump, b4–6 error code, b7 error stored. d2..d3 u16 LE: low 14 bits fuel ml, b14 parking heater, b15 Kl.30 lost. d4 heating power raw (`F1` full load). d5 × 0.75 − 48 = coolant °C. d6 b0 dosing pump, b1 water warm. d7 b0 ventilation active. Zuheizer run (engine on): d0 `00`, d1 `0C` (combustion + pump), LED clear. **The roof unit follows the LED bit (d1 b1) to decide its own state** (test F). Full layout in `can-t5-webasto.md`. | confirmed | yes |
| 0x400 | 8 | 233 ms | always | OSEK network management (0x400 + node number). d4 bit 7 = brake pedal (0.1–0.4 s later than 0x35B), d4 bit 6 = low beam. | brake confirmed, low beam one point | no (0x35B used) |
| 0x40C, 0x427, 0x438, 0x43A | 8 | 233 ms | always | OSEK network management of other nodes. 0x438 is often the first frame when another ECU wakes the bus; 0x427 when the heater wakes it during run-on. | observed | no |
| 0x470 | 8 | 50 ms | always | **Body / cluster (BSG_Kombi).** d0 bit 5 = reverse gear (`40` → `60`); d0 `C0` → `40` at ignition off. d1 bit 0 = driver door open (other d1 bits: other doors, untested). d2 `00`/`50` = low beam off/on, d3 `46` → `50` and d5 bits 0 and 3 change with it. Handbrake: **not** in here. | door, reverse, low beam one point each | yes |
| 0x527 | 8 | 200 ms | always | **Outside temperature** °C = d5 / 2 − 50. d6 drifts with it. | confirmed | yes |
| 0x571 | 6 | 500 ms | always | **Starter battery voltage** V = d0 × 0.05 + 5 (measured behind the wiring, up to 0.15 V below the poles). d1..d4 `0F 00 08 04` with ign on and engine stopped, `00 00 00 00` otherwise; meaning unknown. The board battery is not on this bus. | confirmed (4 multimeter points) | yes |
| 0x575 | 4 | 200 ms | always | **Ignition / engine:** d0 `00` or `01` key off (`01` with the key in), `87` ignition on and engine stopped, `07` engine running, `05` briefly while stopping. Ignition on = bit 1. | confirmed | yes |
| 0x5D3 | 2 | 500 ms | always | **Roof unit heater mode** (7E7906453C). d0: `00` off, `02` heat, `04` ventilate, plus bit 7 = **fault stored in the roof unit** (`80/82/84`; cleared with VCDS, set again by a foreign ventilate command), which commands must mirror. d1 always `00`. A frame wakes a sleeping bus. Commands are adopted only as far as the heater's LED (0x3E5) agrees: heat and off work, ventilate never (also not with radio-remote codings). | confirmed | yes (TX) |
| 0x5E1 | 7 | 200 ms | always | **Cabin blower:** d0 `80` off, `00` on, only valid with the ignition on (with ign off d0 is often `00` regardless). | confirmed | yes |
| 0x621 | 8 | 100 ms | ign on only | **Fuel level** litres = d3. d0 bit 5 toggles; d5..d6 drift like temperatures (d6 equals 0x635 d2). | one point (33 l) | yes |
| 0x635 | 3 | 200 ms | always | d2 equals 0x621 d6, drifts slowly; probably a temperature. | observed | no |
| 0x65D | 8 | 1 s | always | **Odometer** km = ((d3 & 0x0F) << 16) \| (d2 << 8) \| d1. d6..d7 count. | confirmed (296 314, 296 655 km) | yes |
| 0x65F | 8 | 200 ms | ign on | **VIN** in ASCII (`WV1ZZZ7HZD…`), three frames in rotation, d0 = index 00/01/02. | confirmed | no |
| 0x665 | 7 | 1 s | always | d0 `00` → `80` at every wake-up, `80` throughout with ign on. | observed | no |

## IDs not decoded yet

Period and presence as measured on 2026-11-29. "–" in a column means the ID did not appear in
that state. Notes are observations, not meanings.

| ID | DLC | Period | ign on | drive | ign off | Notes |
|---|---|---|---|---|---|---|
| 0x151 | 4 | 100 ms | yes | yes | yes | d2/d3 high nibble counts (16 values): alive counter |
| 0x2C1 | 6 | 100 ms | yes | yes | yes | static so far |
| 0x367 | 8 | 200 ms | yes | yes | yes | static so far |
| 0x369 | 8 | 100 ms | yes | yes | yes | d2..d5 change while driving (`22/33/00`), not a load signal |
| 0x381 | 6 | 100 ms | yes | yes | yes | d0 bit 0 = driver door (duplicate of 0x470 d1 bit 0) |
| 0x397 | 8 | 100 ms | yes | yes | yes | static so far |
| 0x3B5 | 6 | 100 ms | yes | yes | yes | static so far |
| 0x3C3 | 8 | 100 ms | yes | yes | yes | d5/d7 nibble counter; d1 varies while driving (`00`, `80`–`9A`), not overrun |
| 0x457 | 3 | 100 ms | yes | yes | yes | static so far |
| 0x497 | 8 | 100 ms | yes | yes | – | d2 `00` → `A0/A2/82` and d7 `20` → `24` around engaging reverse |
| 0x4B9 | 6 | 100 ms | yes | yes | yes | static so far |
| 0x4BD | 6 | 100 ms | yes | yes | yes | static so far |
| 0x531 | 4 | 50 ms | yes | yes | yes | d2/d3 high nibble counter; d1 bit 6 toggled once |
| 0x550 | 8 | 200 ms | yes | yes | – | static so far |
| 0x555 | 8 | 100 ms | yes | yes | yes | d1 rises slowly with time (temperature?), d7 counts up slowly, d3/d4 small changes |
| 0x58C | 8 | 100 ms | yes | yes | – | d4 mirrors 0x3E1 d2 (`13/14/15`) |
| 0x591 | 8 | 200 ms | yes | yes | yes | static so far |
| 0x5B5 | 8 | 200 ms | yes | yes | yes | d0/d1 alternate in pairs (`08/07`, `0E/01`, `02/0D`) |
| 0x5BF | 4 | sporadic | yes | – | – | seen briefly |
| 0x5C1 | 4 | sporadic | yes | – | – | seen briefly |
| 0x5D1 | 2 | 200 ms | yes | yes | yes | static so far (`10 00`) |
| 0x5F5 | 8 | 500 ms | yes | yes | yes | static so far |
| 0x60E | 2 | 1 s | yes | yes | – | static so far |
| 0x629 | 8 | 1 s | yes | yes | – | d2 bits 1/3 toggle |
| 0x62B | 8 | 1 s | yes | yes | – | d0 counts up about 1–2 per 6 s; d4 +1 per minute with ign on |
| 0x62D | 8 | 1 s | yes | yes | – | d4 +1 per minute with ign on |
| 0x64F | 8 | 500 ms | yes | yes | yes | static so far |
| 0x651 | 8 | 100 ms | yes | yes | yes | static so far |
| 0x653 | 4 | 500 ms | yes | yes | yes | static so far |
| 0x655 | 8 | 500 ms | yes | yes | yes | static so far |
| 0x658 | 8 | 100 ms | yes | yes | yes | static so far |
| 0x661 | 8 | 620 ms | yes | yes | short | static so far |
| 0x67A | 4 | 620 ms | sporadic | yes | – | |
| 0x680 | 3–8 | sporadic | rare | – | rare | |
| 0x6CA | 3–4 | sporadic | rare | rare | – | d1/d2 changed once around reverse |
| 0x6CB | 2 | 100 ms | short | – | – | seen briefly |

**Multi-frame payloads** (variable DLC, first byte `80`/`C0` start or `3x`/`4x`/`9x` follow-up,
probably radio/cluster/navigation transport, BAP-like): 0x62C, 0x63B, 0x66C, 0x66F, 0x67C,
0x67D, 0x6C7, 0x6D2, 0x6DA. They repeat the same 7–17 variants about every 10 s and carried
none of the control inputs tested (handbrake, setpoint, blower step). Decoding them needs
reassembly of the multi-frame messages first.

## Signals looked for and not on this bus

| Signal | Test | Result |
|---|---|---|
| Handbrake | released/pulled twice (2026-11-29) | no bit followed; warning lamp probably wired directly |
| Climatic temperature setpoint | 18 → 22 → 18 °C in 0.5 °C steps | nothing followed |
| Blower step 0–4 | stepwise with a marker each | only off / step 1 / step ≥ 2 (0x3E1 d4) |
| Interior temperature | captures since 2026-11-22 | not found; the Climatronic keeps it local |
| Accelerator, engine load, torque, injection | overrun phases vs driving with the clutch engaged | no byte separates them; on the Antrieb-CAN (Motor_1 0x280) |
| Board battery voltage/current, relay state | engine running, relay closed, 50 A | 0x570, 0x578, 0x392 never appear |
| Speed in 0x351 / 0x320, rpm in 0x353 (other VW models) | drive | these IDs never appear; speed is 0x359, rpm 0x35B |

## How to decode a new signal

1. Start a capture (`start_capture`) and set a `mark_event` right before each action; let
   the action last a few seconds and repeat it at least twice with pauses.
2. For on/off signals, list every bit that toggles between the markers (2–6 changes) and
   discard the IDs above that change on their own (counters, multi-frame payloads,
   temperatures). An action that appears in only one bit at the expected times is the
   candidate.
3. For values, read a reference (cluster, multimeter, GPS) at the marker and search 8- and
   16-bit fields with common VW scales (×1, ×0.25, /2 − 50, ×0.75 − 48, (raw − 1)/190).
4. Confirm with a second reference point at a different value before calling it confirmed.
5. For held states (overrun), `tools/overrun_marker.py` records press/release edges with the
   host clock, which lines up with the capture `.log` timestamps.
6. Add the result here and in the signal table of `can-t5-vehicle-signals.md`.
