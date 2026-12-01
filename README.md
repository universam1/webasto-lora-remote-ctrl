# Webasto ThermoTop C LoRa Remote (TTGO LoRa32 SX1276 OLED)

![Test setup](dev-setup.jpg)

> **CAN instead of W-BUS (in progress):** on the VW T5.2 the factory heater can be switched
> over CAN (0x5D3) and its status read (0x3E5). Findings, frame layouts and test log:
> [docs/can-t5-webasto.md](docs/can-t5-webasto.md). Sniffer firmware: `src/cansniffer/`,
> capture tool for Claude Code: `mcp-can-capture/`.

Two TTGO LoRa32 SX1276 OLED boards:

- **Sender**: sends `start`, `stop`, `run <minutes>` over LoRa; shows receiver/heater status on OLED.
- **Receiver**: receives commands, controls the heater over **CAN** (default, T5.2) or **W‑BUS**, reports status back over LoRa; shows state on OLED.

## Phase D: CAN transport, climate control, BLE and PWA

Branch `worktree-phase-d`. Protocol is **v6 (magic 0x36)**: flash sender and receiver together.

- **Heater transport**: CAN (TWAI, 100 kbit/s, SN65HVD230) is the default. `pio run -e receiver_wbus` builds the former W-BUS transport (`HEATER_TRANSPORT_WBUS=1`). Ventilation is not implemented over CAN and is ignored (result `Unsupported`).
- **Listen-only first test**: add `-D CAN_ALLOW_TX=0` to the receiver build flags. Nothing is transmitted then.
- **Wiring (receiver)**: CAN TX=GPIO32, RX=GPIO25, Rs=GPIO33 (10 kΩ pull-up from CTX to 3.3 V recommended). DS18B20 interior sensor on GPIO13 with a 4.7 kΩ pull-up to 3.3 V. In the W-BUS build GPIO17/25 are the W-BUS pins again.
- **Status values** (LoRa, MQTT, BLE): heater phase, heating power (W), fuel rate (l/h), fuel used (ml), heater coolant, interior (DS18B20), outside, supply voltage, odometer, error code, bus awake, ignition, climate state and target. The receiver (CAN) also reports engine coolant, engine running, engine speed, vehicle speed, clutch and brake pedal, fuel level (litres, scale still unconfirmed), driver door, low beam, reverse gear, cabin blower (only with the ignition on) and a gear derived from rpm / speed (1st–3rd measured, higher gears shown as "higher") over MQTT and BLE (status bytes 35..42, 43 bytes in all; readers accept the older 34/35/41-byte layouts); not over LoRa. A heater run that the vehicle started by itself with the engine running (Zuheizer: combustion bit without the control LED, roof unit off) stays phase `heating` but is flagged `aux_heater` (MQTT, BLE, LoRa errClimate bit 6) and shown as "Zuheizer läuft" in the PWA and on both OLEDs. MQTT additionally publishes one JSON state topic `webasto/receiver/state` and Home Assistant discovery entities for all values.
- **Climate control**: target 10..24 °C in whole degrees, session duration up to 8 h. It only starts the heater when the interior temperature falls below the target (it never switches off), minimum pause 2 min, back-off after failed starts, low-voltage lockout. The heater run time is chosen by the roof unit (30 min after a CAN start); the controller restarts the heater when needed during the session.
- **LoRa airtime**: the receiver only transmits while a sender was active within the last 30 min (`LORA_SENDER_ACTIVE_MS`). Intervals: 15 s heating, 30 s climate only, 120 s idle. The sender sends a keep-alive query every 10 min while the user is looking at it.
- **Receiver OLED**: while the heater runs it shows full-screen pages in large font, switching every second.
- **Non-blocking design**: one FreeRTOS task per hardware (CAN, LoRa, control, network, UI, BLE), communication through queues and snapshot buffers, no `delay()` in the application code. Deep sleep is not supported in this phase.
- **BLE and PWA**: the receiver exposes a NimBLE GATT service (status, command, result; no BLE pairing: the PWA authenticates with the passphrase `BLE_PASSPHRASE` from `include/credentials.h` and every frame is sealed with AES-GCM, see `docs/ble-app-auth.md`). The Android PWA in `pwa/` shows status, history charts (temperatures, power, voltage, fuel), a climate dial and the control buttons. Start it locally with `python3 -m http.server --directory pwa 8000` (Web Bluetooth needs HTTPS or localhost); a demo mode works without a device. Tests: `node --test pwa/test/`.

  BLE naming and auto-connect: each unit advertises a unique, role-aware name built from the last two bytes of its Bluetooth MAC: `Webasto-RX-XXXX` (receiver) and `Webasto-TX-XXXX` (sender), XXXX in uppercase hex (helper `lib/webasto_core/ble_name.h`). "Verbinden" opens the browser's chooser, which lists every unit with the service; the unique names tell receiver and sender apart. The first connection needs the chooser once; the PWA remembers the chosen unit (to switch: Trennen, then Verbinden). Afterwards the PWA reconnects by itself without the chooser where the browser supports `navigator.bluetooth.getDevices()` and `watchAdvertisements()` (Chrome on Android, possibly behind the flag `enable-web-bluetooth-new-permissions-backend`); otherwise the button stays. It waits up to 8 s for the device's advertisement, only while the page is visible, and retries on the next visibility change or with "Erneut suchen". If no advertisement arrives within 8 s (Chrome on Linux often delivers none for known devices), it tries one direct connect.
