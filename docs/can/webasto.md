# VW T5.2 Webasto WWZH on CAN

Vehicle: VW T5.2, built 2013, factory water heater (WWZH, Webasto Thermo Top), roof control unit 7E7906453C (heat, ventilate, timer). VCDS reports address 6E as Dachdisplay 7E5 919 037 G.

Heat on and off work over CAN. Ventilate-on never works over CAN, with any 0x5D3 variant, any spoofed 0x3E5 and any VCDS coding tried (tests A to G below). Ventilation is only possible over W-Bus or from the roof panel. The receiver rejects a ventilate request (`CmdResult::Unsupported`).

## Quick reference

| Purpose | ID | Payload | Notes |
|---|---|---|---|
| Heat on | 0x5D3 | `02 00` / `82 00` | Bit 7 as the roof unit currently sends it. Repeat every 500 ms until the roof unit echoes it, at most 10 frames. |
| Ventilate on | 0x5D3 | `04 00` / `84 00` | Never adopted. The heater ventilates only while our frame is on the bus. |
| Off | 0x5D3 | `00 00` / `80 00` | As heat on. |
| Heater status | 0x3E5 | 8 bytes | Every 200 ms while the bus is awake. |
| Heater active echo | 0x3E3 | byte 4 `01` / `00` | 40-120 ms after 0x3E5. |

All other known IDs: [komfort.md](komfort.md).

## Tap point and bus electricals

- Radio Quadlock A9 = CAN-H, A10 = CAN-L, plus GND. Pinout reference: http://www.passatplus.de/umbauteile/stecker/stecker4.htm.
- Alternative tap points: A-pillar connector station (blue 10-pin, pins 4/5) or the KI to BCM line.
- Heater connector T6au: pin 1 W-Bus, pin 2 CAN-H (orange/green), pin 3 CAN-L (orange/brown). Source: https://tx-board.de/threads/can-bus-zuheizer.55297/.
- The bus runs at 100 kbit/s. T5.1 heaters use "CAN 1.6", T5.2 "CAN 2.0".
- The bus is low-speed fault-tolerant CAN (ISO 11898-3). Asleep, CAN-L sits at 5-12 V and CAN-H at 0 V (conventions in [komfort.md](komfort.md)). High-speed CAN would idle both lines at about 2.5 V.
- No terminating resistor. Every FT-CAN node terminates CAN-H and CAN-L to its own RTH/RTL pins (about 100 Ohm over all nodes), and a 120 Ohm across the lines loads the bus. The WCMCU-230 module carries such a resistor (R2, `docs/hw/wcmcu-230-schematic.png`). R2 is removed on the receiver's module.
- Pins. Receiver (TTGO LoRa32): CTX GPIO32, CRX GPIO33, Rs GPIO25 (`include/project_config.h`, `platformio.ini`). Sniffer (LOLIN ESP32-S2 mini): CTX GPIO11, CRX GPIO9, Rs unwired.

## Hardware that works

- SN65HVD230 module (3.3 V). On the sniffer the module ties Rs to GND. On the receiver Rs is on GPIO25: HIGH is standby while listening (370 uA instead of 10 mA), LOW only while sending.
- The SN65HVD230 is a high-speed transceiver on a fault-tolerant bus and still reads it reliably: 0 missed frames and 1-2 bus errors over hours. It evaluates only CAN-H minus CAN-L, and FT-CAN drives dominant with CAN-H high and CAN-L low, so dominant bits decode as a positive difference. It lacks the single-wire fallback of a TJA1055 and the FT wake-up handling. Transmitting works (wake frames, heater commands), with dominant levels in the high-speed range.
- The transceiver TX pin must be recessive (HIGH) from power-up. The firmware drives CTX HIGH first in `HeaterCan::begin()`. A pull-up of about 10 kOhm from CTX to 3.3 V keeps a reset from disturbing the bus.
- Sniffer board: LOLIN ESP32-S2 mini with native USB CDC (`/dev/ttyACM*`, udev symlink `/dev/ttyCANSNIFF`).
  - The S2 sends only while the host asserts DTR. `mcp-can-capture` does this automatically for the Espressif VID 0x303A.
  - A laptop suspend and resume (S3) re-enumerates the S2, so the port changes (ACM0 to ACM1). The udev symlink follows. A running capture is lost.
