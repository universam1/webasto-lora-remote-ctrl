# Webasto ThermoTop C LoRa remote

![Test setup](dev-setup.jpg)

Start and stop the Webasto parking heater of a VW T5.2 from a phone or from a handheld remote. A TTGO LoRa32 board in the van talks to the heater over the vehicle's CAN bus. A second board is the pocket remote with a one-button menu, linked to the van over LoRa. The phone app talks to either board over Bluetooth.

<img src="docs/img/pwa-demo.png" alt="PWA overview while heating, day theme" width="300"> <img src="docs/img/pwa-demo-night.png" alt="PWA overview while heating, Nachtlicht theme" width="300">

The overview tab while the heater runs, in the day theme (left) and the Nachtlicht theme (right). Both screenshots come from demo mode, so the values are sample data.

Open the app: https://universam1.github.io/webasto-lora-remote-ctrl/ (Chrome on Android, then "Add to Home screen"). Setup is in [docs/ble-pwa.md](docs/ble-pwa.md).

## What it does

- Heat on and heat off from the sender, the PWA, the receiver's button menu or Home Assistant. Over CAN the heater's roof unit chooses the run time.
- Climate sessions: set a target of 10 to 24 °C and a duration of up to 8 h, and the controller starts the heater whenever the interior temperature falls below the target. It keeps a minimum pause of 2 min, backs off after failed starts and stops below a voltage limit.
- Live status over LoRa, BLE and MQTT: heater phase, power, fuel rate, coolant, interior and outside temperature, supply voltage and error code. BLE and MQTT also carry the vehicle values read from the CAN bus, such as engine speed, vehicle speed, pedals, doors and fuel level.
- A phone app with history charts, a climate dial and a demo mode that works without hardware. It follows the browser language (German or English).
- Home Assistant autodiscovery and a ready-made dashboard ([homeassistant/](homeassistant/README.md)).
- AES-128-CTR encryption on every LoRa packet. BLE has no pairing; the app authenticates with a passphrase and every frame is sealed with AES-GCM.
- Ventilation is not available over CAN. The `receiver_wbus` environment builds the older W-BUS transport.

## Hardware

- Two TTGO LoRa32 SX1276 OLED boards, the 433 MHz variant (PlatformIO board `ttgo-lora32-v1`).
- A CAN transceiver on the receiver: SN65HVD230 on a WCMCU-230 module, 100 kbit/s, tapped at the radio's Quadlock connector (A9 CAN-H, A10 CAN-L, see [docs/can/webasto.md](docs/can/webasto.md)).
- A DS18B20 interior sensor on the receiver.

Pins and schematics are in [docs/hw/](docs/hw/README.md). The board has no 32 kHz crystal, which matters for BLE in light sleep ([docs/power.md](docs/power.md)).

## Quick start

1. Open the folder in VS Code with PlatformIO installed.
2. Copy `include/credentials.h copy.template` to `include/credentials.h` and fill it in. The file is mandatory for every firmware build and is gitignored. The build stops without it, without a `BLE_PASSPHRASE` of at least 12 characters, or without a valid `LORA_PSK_HEX`. In a git worktree, symlink the file from the main checkout.
3. Generate the LoRa key with `openssl rand -hex 16` and set it in the same file. Sender and receiver must use the same key, so flash both after a change.

   ```cpp
   #define LORA_PSK_HEX "00112233445566778899aabbccddeeff"  // your own value, 32 hex characters
   #define BLE_PASSPHRASE "at least 12 characters"
   ```

4. Flash both boards.

   ```
   pio run -e sender -t upload
   pio run -e receiver -t upload
   ```

   Both are ESP-IDF builds (Arduino as a component). A clean build takes 2 to 9 min. Flash both boards whenever the LoRa packet layout or the `LORA_PSK_HEX` changes (protocol v6, see [docs/protocol.md](docs/protocol.md)).

5. For a first test on the vehicle, add `-D CAN_ALLOW_TX=0` to the receiver build flags. The receiver then listens only and transmits nothing on the bus.

Other build options: `-D UI_LANG_EN` for English OLED texts, `-D ENABLE_BLE=1` in `[env:sender]` for BLE on the sender (remove it to build without BLE), and the environments listed in `platformio.ini` for the sniffer, the W-BUS build and the bench simulator.

Host unit tests need no hardware: `tools/run_native_tests.sh`. The app tests run with `node --test pwa/test/`.

## Documentation

| Topic | Where |
|---|---|
| Task architecture, climate controller, sender and receiver UI, build flags | [docs/firmware.md](docs/firmware.md) |
| LoRa packet format (protocol v6) | [docs/protocol.md](docs/protocol.md) |
| Frequency, TX power, encryption | [docs/radio.md](docs/radio.md) |
| Sleep states, WiFi, current measurements, battery life | [docs/power.md](docs/power.md) |
| Heater control over CAN | [docs/can/webasto.md](docs/can/webasto.md) |
| Vehicle signals, overrun, BAP | [docs/can/komfort.md](docs/can/komfort.md) |
| W-BUS transport and bench simulator | [docs/wbus.md](docs/wbus.md) |
| BLE service, authentication, PWA | [docs/ble-pwa.md](docs/ble-pwa.md) |
| MQTT topics and Home Assistant discovery | [docs/mqtt-ha.md](docs/mqtt-ha.md) |
| Pins, board, CAN module, dashboard case | [docs/hw/](docs/hw/README.md) |
| Planned work and open questions | [docs/ideas.md](docs/ideas.md) |

For Claude Code, two MCP servers read the serial port and capture the CAN bus: [mcp-serial-debug](mcp-serial-debug/README.md) and [mcp-can-capture](mcp-can-capture/README.md). Coding agents start from [CLAUDE.md](CLAUDE.md).

## Safety

You are controlling a fuel-burning heater. Check the wiring, fusing and interlocks yourself, and test somewhere safe.