- **Tests**: `tools/run_native_tests.sh` runs the host unit tests (CAN codec and FSM, climate controller, codecs, send policy).
- **Sender menu**: Aus (first item, stops heater, climate session and range test), Heizen, Klima an, Abfrage, Ping-Pong (LoRa range test) and TX-Leistung.
- **Sender over BLE** (`-D ENABLE_BLE=1` in `[env:sender]`, remove it to build without BLE): the sender uses the same GATT profile as the receiver, with role = sender and transport = none in the info characteristic (no heater transport, it relays over LoRa). In the PWA pick `Webasto-TX-XXXX` in the chooser (the receiver is `Webasto-RX-XXXX`). The name is printed once in the serial log at start. Authentication with `BLE_PASSPHRASE` works as on the receiver; both devices use the same passphrase.
  - Status: the last status the sender received over LoRa, with the sender's own RSSI/SNR and the age of that status in the link-age field. Before the first LoRa status, all values are unknown and the stale flag is set. The stale flag is also set when the status is older than 3 receiver status intervals (30 s).
  - Commands: Heat becomes `Start` (with the last run time of the sender), Stop `Stop`, Climate on `ClimateSet` (10..24 C, 10..480 min), Climate off `ClimateOff`, Query `QueryStatus`; each is sent over LoRa with the existing retry/ACK job. Result characteristic: queued, sent, acked, then done or failed (NotAdopted, Unsupported, NoBus and Timeout come from the receiver or the job timeout). While a job runs, further commands get Busy; commands without a LoRa equivalent get Unsupported.
  - BLE runs in its own task (`bleTask`, core 0); it shares data with the main loop only through a snapshot buffer and two queues (`src/sender/sender_ble.h`), so LoRa timing is unaffected. BLE activity counts as user activity for the keep-alive. Host logic: `lib/webasto_core/sender_ble_map.h`.

- **Language**: the PWA follows the browser language (German for `de*`, English otherwise). Override it with `?lang=en` or `?lang=de` in the URL, or `localStorage.lang`. The German text is the lookup key in `pwa/i18n.js`; `pwa/test/i18n.test.js` fails when a text has no English entry. The OLED texts of sender and receiver are German by default; add `-D UI_LANG_EN` to `build_flags` for English texts and decimal points (`lib/webasto_core/ui_text.h`, `UI_TXT(de, en)`). Serial logs and the Home Assistant entities stay English.


### PWA screenshot

<img src="docs/img/pwa-demo.png" alt="PWA overview while heating, day theme" width="300"> <img src="docs/img/pwa-demo-night.png" alt="PWA overview while heating, Nachtlicht theme" width="300">

The overview tab while the heater runs, in the day theme (left) and the Nachtlicht theme (right).
Both are taken in demo mode (`?demo=1&scn=heat`), so all values are sample data and not
measurements. From top to bottom:

- **Connection card:** the name of the connected unit (`Webasto-RX-XXXX` in the vehicle,
  `Webasto-TX-XXXX` for the remote) in plain words and the button to disconnect. While not
  connected it holds "Verbinden" and the connection guide. The remote also shows its last radio
  contact with the vehicle.
