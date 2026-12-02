# W-BUS interface

The receiver talks to the heater over CAN by default (`docs/can/webasto.md`). The W-BUS transport is the build `pio run -e receiver_wbus` (`HEATER_TRANSPORT_WBUS=1`, `lib/heater/heater_wbus.*`, `lib/common/wbus_simple.*`). It is not built or run since the move to ESP-IDF, and no run against a real heater is documented. The only documented runs are against the bench simulator. Everything below is read from the code.

## Current facts

### Hardware

- W-BUS is a single-wire 12 V K-line style bus (open collector), 2400 baud, 8 data bits, even parity, 1 stop bit (8E1). It is not TTL.
- The ESP32 needs a transceiver between its UART and the bus: an NXP MC33660 or MC33290 class part, or an open-collector transistor level shifter. The ESP32 TX pin must not drive the bus directly.
- The firmware uses `Serial2` on `WBUS_TX_PIN` 17 and `WBUS_RX_PIN` 25 (`include/project_config.h`, `[env:receiver_wbus]`). GPIO25 is also the CAN RX pin of the CAN build, see `docs/hw/README.md`. GPIO16 cannot serve as RX because it is `OLED_RST` on the TTGO.
- `WBUS_EN_PIN` (default -1, unused) switches an optional transceiver enable line: high during a transmission, low otherwise.
- `WBUS_SEND_BREAK` (default 1) sends a break once before the first command: UART off, TX high 1000 ms, low 50 ms, high 50 ms, UART on. The first command therefore starts about 1.1 s after the call.

### Frame format

| Byte | Content |
| --- | --- |
| 0 | Header: `(src << 4) \| dst`. Controller address `WBUS_ADDR_CONTROLLER` 0xF, heater address `WBUS_ADDR_HEATER` 0x4. Controller to heater is `0xF4`, heater to controller is `0x4F`. |
| 1 | Length: command byte, data bytes and checksum byte. |
| 2.. | Command byte, then data. A response carries the command with bit 7 set (`cmd \| 0x80`). |
| last | Checksum: XOR of the header, the length and all payload bytes except the checksum. |

Example: start for 20 minutes is `F4 03 21 14 C2`, the ACK is `4F 03 A1 14 F9`. Stop is `F4 02 10 E6`, its ACK `4F 02 90 DD`. The operating state request is `F4 03 50 07 A0`. Other address pairs of the W-Bus family are listed in `docs/can/webasto.md`.

The RX state machine accepts only headers that match the two configured addresses, lengths 2 to 256, and a correct checksum. It keeps one packet (the newest valid one). The command readers ignore frames that do not carry the heater-to-controller header, which also skips an echo of the own frame on a single wire.

### Commands

| Command | Name | Data | ACK | Notes |
| --- | --- | --- | --- | --- |
| `0x10` | Stop | none | `0x90` | Stops heating and ventilation. |
| `0x21` | Parking heater | 1 byte, minutes | `0xA1` with the minutes echoed | Start heating for N minutes. |
| `0x22` | Ventilation | 1 byte, minutes | `0xA2` with the minutes echoed | Implemented in `WBusSimple::startVentilation`; no source produces it (`rt::CmdType` has no ventilation entry). |
| `0x44` | Keep-alive | `[activeCmd, 0, 0]`, or `[0x2A, 0]` with no active command | `0xC4` | Implemented in `WBusSimple::sendKeepAlive`, not called by the receiver. |
| `0x50` | Status request | page index, or `0x30` plus ID list | `0xD0` | See below. |

Start, stop and keep-alive are tried up to 3 times (`kCommandRetries`), waiting 200 ms for the ACK per try. The status readers for pages 0x03, 0x04 and 0x06 use the same retry rule. `readOperatingState` is a single try with a 250 ms window.

`WBusSimple` also tracks a running command: `needsKeepAlive` is true every 10 s while a command is active, `needsRenewal` is true when under 30 s remain. `HeaterWBus` never calls them, so the receiver sends no keep-alive and no renewal.

Run time: the receiver passes the minutes of the request to `0x21`. 0 becomes 30, values above 255 become 255 (one data byte). Over CAN the run time is chosen by the roof unit and the minutes are ignored.