- An ESP32 DevKit with a CP2102 garbles output at 1 Mbaud. 921600 works. The S2 has no such limit.

## Bus behaviour

| State | Frames/s | IDs |
|---|---|---|
| Ignition on, at the radio | about 330 | 56 |
| Ignition off, just after locking | about 147 | 45 |
| Asleep | 0 | 0 |

- The bus falls asleep about 20 s after a mode change. A wake-up without a mode change (a 0x5D3 equal to the current value, the heater's own wake-ups) keeps it awake only about 5.3 s.
- The heater does not keep the bus awake. It keeps running while the bus sleeps: in the 2 min test, fuel went from 0 to 10 ml with a silent bus. During run-on the heater wakes the bus by itself for about 5 s at a time, and the first frame is then 0x427.
- After a stop the last 0x3E5 reads run-on and the bus then sleeps. Nothing polls an idle heater, so the receiver counts a run-on phase that is older than 5 minutes (`kRunOnAssumedMs`) as assumed off. Other phases stay assumed for 35 minutes.
- A single 0x5D3 frame wakes the bus. Gateway and control units start sending within about 3 ms, and no separate network-management frame is needed. Sending into a sleeping bus is fine: the frame is ACKed.
- J533 forwards traffic in both directions between the radio bus and the heater: the heater's 0x3E5 reaches the radio and our 0x5D3 reaches the heater.
- Opening the car (door or remote) wakes the bus. A panel press on a sleeping bus starts with another ECU (first frame 0x438), not with 0x5D3.
- Every wake-up shows 0x665 byte 0 going `00` to `80` and 0x3E1 going from `C0 ...` to `E0 ... FA ...`. With the ignition on, 0x665 is `80` and 0x3E1 `20 ...` throughout. Details in [komfort.md](komfort.md).
- Sleep and wake policy of the receiver: [power.md](../power.md).

## 0x3E5, heater status

The layout comes from T5.1 reports (https://tx-board.de/threads/frame-fuer-standheizung.36723/). On this T5.2, bytes 1 to 7 are confirmed by observation.

| Byte (0-based) | Content |
|---|---|
| 0 | Radio and start bits, see below. |
| 1 | b0 vehicle blower, b1 control LED (heater requested), b2 combustion, b3 water pump request, b4-6 error (0 none, 1 battery low, 2 low fuel, 3 defective, 4 crash, 5 other, 6 overheat), b7 error stored |
| 2-3 | u16 LE: low 14 bits = fuel used in ml, b14 parking heater (always 1), b15 Kl.30 lost |
| 4 | Heating power, raw (0x44 at ignition, 0xF1 = 241 full load, 0x51/0x5A partial) |
| 5 | Coolant temperature = -48 + 0.75 x raw in degC, 0xFF error |
| 6 | b0 fuel pump (dosing pump during priming), b1 water warmed up |
| 7 | b0 ventilation active |

Byte 0 has never been seen non-zero at the radio. The forum numbers bytes from 1, so its "Byte 1" is our byte 0. The VW signal names come from the mStHeizung_1 list (Golf V):

| Bit | Signal | Meaning |
|---|---|---|
| 0 | SH1_Funk_ein | radio command on (heat or vent) received |
| 1 | SH1_Funk_aus | radio command off received |
| 2 | SH1_FunkSH_Ein | radio command "heat on" |
| 3 | SH1_FunkStLftg | radio command "ventilate on" |
| 4 | SH1_Clima_aus | A/C off |
| 5 | SH1_SH_Modus | parking-heater mode |
| 6 | SH1_Prog_Modus | programming |
| 7 | SH1_Wake_Up_Komfort | wake Komfort-CAN |

The forum describes bits 0-3 as an impulse of 5 frames. Their timing and the combination of b0 with b2/b3 are undocumented. The bits are most likely heater-side reports of starts that came over W-Bus. Spoofing 0x3E5 is useless: 5x `3E5 89 00 00 40 00 92 02 00` at 100 ms woke the bus and had no effect (`off_retry`, marker `tx_3e5_wake_vent`).

Typical payloads:

| State | Payload |
|---|---|
| Off, idle (9 degC) | `00 00 00 40 00 4C 00 00` |
| Start, priming | `00 02 00 40 00 4C 01 00` |
| Heating, full load | `00 0A 0B 40 F1 65 02 00` |
| Run-on after off (water pump) | `00 08 0A 40 00 7C 02 00` |
| Ventilating | `00 09 08 40 00 70 02 01` |

The fuel counter starts at 0 for each heater run and is not reset by switching off. The run-on payload above still shows `0A` = 10 ml.

Zuheizer (auxiliary heater): with the engine running and the cabin blower on, the heater starts by itself. 0x3E5 byte 0 stays `00`, byte 1 is `0C` (combustion and water pump, LED clear) and 0x5D3 stays `80 00`. Byte 1 bit 2 with byte 0 `00` is therefore a heater run that our commands did not start and is not a remote start. The receiver decodes it with `isAuxHeaterRun()`. Details of this mode: [komfort.md](komfort.md).

## 0x5D3, requested mode

DLC 2, cyclic every 500 ms. The sender is probably the roof unit, possibly relayed by J533. Byte 0 is the mode: `00` off, `02` heat, `04` ventilate, plus bit 7. Byte 1 is always `00`. The run time is not in this frame.

Two capture runs at the radio (`roof_panel_actions`, `roof_panel_actions_2`) covered heat on/off and ventilate on/off, 8 of 8 transitions. Each time 0x5D3 changed 13-180 ms before 0x3E5 reacted, and no other ID changed.

Bit 7 (`0x80`) means a fault is stored in the roof unit (6E). Clearing the "unplausibles Signal" entry with VCDS switched 0x5D3 from `80 00` to `00 00` within one frame (capture `vcds_6e_2026-11-29`). A foreign `04` command sets the bit again 1.1 s after the first frame (test G), because the roof unit logs it as an implausible signal. A foreign `02`/`00` that it adopts does not set the bit.

Only commands whose bit 7 matches the roof unit's current value are adopted. In `vent_manual`, 3x `04 00` while the roof unit sent `80` showed ventilation in 0x3E5 from 0.57 to 1.37 s, then the roof unit's `80` won. The roof unit keeps the bit across a heat start from the panel (`80` to `82`).

### Sending

Repeat `5D3 <mode | bit 7> 00` every 500 ms until the roof unit sends the same value, then stop.
- After adoption the roof unit keeps sending the new mode, so no keep-alive is needed.
- A single frame is not enough: the heater reacts for about 0.4 s, then the roof unit's next frame overrides it (`bit7_tests`, `tx_heat_bit7_once`).
- The roof unit echoed an adopted command on the 2nd to 4th frame.

| Capture, marker | Command | Result |
|---|---|---|
| `bit7_tests`, `tx_heat_bit7_10x` | 10x `82 00` | adopted 3rd frame, heater on |
| `bit7_tests`, `tx_off_bit7_10x` | 10x `80 00` during full load | never, roof unit stayed `82` |
| `off_retry` (start, 72 s later) | 10x `80 00` | adopted 4th frame, off |
| `vent_manual`, `tx_off_bit7` | 3x `80 00` | adopted 2nd frame, off |
| `panel_vent`, `tx_vent_off_80` | 10x `80 00` | adopted 3rd frame, ventilation off |
| `off_retry`, `tx_vent_bit7_10x` | 10x `84 00`, 500 ms, run-on | never, ventilation 0.2-0.4 s per frame |
| `off_retry`, `tx_vent_bit7_200ms` | 25x `84 00`, 200 ms, after run-on | never, ventilation toggles every 200 ms |
| `tx_test_heat_direct` | ignition on, heat on, 3 frames | heater starts, `02 00` sticks from the 3rd frame |
| `tx_test_heat_off_direct` | ignition on, off | LED off after the 1st frame, normal run-on |
| `ign_off_sleep` | ignition off, bus asleep 45 s, heat on | bus wakes in 3 ms, 1st frame sticks, heater starts after 0.57 s |
| `ign_off_sleep` | bus asleep 43 s, off | heater off after about 1 s of back and forth with the roof unit |

Bus errors stayed at 1-2 in all tests and no frames were missed.

### The roof unit follows the control LED

The roof unit takes its state from the control LED bit in 0x3E5 (byte 1 b1), not from the mode in 0x5D3. Heat reports `0A`/`0B` (LED on) and the roof unit adopts `82`. Ventilation reports `09` with byte 7 `01` and LED off, so the roof unit sees a ventilating heater as off and pulls it back with `80`. The heater itself obeys 0x5D3 at once. No combination of 0x5D3 and 0x3E5 reports "ventilating" to the roof unit (test F). Every roof-unit change of 0x5D3 in all captures agrees: each adoption of `82` came with the LED on, each adoption of `80` with the LED off.

Ventilation started on the panel (`panel_vent`, bus woken by 0x438): the roof unit sends `80`, then `84` 0.5 s later. 0x3E5 shows ventilation 0.17 s after that, with byte 0 still `00`. The panel shows 120 min.

### Ventilate tests

Roof unit in the `80` state, ignition off, engine warm. Capture `vent_tests_2026-11-29` for A to E, `vent_led_spoof_2026-11-29` for F, `vcds_6e_2026-11-29` for the coded tests.

| Test | Coding | Sent | Result |
|---|---|---|---|
| A | none | 10x `5D3 84 00`, 500 ms | Not adopted. Heater ventilates about 0.3 s per frame, then the panel's `80` wins. |
| B | none | wake `5D3 80 00`, then 5x `3E5 89 01 00 40 00 76 00 01` | No effect. |
| C | none | 10x `5D3 84 00`; once the heater confirmed ventilation, 5x `3E5 89 09 00 40 00 75 00 01` between its own frames | Not adopted, same as A. |
| D | none | panel menu set to "Lüften", then `5D3 82 00` | Adopted after 3 frames, but the heater heats. `82` means heat whatever the panel mode. |
| E | none | `82 00`, 3 s later 10x `84 00` | Panel switched itself off 0.8 s after the first `84` and overrode every further `84` with `80`. |
| F | none | one `5D3 84 00`, then 3x spoofed `3E5 00 0B 00 40 00 6D 00 01` at 100 ms | Panel went to `82` and the heater heated. Confirms the LED rule. |
| G | 6E `000203` | 10x `5D3 04 00`, state `00` (fault just cleared) | Not adopted. Roof unit set bit 7 after 1.1 s. |
| B2 | 6E `000203` | 5x `3E5 81 00 ...` | No effect. |
| B3 | 6E `000203` | 5x `3E5 89 01 ... 01` | No effect. |
| B4 | 6E `000203`, 18 `0001322` | 5x `3E5 81 D0 ...` | No effect. |

Sending `84` faster than the panel does not work: the heater flaps on and off and fights the panel on the bus.

### VCDS codings

- Address 18 (J737 Standheizung, part 7E0 819 008 F, SW 0605): coding `0000322`, no faults.
- Address 6E (Dachdisplay 7E5 919 037 G, H15 0185): long coding `000202`. Byte 2 is a list: `02` "Standheizung mit Zeitschaltuhr (PR-7VE)", `03` "Standheizung mit Funkfernbedienung (PR-7VL)".
- The FERNBED. menu did not appear on this Dachdisplay with either coding, also not after an ignition cycle. Forum reports of the menu refer to another roof unit.
- Coding 18 as `0001322` ("Funkfernbedienung verbaut") logs DTC 02245 at once, and the heater reports it on CAN as 0x3E5 byte 1 `D0` (b7 fault stored, error code 5 "other"). Do not leave it coded like that without a W-Bus radio receiver.
- Teaching a Telestart transmitter (adaptation channel 05 in 18) needs the W-Bus receiver.
- Everything was reverted to 18 `0000322` and 6E `000202`, and both fault memories were cleared.

## Heater run (`heat_2min`)

| t | Coolant | Power | Fuel | State |
|---|---|---|---|---|
| 0.6 s | 9.75 degC | 0 | 0 ml | LED on, dosing pump priming |
| 21 s | 9.75 degC | 0 | 0 ml | priming done |
| 42 s | 10.5 degC | 68 | 0 ml | water pump on, ignition |
| 163 s | 27.75 degC | 241 | 10 ml | full load |
| 213 s | 40.5 degC | 241 | 19 ml | |
| 260 s | 48.0 degC | 241 to 0 | 26 ml | off via `5D3 00 00` |
| 269 s | 49.5 degC | 0 | 26 ml | water pump run-on |

- Coolant rose about 0.25 K/s at full load.
- About 40 s pass from the command to ignition (priming, then glow).
- Fuel use at full load was 16 ml in 97 s, about 0.6 l/h, which fits a Thermo Top of about 5 kW.

### Power value (0x3E5 byte 4) to watts

Time between two 1 ml steps of the fuel counter, using only intervals without a bus gap (`roof_panel_actions`, `bit7_tests`). The fuel rate is proportional to the raw value:

| Power raw | Interval per 1 ml | Fuel rate | ml/h per step |
|---|---|---|---|
| 90 | 16.6 s | 217 ml/h | 2.41 |
| 100 | 14.8 s | 243 ml/h | 2.43 |
| 241 (full load) | 6.2 s | 580 ml/h | 2.41 |

- Fuel rate = 2.41 ml/h x raw, linear through zero.
- Diesel holds about 9.95 Wh/ml, so one step is about 24 W of fuel energy. Raw 241 is about 5.8 kW fuel energy.
- Assuming the nominal 5 kW at 0.58-0.61 l/h, heat output is about 20.7 W per step: raw 241 is about 5.0 kW, raw 90 about 1.9 kW, an efficiency of about 86 %. The watt figure depends on the nominal rating, and the fuel counter is the direct measurement.

### Run times

| Start | Run time shown on the panel |
|---|---|
| Heat via 0x5D3 | 30 min |
| Heat from the panel | 20 min |
| Ventilate from the panel | 120 min |

The roof unit applies its own run time. It is not in 0x5D3.

## Receiver behaviour

The receiver (`lib/webasto_core/can_command_fsm.cpp`) implements the sending rule above for heat and off.
- It enters normal mode only for the burst and always returns to listen-only. Frame spacing is 500 ms, at most 10 frames.
- A panel value older than 2000 ms counts as unknown, and with no value seen at all the first frame assumes bit 7 set. The next frame then follows after 600 ms and corrects bit 7 to the roof unit's value.
- After adoption it waits up to 1500 ms for the heater's LED bit to confirm. Without confirmation the result is `OkUnconfirmed`.
- Status poll: a neutral 0x5D3 equal to the roof unit's current value (`Wake`, `80 00` when unknown) wakes the bus without changing the mode, then the receiver reads 0x3E5 for 3 s. A wrong bit 7 or mode briefly switches the heater. The poll interval is `CAN_WAKE_INTERVAL_MS` (60000 ms).
- Keeping the bus awake drains the starter battery, so poll rarely: [power.md](../power.md).
- A Query that a person asked for (receiver menu, PWA, Home Assistant button, sender menu) sends the same neutral wake once, without a retry, unless the bus is awake or the heater has a request in flight. The sender keep-alive does not.
- Verified in the car with the receiver on the radio connector: wake frames and heater commands are ACKed, a climate start is adopted and confirmed by 0x3E5 (`CmdResult::Ok`), and a stop leads to run-on. The status poll and the vehicle signals (voltage, odometer, outside temperature, coolant) arrive in the BLE status.

## Radio remote (Telestart / VW Funkfernbedienung)

- The receiver is W-Bus only. It has 3 wires: Kl.30, W-Bus to heater pin 1, and GND. The T5 has no CAN radio receiver and so no receiver CAN ID to imitate. On a factory WWZH the pin-1 wire (green/white) exists and ends open at the 8-pin underbody connector, chamber 5.
- The heater reports radio commands on CAN in 0x3E5 byte 0 (table above).
- The hand transmitter gives only an "on" impulse. The roof unit decides mode and run time from its menu FERNBED. (default 30 min, up to 120 min) and shows the remote start with its remaining time. This matches our CAN start running 30 min.
- Coding: roof unit 6E `000202` to `000203` makes the FERNBED. menu appear on roof units that support it (not on ours). `0003xx` only enables the compass display. Heater 18: 4th digit "Funkfernbedienung verbaut" (0/1). Coded 1 without a receiver, the heater logs DTC 02245 "Verbindung Funkfernbedienung - kein Signal".
- W-Bus addresses (libwbus): Telestart 2 (header `0x24`), timer 1533 = 3, diagnostics F (`0xF4`, used by our receiver), heater 4. A W-Bus emulation of the remote would send from address 2 with codings 18 and 6E set, and may need to answer the heater's polling of the receiver (unknown). W-Bus implementation: [wbus.md](../wbus.md).
- Forum, unverified: ventilation via a remote works on a T5.2 factory WWZH (Webasto T91 on pin 1).

Sources:
- https://tx-board.de/threads/funkmodul-webasto-standheizung.133759/page-2
- https://tx-board.de/threads/wwzh-fernbedienung-anlernen-klappt-nicht.143424/page-2
- https://tx-board.de/threads/t91-telestart-nachgeruestet-heizt-aber-nur-30min.124874
- https://tx-board.de/threads/codierung-dachuhr-wwzh-mit-fernbedienung-ploetzlich-kompassanzeige.99655
- https://www.canhack.de/viewtopic.php?t=199
- https://www.caliboard.de/topic/4079-wwzh-webasto-kit-kann-can-nicht-wecken
- https://raw.githubusercontent.com/futuranet/libwbus/master/wbus/wbus_const.h
- Webasto 9012106D (T5 TT-C kit) and 9030705C (Telestart T91/T100)

## Diagnostics

- Heater address 0x18 (Standheizung), TP2.0 channel setup on 0x200 with reply 0x218, output tests via KWP2000.
- VCDS adaptation channel 42 unlocks the heater after 3 failed starts.
- Odd CAN signals can lead to heater faults 49/53 and a locked heater.
- From opendbc `vw_pq.dbc`: `Klima_1` 0x5E0 bit 1 `Fahrerwunsch_Zuheizer` and `Verbauliste_1` 0x5D8 bit 39 `Standheizung`. Neither was observed at the radio.

## Tooling

- `src/cansniffer/main.cpp` (env `cansniffer`, TX build `cansniffer_tx`): GVRET firmware for SavvyCAN, listen-only until TX is enabled at runtime.
- `mcp-can-capture/`: MCP server for captures and controlled TX, see its README.
- Dashboard: `venv/bin/python -m webasto_can_capture.dashboard --port /dev/ttyCANSNIFF --allow-tx`.
- Only one program can use the serial port at a time (MCP server, SavvyCAN or dashboard).
- Capture method: set a marker, then press the button, then diff 15 s around the marker. Pressing first and marking afterwards misses the transition.

## Disproved, do not retry

| Claim | Test | Result |
|---|---|---|
| 0x5D3 `04`/`84` starts ventilation | A, E, G | Heater ventilates only while the frame is on the bus. The roof unit overrides it with `80`. |
| Spoofing radio bits in 0x3E5 starts ventilation | B, C, B2-B4 | No effect, with and without 6E `000203` and 18 `0001322`. |
| Spoofing the LED bit makes the roof unit adopt `84` | F | Roof unit goes to `82` (heat). |
| Faster `84` frames drown out the panel | `tx_vent_bit7_200ms` | Heater flaps on and off. |
| FERNBED. coding 6E `000203` enables CAN ventilation | G, B2-B4 | Menu does not appear, no effect. |

Open items: see [ideas](../ideas.md).