- **Hero:** the interior temperature as the largest element, the target of a running climate
  session next to it and the last 30 minutes as a curve. Below it the heater state in one sentence
  (for example "Ziel erreicht, startet unter 21 °C, Klima bis 21:30" or "Klima pausiert, wartet nach dem letzten Heizlauf") and the Heizen and Aus buttons.
  While the burner runs the hero glows from below. Without an interior sensor the state leads.
  Notes such as "Daten veraltet" stay visible here.
- **Vehicle values:** outside temperature, board voltage and heating power with short curves, the
  fuel of the current or last run. Coolant and odometer are under "Weitere Werte".
- **Command card:** the result of the last command, the age of the status, Abfragen.
- **Tab bar:** Übersicht, Klima (target dial, presets, duration of the next session), Verlauf
  (charts with units) and Einstellungen (device details, theme incl. Nachtlicht, clock, demo mode).

Themes: Hell and Dunkel use the colours of the app logo (night blue and navy); flame orange appears
only while the burner runs. Nachtlicht shows everything in dim amber without white, so the eyes stay
used to the dark in the van at night. Demo scenarios for testing: `&scn=heat`, `vent`, `err`,
`nosensor`, `stale`, `sender`.

### PWA on the phone (GitHub Pages)

The workflow `.github/workflows/pages.yml` publishes `pwa/` (tests left out) at
**https://universam1.github.io/webasto-lora-remote-ctrl/** after every push to `main` that touches
`pwa/`, once the tests pass. Web Bluetooth needs HTTPS, which Pages provides.

- **One-time setup:** GitHub, Settings, Pages, Source = "GitHub Actions" (or
  `gh api -X POST repos/universam1/webasto-lora-remote-ctrl/pages -f build_type=workflow`).
- **On the phone:** open the address in Chrome on Android, then menu, "Add to Home screen" /
  "Install app". After the first load the app shell works offline.
- **First connection:** enter `BLE_PASSPHRASE` from `include/credentials.h` once under
  Einstellungen, Zugang, then tap "Verbinden" and pick the unit. There is no Android pairing
  dialog. The app shows this guide under the connect card and opens it when connecting fails.
- The page is public like the repository. It contains no secret: the phone stores only a key
  derived from the passphrase (PBKDF2), in its own browser storage.
- A new version reaches the phone after the next visit; the cache name in `pwa/sw.js` must be
  bumped when a shell file changes.

## What’s implemented

- LoRa P2P link using `sandeepmistry/LoRa`
- **AES-128-CTR encryption** on all LoRa packets (hardware-accelerated via mbedTLS)
- OLED UI using `U8g2` (SSD1306 I2C)
- **Interactive GPIO0 menu system** (boot button controls START/STOP/RUN/QUERY commands)
- **Power-optimized sleep modes** with conditional W-BUS polling
- W‑BUS framing for:
  - `0x21` **Parking heater on** (1 byte: minutes)
  - `0x10` **Shutdown**
  - `0x50` index `0x07` **Operating state read**
  - `0x44` **Keep-alive** (maintains active session)
- **MQTT integration** (optional, via `-DENABLE_MQTT_CONTROL` build flag):
  - HomeAssistant autodiscovery
  - Command topics: start, stop, run_minutes, query
  - Status sensors: temperature, voltage, power, state, flame detection
  - OTA firmware updates

The W‑BUS packet structure and commands above come from `webasto_wbus.txt` in H4jen/webasto.

## Hardware notes (W‑BUS is NOT TTL)

W‑BUS is a **single-wire 12V K‑line style bus** (open collector) using **2400 baud, 8E1 (even parity)**.

You must use a proper interface between the ESP32 and W‑BUS, for example:

- a dedicated transceiver (e.g. NXP `MC33660` / `MC33290`), or
- an open‑collector transistor level-shifter circuit.

This project talks to that interface via ESP32 `Serial2` using the pins in `include/project_config.h`.

## Pinout defaults