### Status pages

A request is `0x50` plus the page index. The response payload starts `0xD0 <index>`.

| Page | Contents | Response data | Receiver use |
| --- | --- | --- | --- |
| `0x03` | State flags: bit 0 (0x01) heat request, bit 1 (0x02) ventilation request, bits 2 and 3 unknown, 0x10 combustion fan, 0x20 glow plug, 0x40 fuel pump, 0x80 nozzle heating | 1 data byte | `readStateFlags`, not called |
| `0x04` | Actuators: glow plug in % at data byte 4, fuel pump at byte 5 (`raw * 2 / 100` Hz, 0 to 5 Hz), combustion fan at byte 6 (0 to 200 %) | 8 data bytes | `readActuators`, not called |
| `0x05` | Temperature at data byte 0 (raw - 50 in degC), voltage at bytes 1 and 2 (big endian, mV). The simulator also sends flame, power and operating state after them; the receiver does not decode those. | at least 3 data bytes | read as fallback |
| `0x06` | Counters: working hours (2 bytes) and minutes, operating hours (2 bytes) and minutes, start counter (2 bytes) | 8 data bytes | `readCounters`, not called |
| `0x07` | Operating state code at data byte 0 | at least 1 data byte | polled |
| `0x0F` | Component values (glow plug, pump, fan, scaled) | 3 data bytes | requested, result discarded |
| `0x02` | State flags, simulator layout only | 1 data byte | requested, result discarded |

Hours are `256 * high + low + minutes / 60`.

### Multi-status snapshot (0x50 0x30)

The request is `0x50 0x30` followed by status IDs. The receiver asks for these 29 IDs: `01 03 05 06 07 08 0A 0C 0E 0F 10 11 13 1E 1F 24 27 29 2A 2C 2D 32 34 3D 52 57 5F 78 89`. The response is `0xD0 0x30` followed by `<id><value>` entries without explicit lengths. Field sizes can differ by heater and firmware.

| IDs | Size and meaning |
| --- | --- |
| `0C` | 1 byte, temperature, raw - 50 in degC |
| `0E` | 2 bytes big endian, supply voltage in mV |
| `11` | 2 bytes big endian, heater power, decoded but its scale is unknown and the receiver does not use it |
| `13` | 2 bytes big endian, glow plug resistance in mOhm |
| `1E` | 2 bytes big endian, combustion fan |
| `0F`, `29`, `34`, `3D`, `52` | 2 bytes big endian, meaning unknown |
| `57`, `5F`, `78`, `89` | 1 or 2 bytes: the parser takes 2 bytes when the next byte after them is a known ID or the frame ends, else 1 byte |
| `01 03 05 06 07 08 0A 10 1F 24 27 2A 2C 2D 32` | 1 byte, meaning unknown |

An ID outside this set aborts the parse (`tryParseStatusTlv` returns false), because the size of the entry is unknown and skipping it would desynchronize the rest.

### Operating state

Page `0x07` returns the operating state code. The receiver maps `0x04` and `0x00` to Off and every other code to Heating. The mapping never yields Ventilating.

`WBusSimple::opStateToStr` carries these labels. The receiver does not use them and they are not verified on a heater: `0x00` Burn Out, `0x01` Off, `0x02` Prestart, `0x03` Glow Plug, `0x04` Off, `0x05` Igniting, `0x06` Ignite Dly, `0x07` Ramp Up, `0x08` Stabilize, `0x09` Heat Run, `0x0A` Vent Run, `0x0B` Cool Down, `0x0C` Circ Pump, `0x0D` Vent Cool, `0x0E` Boost, `0x0F` Idle, `0x10` Heat Full, `0x11` Heat Part, `0x12` Vent Full, `0x13` Vent Part. The simulator uses its own codes (see below), which do not follow this list.

### Receiver behavior

`wbusTask` (core 1, priority 4, 6144 bytes stack, 10 ms loop) owns `Serial2`. It takes one request at a time through a mailbox; `submit` returns false while a request runs. Start and stop block the task for up to about 1 s. The result is Ok after an ACK, Timeout after 3 tries without one. A wake request returns Unsupported.

