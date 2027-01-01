# Webasto ThermoTop C LoRa remote

![Test setup](dev-setup.jpg)

Start and stop the Webasto parking heater of a VW T5.2 from a phone or from a handheld remote. A TTGO LoRa32 board in the van talks to the heater over the vehicle's CAN bus. A second board is the pocket remote with a one-button menu, linked to the van over LoRa. The phone app talks to either board over Bluetooth.

<img src="docs/img/app-overview.png" alt="App overview while heating" width="260"> <img src="docs/img/app-klima.png" alt="App climate session" width="260">

Overview and climate tab while the heater runs. Both screenshots come from demo mode, so the values are sample data.

Install the Android app from `webasto-app.apk` on the latest GitHub release. Build, first start and limits are in [android/app/README.md](android/app/README.md), the board setup in [docs/ble.md](docs/ble.md).

## What it does

- Heat on and heat off from the sender, the app or the receiver's button menu. Over CAN the heater's roof unit chooses the run time.
- Climate sessions: set a target of 10 to 24 °C and a duration of up to 8 h, and the controller starts the heater whenever the interior temperature falls below the target. It keeps a minimum pause of 2 min, backs off after failed starts and stops below a voltage limit.
- Live status over LoRa and BLE: heater phase, power, fuel rate, coolant, interior and outside temperature, starter battery and board battery voltage and error code. BLE also carries the vehicle values read from the CAN bus, such as engine speed, vehicle speed, pedals, doors and fuel level.
- The Android app with history charts, a trip logbook, a climate dial and a demo mode that works without hardware. It follows the phone language (German or English).
- The boards have no WiFi. The phone is the uplink: the app sets the receiver's clock, updates both boards over Bluetooth, relays the status to MQTT and writes finished journeys to Nextcloud. Detail in [docs/mqtt-ha.md](docs/mqtt-ha.md) and [android/app/README.md](android/app/README.md).
- AES-128-CTR encryption on every LoRa packet. BLE has no pairing; the app authenticates with a passphrase and every frame is sealed with AES-GCM.
- Ventilation is not available over CAN. The `receiver_wbus` environment builds the older W-BUS transport.

## Hardware

- Two TTGO LoRa32 SX1276 OLED boards, the 433 MHz variant (PlatformIO board `ttgo-lora32-v1`).
- A CAN transceiver on the receiver: SN65HVD230 on a WCMCU-230 module, 100 kbit/s, tapped at the radio's Quadlock connector (A9 CAN-H, A10 CAN-L, see [docs/can/webasto.md](docs/can/webasto.md)).
- A DS18B20 interior sensor on the receiver.

Pins and schematics are in [docs/hw/](docs/hw/README.md). The board has no 32 kHz crystal, which matters for BLE in light sleep ([docs/power.md](docs/power.md)).

## Quick start

1. Open the folder in VS Code with PlatformIO installed.
2. Flash both boards. A build needs no secrets file.

   ```
   pio run -e sender -t upload
   pio run -e receiver -t upload
   ```

   Both are ESP-IDF builds (Arduino as a component). A clean build takes 2 to 9 min. Flash both boards whenever the LoRa packet layout changes (protocol v7, see [docs/protocol.md](docs/protocol.md)).

3. Set up both boards from the app ([docs/ble.md](docs/ble.md), section Provisioning). Enter one passphrase under Einstellungen, Zugang. On each board open the menu item Einrichten, then in the app card "Gerät einrichten" (the board selected at the top of Einstellungen, associated first) type the 10 character code from the display and send the keys. Both boards get the same LoRa key and BLE key from the passphrase. A board that is not set up uses random keys and reaches nothing.

4. For a first test on the vehicle, add `-D CAN_ALLOW_TX=0` to the receiver build flags. The receiver then listens only and transmits nothing on the bus.

Other build options: `-D UI_LANG_EN` for English OLED texts, `-D ENABLE_BLE=1` in `[env:sender]` for BLE on the sender (remove it to build without BLE), and the environments listed in `platformio.ini` for the sniffer, the W-BUS build and the bench simulator.

Host unit tests need no hardware: `tools/run_native_tests.sh`. The Android tests run in Docker: `android/build.sh` for the protocol and logbook modules, `android/build-app.sh` for the app.

## Documentation

| Topic | Where |
|---|---|
| Task architecture, climate controller, sender and receiver UI, build flags | [docs/firmware.md](docs/firmware.md) |
| LoRa packet format (protocol v7) | [docs/protocol.md](docs/protocol.md) |
| Frequency, TX power, encryption | [docs/radio.md](docs/radio.md) |
| Sleep states, current measurements, battery life | [docs/power.md](docs/power.md) |
| Heater control over CAN | [docs/can/webasto.md](docs/can/webasto.md) |
| Vehicle signals, overrun, BAP | [docs/can/komfort.md](docs/can/komfort.md) |
| W-BUS transport and bench simulator | [docs/wbus.md](docs/wbus.md) |
| BLE service, authentication, Android app | [docs/ble.md](docs/ble.md) |
| Ambient light (third device) | [docs/light.md](docs/light.md) |
| MQTT relay by the app and the Home Assistant entities | [docs/mqtt-ha.md](docs/mqtt-ha.md) |
| Pins, board, CAN module, dashboard case | [docs/hw/](docs/hw/README.md) |
| Planned work and open questions | [docs/ideas.md](docs/ideas.md) |

For Claude Code, two MCP servers read the serial port and capture the CAN bus: [mcp-serial-debug](mcp-serial-debug/README.md) and [mcp-can-capture](mcp-can-capture/README.md). Coding agents start from [CLAUDE.md](CLAUDE.md).

## Safety

You are controlling a fuel-burning heater. Check the wiring, fusing and interlocks yourself, and test somewhere safe.