Board: **TTGO LoRa32 SX1276 OLED** (ESP32 + SX1276 LoRa + SSD1306 0.96" OLED; PlatformIO board
`ttgo-lora32-v1`). Pinout and overview:
[Maker Advisor review](https://makeradvisor.com/esp32-sx1276-lora-ssd1306-oled), local copy
`docs/hw/ttgo-lora32-sx1276-oled-pinout.png` (more in `docs/hw/README.md`). The board has no
32 kHz crystal (relevant for BLE in light sleep, see `docs/power-concept.md`).

- LoRa: `SCK=5`, `MISO=19`, `MOSI=27`, `CS=18`, `RST=14`, `DIO0=26`
- OLED I2C: `SDA=4`, `SCL=15`, `RST=16`

If your board revision differs, adjust `include/project_config.h`.

## Security: AES-128-CTR Encryption

All LoRa packets are encrypted end-to-end using **AES-128-CTR** with hardware acceleration:

### Implementation Details
- **Algorithm**: AES-128-CTR (stream cipher, no padding overhead)
- **Hardware Acceleration**: mbedTLS with ESP32's AES engine
- **Nonce**: Implicit, derived from packet `seq + src + dst` (no transmission overhead)
- **Packet Size**: 60 bytes total (no increase vs. plaintext due to implicit nonce design)
- **Pre-Shared Key**: 16-byte PSK from `LORA_PSK_HEX` in `include/credentials.h` (no default in the code)

### Security Properties
- ✅ **Confidentiality**: Payload encrypted with AES-128-CTR (industry-standard)
- ✅ **Integrity**: CRC-16 validates transmission (detects bit errors)
- ✅ **Replay Prevention**: Sequence counter in nonce prevents identical packet replay
- ⚠️ **Authentication**: Not cryptographically signed (relies on PSK + CRC)

### Setting the Pre-Shared Key
Generate a key and put it into `include/credentials.h` (gitignored) on the build machine:
```
openssl rand -hex 16
```
```cpp
#define LORA_PSK_HEX "00112233445566778899aabbccddeeff"  // your own value, 32 hex characters
```
Sender and receiver **must use the same key** or no packet is accepted, so flash both after a
change. The build stops when the value is missing or not exactly 32 hex characters. The former
built-in key was public in this repository and must not be used.

## Build & flash

Open this folder in VS Code with PlatformIO installed.

**`include/credentials.h` is mandatory for every firmware build (sender and receiver).** Copy
`include/credentials.h copy.template` to `include/credentials.h` and fill it in (WiFi, MQTT, OTA and
`#define BLE_PASSPHRASE "<at least 12 characters>"` and `#define LORA_PSK_HEX "<32 hex characters>"`).
There are no defaults: without the file, without `BLE_PASSPHRASE` of at least 12 characters or without
a valid `LORA_PSK_HEX`, the build stops. The file is gitignored. In a git worktree symlink it from the main checkout:
`ln -s <main checkout>/include/credentials.h include/credentials.h`.

- Build/Upload sender: select environment `sender`
- Build/Upload receiver: select environment `receiver`

Or CLI:

- `pio run -e sender -t upload`
- `pio run -e receiver -t upload`

Both are ESP-IDF builds (Arduino as a component, `sdkconfig.defaults`); a clean build takes 2 to 9 min.
The BLE key is derived from `BLE_PASSPHRASE` at build time (`tools/ble_key.py`, writes the ignored
`include/ble_key.h`), so the devices do not run PBKDF2 at boot.

## Bench W-BUS simulator (ESP32 Dev Module)

This repo includes a third firmware target:

- **simulator**: an ESP32 Dev Module that emulates a ThermoTop-like W-BUS device over **TTL UART**.

This is intended for bench testing the **receiver** without a real heater.

Wiring (TTL UART, cross TX/RX + common GND):

- TTGO receiver `WBUS_TX_PIN` (GPIO17) -> simulator `WBUS_RX_PIN` (GPIO16)
- simulator `WBUS_TX_PIN` (GPIO17) -> TTGO receiver `WBUS_RX_PIN` (GPIO34)

Build/upload:

- `pio run -e simulator -t upload`

The simulator responds to the receivers existing requests:

- `0x21` start (minutes)
- `0x10` stop
- `0x50` index pages (including `0x07` operating state)
- `0x50 0x30 ...` multi-status snapshot

## Configure LoRa frequency

Set your region’s band in `platformio.ini`:

- `-D LORA_FREQUENCY_HZ=433175000` (433.175 MHz, the default), or `868E6` / `915E6` for other boards

Both sender and receiver must match.

### Radio profile and power (433 MHz band, Germany)

- **Band:** the general assignment for short range devices covers 433.05 to 434.79 MHz at 10 mW
  ERP and at most 10 % duty cycle (Bundesnetzagentur Vfg. 91/2025). With BW125 the default
  433.175 MHz occupies 433.1125 to 433.2375 MHz, inside the band. The former 433.000 MHz was
  half outside.
- **Power:** `-D LORA_TX_POWER_DBM=10` (default in `platformio.ini`) is 9.7 mW ERP with a 2 dBi
  antenna. 20 dBm would be 61 to 97 mW ERP, about six to ten times the limit.
- **Power levels at run time (antenna tests):** the menu item **TX-Leistung** on the sender and on
  the receiver steps through three levels at the PA_BOOST pin, and the PWA offers the same under
  Einstellungen, "Sendeleistung (LoRa) dieses Geräts":

  | Level | Power | Note |
  |---|---|---|
  | Min | 2 dBm (1.6 mW) | lowest value the arduino-LoRa library allows at PA_BOOST |
  | Standard | 10 dBm | the legal limit, the level after every reset |
  | Power | 20 dBm (100 mW) | SX1276 +20 dBm mode, above the legal limit: antenna tests only |

  Each device changes only its own power, nothing goes over the air; set both for a symmetric
  test. The level is not stored, a reset gives Auto again. The sender also takes
  `txpower min|std|power|auto` on the serial console. The log prints
  `[LORA] TX power N dBm (PaConfig=0x.. PaDac=0x..)`: expect `PaConfig 0x88, PaDac 0x84` at
  10 dBm and `PaConfig 0x8F, PaDac 0x87` at 20 dBm. BLE: op `OP_TX_POWER = 6` (`[6][cmdId][level]`),
  the status carries the current level at byte 34 (35 bytes; older 34-byte firmware still works).
- **TX power Auto (default after every reset):** the sender starts every command at the level that
  worked last time (5 dBm at first). Each retry without an ACK raises it by 5 dB: 5, 10, 15, 20 dBm.
  After 5 commands in a row that got through on the first try the start level drops one step; after
  a failed command the next one starts at the ceiling. The sender puts its level into every command
  (protocol v6), and the receiver answers at that level (at least 5 dBm, 10 dBm without a sender
  in the last 30 min). The log shows `[LORA] auto: TX 5->10 dBm (retry 2)`, `auto: job ok at 10 dBm`
  and `follow: sender 15 dBm`. Select Auto with the menu entry ("TX: Auto 10 dBm"), serial
  `txpower auto`, the PWA chip **Auto** or BLE `OP_TX_POWER` value 0; any fixed level switches it off.
  The PWA reads it from `S_BODY` bit 7 of the 43-byte status. **Legal note:** levels above 10 dBm
  exceed the 10 mW ERP limit of the band; Auto accepts that knowingly. `-D LORA_TX_POWER_AUTO_MAX=10`
  caps it at the legal level. Protocol v6 is not compatible with v5: flash sender and receiver together.
- **Profile:** `-D LORA_RANGE_MAX=1` selects SF12 / BW125 / CR4/5 for the maximum range
  experiment (about 2.5 dB more sensitivity than SF11). Airtime: command 1.16 s, status 1.65 s,
  ping 0.99 s, pong 1.16 s. A status every 15 s is about 11 % duty cycle, so the 10 % limit is
  exceeded in bursts while the heater runs; the system transmits rarely. Other profiles:
  `LORA_RANGE_LONG` (SF11, CR4/7), `LORA_RANGE_SHORT` (SF7). The profile must be the same on
  both boards.
- **Range test:** at this profile one ping takes 12.7 s (timeout 3.4 s, interval from the airtime).

## Sender usage

Open Serial Monitor at `115200` and type:

- `run 30`
- `start`
- `stop`

`start` uses the last `run <minutes>` value (defaults to `DEFAULT_RUN_MINUTES`).

### Range test (ping-pong)

Measures the LoRa range without touching the heater. Start it with the menu item **Ping-Pong**
(long press again to stop) or on the serial console with `ping [n]` (`n` pings, none = until
`pingstop`).

- The sender transmits a ping (8 bytes on air). The receiver answers at once with a pong that
  carries the RSSI and SNR it measured for that ping, so one test gives **both directions**:
  uplink (receiver heard the sender) and downlink (sender heard the receiver), plus the round
  trip time.
- The interval follows from the radio profile: at least 11 times the longest airtime (10 % duty
  cycle in the 433 MHz band), and long enough for the pong to arrive. At SF11 that is about 7.5 s
  per ping, at SF12 about 12.7 s.
- The OLED shows pings sent, answered and lost, the loss in percent, and the last RSSI/SNR of
  both directions. The serial log has one line per ping, and `pingstop` (or the menu) prints min,
  average and max of RSSI, SNR and round trip time.
- A ping does not open the receiver's sender-active window and never reaches the heater. A heater
  command ends a running test.
- The receiver needs the same firmware version (new message types Ping and Pong); the receiver
  menu has no entry for it.
- Pings and pongs are encrypted like all other packets.

## Receiver status polling

Receiver polls W‑BUS operating state every ~2 seconds (command `0x50` index `0x07`) and sends status back over LoRa.

## Power Management & Sleep Modes

The receiver implements aggressive power management for battery operation.

### Normal Operation (DISABLE_SLEEP=0)

**Startup Sequence:**
1. Initialize LoRa, W-BUS, WiFi/MQTT concurrently
2. WiFi attempts connection for up to 10s (non-blocking)
3. LoRa RX active immediately regardless of WiFi state
4. System ready within 2-3s

**Heater OFF (Idle Mode):**
- **Sleep cycle**: Wake every 4s, listen for 400ms LoRa commands, then deep sleep
- OLED powered off to save energy
- WiFi/MQTT connection attempts continue in background (non-blocking)
- W-BUS polling minimized to reduce wake time
- **Power**: ~10mA average (vs ~150mA when fully awake)

**Command Received:**
- Any command (LoRa, MQTT, or button) wakes receiver fully
- If command starts heater → transition to Running mode
- If heater stays OFF → stay awake for RX window, then return to sleep

**Heater RUNNING:**
- Stay fully awake (no deep sleep)
- OLED stays on for real-time status display
- LoRa RX continuous for low-latency updates
- WiFi/MQTT maintain connection for monitoring
- W-BUS polled every 2s
- **Power**: ~150-200mA

**Heater Turns OFF → Extended Wake:**
- **Stay awake for 60s after heater shuts down**
- Allows final status updates to reach sender/MQTT
- Ensures clean shutdown communication
- W-BUS continues polling during extended wake for final status
- After 60s: return to sleep cycle if no new commands

**W-BUS Polling & Power Management:**
- **CRITICAL**: W-BUS polling wakes the Webasto heater, drawing unnecessary power!
- **Solution**: Only poll W-BUS when absolutely necessary:
  - ✅ Heater is RUNNING (continuous monitoring required)
  - ✅ In extended wake period (final status updates)
  - ✅ Explicit `QueryStatus` command received (on-demand polling)
  - ❌ **NOT during idle wake windows** (would wake Webasto unnecessarily)

**QueryStatus Command:**
- **Purpose**: Poll W-BUS for current status without starting the heater
- **Use case**: Check heater temperature/voltage while idle without continuous wake
- **Available from**:
  - **Sender (LoRa)**: Press button → navigate to "STATUS?" → long press
  - **MQTT**: `mosquitto_pub -h <broker> -t webasto/receiver/query -m ""`
  - **Receiver button**: Navigate to "STATUS?" in menu
- **Behavior**: Triggers single W-BUS poll (~250ms) → reports status → returns to sleep
- **Power impact**: ~250ms W-BUS wake vs continuous 2s polling

**Testing Mode (DISABLE_SLEEP=1):**
- Fully awake at all times
- W-BUS polls continuously every 2s
- Useful for serial debugging and development
- Set in `platformio.ini`: `-D DISABLE_SLEEP=1`

### Configuration Tuning

Edit `include/project_config.h`:
```cpp
#define RX_IDLE_LISTEN_WINDOW_MS 400   // LoRa RX window when waking
#define RX_IDLE_SLEEP_MS 4000          // Sleep interval (heater OFF)
#define RX_OFF_EXTENDED_WAKE_MS 60000  // Stay awake 60s after heater stops
```

**Trade-offs:**
- Shorter `RX_IDLE_SLEEP_MS` = faster command response, higher power draw
- Longer `RX_IDLE_LISTEN_WINDOW_MS` = higher command catch rate, more wake power
- Extended wake ensures WiFi has time to publish final status before sleeping

## Full Round-Trip Test Results

### ✅ System Configuration
- **LoRa Frequency**: 433 MHz (TTGO boards are 433 MHz antenna variants)
- **LoRa Parameters** (when this test ran): BW=125kHz, SF=7, CR=4/5, Sync=0x12. The default is now SF12, CR4/5, 433.175 MHz, 10 dBm (see "Radio profile and power").
- **LoRa Security**: AES-128-CTR encryption (hardware-accelerated)
- **W-BUS Baud**: 2400, 8E1 (even parity)
- **Hardware**: 2x TTGO LoRa32 SX1276 OLED + 1x ESP32 Dev Module simulator
- **Wiring**: Receiver TX(GPIO17) ↔ Simulator RX(GPIO16), Receiver RX(GPIO25) ↔ Simulator TX(GPIO17), common GND

### ✅ Verified Functionality

#### **Sender → Receiver (LoRa Command Link)**
- Sender transmits 44-byte **encrypted** command packets over LoRa (433 MHz, 6 dBm TX power)
- Encryption: AES-128-CTR with implicit nonce (no transmission overhead)
- RSSI: -32 to -33 dBm (excellent signal quality)
- Commands tested:
  - `RUN <minutes>`: Start heater for N minutes
  - `STOP`: Shutdown heater
  - `START`: Start with default duration
- ACK mechanism: Receiver echoes `lastCmdSeq` in status, sender confirms receipt
- **Result**: All commands successfully received, decrypted, and acknowledged

#### **Receiver → Simulator (W-BUS Control)**
- Receiver forwards LoRa commands to simulator via W-BUS (2400 baud TTL UART)
- Command frames properly formatted with:
  - Header: 0xF4 (controller→heater)
  - Command byte (0x21=start, 0x10=stop)
  - Minutes parameter
  - XOR checksum validation
- **Result**: Simulator correctly parses all commands and transitions state

#### **Simulator State Management**
- Simulator maintains realistic heater state machine:
  - **OFF** → STARTING (on 0x21) → RUNNING (after 15s) → COOLING (on 0x10) → OFF
  - Temperature: Smoothly ramps from 20°C (idle) → 75°C (running)
  - Heater power: 0 → 250 (starting) → 700 (running) → 100 (cooling) → 0
  - Glow plug: 0 → 80% (starting) → 10% (running)
  - Combustion fan: 0 → 1800 RPM (starting) → 4200 RPM (running)
  - Voltage: 12400mV (idle) → 12150mV (load)

#### **Simulator → Receiver (W-BUS Status)**
- Simulator responds to all W-BUS status request pages:
  - `0x05`: Temperature, voltage, flame, heater power
  - `0x0F`: Glow plug, fuel pump, fan percentages
  - `0x02`, `0x03`: Status flags (STARTING=0x30, RUNNING=0x06, OFF=0x00, COOLING=0x04)
  - `0x06`: Operating counters
  - `0x07`: Operating state code
  - `0x30`: Multi-status TLV snapshot (29 status fields)
- Response frames properly formatted with:
  - Header: 0x4F (heater→controller)
  - Command byte: 0xD0 (0x50|0x80 ACK)
  - Index/subcommand + data payload
  - XOR checksum validation
- **Result**: All status pages respond within 250ms timeout

#### **Receiver → Sender (LoRa Status Link)**
- Receiver transmits 44-byte **encrypted** status packets every 2 seconds
- Encryption: AES-128-CTR with implicit nonce (hardware-accelerated via mbedTLS)
- Status payload includes:
  - Temperature: 20°C (idle) → 75°C (starting) → temperature readings during operation
  - Voltage: 12400mV → 12150mV (load)
  - Operating state: OFF/STARTING/RUNNING/COOLING
  - Glow plug, fuel pump, fan percentages
  - Flame detection
  - Heater power
  - lastCmdSeq (for ACK correlation)
- **Result**: Sender continuously receives, decrypts, and displays status updates

### ✅ Example Command Sequence
```
USER INPUT: "run 20" (sender serial)
├─ Sender: Encode START_20MIN command, seq=6
├─ [LoRa TX] Sender transmits 44 bytes at 433 MHz
├─ [LoRa RX] Receiver receives with RSSI=-33dBm
├─ Receiver: Decode command, forward to W-BUS
├─ [W-BUS] Receiver TX: 0xF4 0x03 0x21 0x14 <checksum>
├─ [W-BUS] Simulator RX: Parse frame, set state=STARTING
├─ [W-BUS] Simulator TX: 0x4F 0x03 0xA1 0x14 <checksum> (ACK)
├─ Receiver: Collect W-BUS status pages (0x05, 0x0F, 0x02, 0x03, 0x06)
├─ Status: tempC=75, hp_x10=250, glow=160, fan=36, flags=0x30 (STARTING)
├─ Receiver: Encode status payload, lastCmdSeq=6
├─ [LoRa TX] Receiver transmits 44 bytes
├─ [LoRa RX] Sender receives status
├─ Sender: Verify lastCmdSeq==6 → ACK confirmed!
└─ USER: "Sent RUN (20 min, ACKed)" + display status
```

### ✅ Performance Metrics
- **LoRa Command Latency**: <100ms (TX overhead)
- **W-BUS Response Time**: <250ms (status polling timeout)
- **Status Update Period**: 2 seconds (receiver poll cycle)
- **Packet Loss**: 0% (tested over 5+ minutes)
- **LoRa Link Quality**: Excellent RSSI (-32 to -33 dBm) over 5+ meter distance
- **Checksum Validation**: 100% pass rate on all frames

### ✅ Known Limitations & Notes
- Simulator uses synthetic state machine (not real heater physics)
- W-BUS UART is simulated over TTL (real W-BUS would use MC33660 transceiver)
- DISABLE_SLEEP build flag enabled for continuous testing (disable for battery operation)
- Keep-alive (0x44) and command renewal automatically handled by receiver
- GPIO16 (OLED_RST) conflicts with standard W-BUS RX pin; receiver uses GPIO25 instead

## QueryStatus Command

The `QueryStatus` command triggers an on-demand W-BUS status poll **without starting the heater**. This is essential for power management: during idle sleep cycles, the receiver does NOT poll W-BUS (to avoid waking the Webasto unnecessarily). QueryStatus enables explicit status checks when needed.

### Available via 3 interfaces:

1. **Button Menu** (sender or receiver):
   - Navigate to "STATUS?" item
   - Long-press (≥800ms) to activate
   - Single W-BUS poll → status update

2. **LoRa Command** (sender to receiver):
   - Sender transmits `CommandKind::QueryStatus` packet
   - Receiver polls W-BUS once
   - Status returned via LoRa

3. **MQTT** (HomeAssistant or direct publish):
   ```bash
   mosquitto_pub -h <broker> -t webasto/receiver/query -m ""
   ```
   - Receiver polls W-BUS once
   - Status published to MQTT topics

### Power Impact
- **Without QueryStatus**: Idle wake = 400ms LoRa RX only
- **With QueryStatus**: Single 250ms W-BUS transaction on-demand
- **Benefit**: Webasto stays asleep during idle cycles (no continuous polling)

### W-BUS Polling Behavior

The receiver conditionally polls W-BUS based on operational state:

| State | W-BUS Polling | Reason |
|-------|---------------|--------|
| **Heater RUNNING** | Every 2s | Continuous monitoring required |
| **Extended wake** (60s after OFF) | Every 2s | Final status updates |
| **Idle wake** (LoRa RX window) | ❌ OFF | Avoid waking Webasto |
| **Deep sleep** | ❌ OFF | Power save mode |
| **QueryStatus requested** | Once | On-demand status check |

This conditional polling prevents the receiver from waking the Webasto heater during normal idle operation, significantly reducing power consumption on both sides.

## Safety

You are controlling a fuel-burning heater. Validate wiring, fusing, and interlocks, and test safely.