Polling:

- One poll round reads page `0x07`, then the multi-status snapshot, then (as fallback) page `0x05`, `0x0F` and `0x02`.
- The snapshot is probed once after boot. If it fails, the receiver never asks for it again and uses pages `0x05`, `0x0F` and `0x02` from then on. Each page wait is 250 ms at most.
- The receiver polls every 5 s (`kPollMs`) while the phase is Heating or Ventilating, and during a 60 s window (`kPollAfterMs`). The window opens at boot, after every request (with an immediate poll), and when the phase falls from running to Off. Outside these cases the receiver sends nothing on the bus.
- From the poll the snapshot gets: the phase, the temperature (as heater coolant, times 10 for 0.1 degC), the supply voltage, bus awake and transport health. Heating power and fuel used are reported as 0, the error code as none, and outside temperature and the vehicle values stay unknown.
- A round with no response at all counts as a failure. After 3 failures in a row the transport reports unhealthy (detail 4) and bus awake false. The next successful round clears it.
- `RECEIVER_WBUS_POLL_INTERVAL_MS` in `include/project_config.h` is not used by the code.

The BLE info characteristic reports transport value 1 for this build (`docs/ble-pwa.md`). Sleep and power behavior is in `docs/power.md`.

### QueryStatus

The Query command comes from the sender menu entry "Abfrage" (select it, then hold the button for 800 ms), the receiver menu, a LoRa `QueryStatus` packet, MQTT `webasto/receiver/query` (`docs/mqtt-ha.md`) and BLE. In every build the receiver answers it with the status it already holds: it forces a status transmission and reports Ok. It does not start a W-BUS poll and it does not address the heater, so over W-BUS it returns the value of the last poll, which can be up to 60 s old when no poll window is open.

### Bench simulator

The `simulator` firmware (`pio run -e simulator -t upload`, board `esp32doit-devkit-v1`, `src/simulator/main.cpp`) emulates a ThermoTop over TTL UART at 2400 baud 8E1, without a transceiver. Wiring, with a common GND:

| Receiver (TTGO) | Simulator (ESP32 Dev Module) |
| --- | --- |
| TX GPIO17 | RX GPIO16 |
| RX GPIO25 | TX GPIO17 |

It answers frames with the header `0xF4` only: `0x21`, `0x22`, `0x10`, `0x44`, and `0x50` for pages `0x02`, `0x03`, `0x04`, `0x05`, `0x06`, `0x07`, `0x0F` and the `0x30` snapshot. An unknown page returns only its index, an unknown command returns `cmd | 0x80` without data.

State machine and values:

| State | Operating state code | Behavior |
| --- | --- | --- |
| Off | `0x04` | 20 degC ambient, no power |
| Starting | `0x01` | Left after 15 s. Temperature ramps toward 75 degC, power 250 (x10), fan 1800 rpm, glow plug 80 % |
| Running | `0x06` | Power 700 (x10), fan 4200 rpm |
| Cooling | `0x02` | After `0x10`, back to Off after 20 s |
| Error | `0xFF` | Auto recovery to Off after 5 s |

Voltage is 12400 mV at idle and sags under load (limits 11000 to 13200 mV). At start the simulator draws a random scenario: normal (60 %), flame flutter (15 %), temperature overshoot (10 %), voltage dip (10 %), error shutdown (5 %). Because the receiver maps every code except `0x04` and `0x00` to Heating, the simulator's Cooling and Error states read as Heating.

The environments `wbustest_receiver` and `wbustest_simulator` (`src/wbustest/main.cpp`) only exchange the text `HELLO` over the same UART pins; any character typed on the USB serial console sends it. Use them to check wiring and baud rate before the simulator.

### Practical gotchas

- Most failures are electrical: wrong transceiver, no common ground, wrong pull-ups, a bus driven too hard.
- If the first command is unreliable, change `WBUS_SEND_BREAK` or its timing in `WBusSimple::sendBreakPulse`; the right timing depends on the interface.
- Do not assume a heater supports `0x50 0x30`. Keep the page fallback. To extend the snapshot parser, add an ID only after a capture from your heater confirms its size.

Open items: see [ideas](ideas.md).
