# Webasto LoRa remote

Two TTGO LoRa32 boards (ESP32, SX1276 433 MHz, SSD1306 OLED) control a Webasto heater in a VW T5.2. The sender sends commands over LoRa. The receiver talks to the heater over CAN (default) or W-BUS (`receiver_wbus` environment), reports status back over LoRa, and exposes BLE (Android app) and MQTT (Home Assistant).

## Where the facts are

The code and `docs/` are the only sources of facts. This file holds rules and pointers.

| Touching | Read |
|---|---|
| Tasks, climate controller, sender and receiver UI, build flags | `docs/firmware.md` |
| LoRa packets, `lib/common/protocol.h` | `docs/protocol.md` |
| Frequency, TX power, encryption, PSK | `docs/radio.md` |
| Sleep, wake, WiFi, current measurements, battery life | `docs/power.md` |
| Heater control over CAN, 0x3E5, 0x5D3, bus electricals | `docs/can/webasto.md` |
| Vehicle signals, overrun, BAP, Zuheizer | `docs/can/komfort.md` |
| W-BUS frames, commands, status pages | `docs/wbus.md` |
| BLE service, authentication, Android app | `docs/ble.md` |
| Ambient light (third device, `light` environment) | `docs/light.md` |
| MQTT topics, Home Assistant discovery | `docs/mqtt-ha.md` |
| Pins, board, CAN module, case | `docs/hw/README.md` |
| Planned work and open questions | `docs/ideas.md` |

## Build and test

- Firmware: `pio run -e sender -e receiver`. Other environments are listed in `platformio.ini`.
- Host unit tests, no hardware: `tools/run_native_tests.sh` (optionally `-f test_name`).
- Android app: `android/build.sh` (protocol and logbook tests), `android/build-app.sh` (app tests and APK), both in Docker; see `android/app/README.md`.
- MCP tools for the serial port and the CAN bus: see `mcp-serial-debug/README.md` and `mcp-can-capture/README.md`.

## Rules

- Keep changes minimal. Add no pages, menu items or features that were not asked for.
- Take pin numbers from `include/project_config.h` and `platformio.ini`. Do not hard-code new ones.
- Change the packet layout only together with `kMagicVersion` in `lib/common/protocol.h`, and flash sender and receiver together. There is no backward compatibility.
- Parse W-BUS frames defensively. Heater firmware differs and a desync must recover.
- Keep loops non-blocking. No long `delay()` while the heater runs.
- The boards are 433 MHz variants. Other bands give no reception (RSSI -157).
- Secrets (LoRa key, BLE key, passphrase, WiFi, MQTT) live only in NVS, set by the BLE setup. Never compile them into the firmware and never commit them.
- The firmware version comes from the git tag `vX.Y.Z` (`tools/fw_version.py`). Do not edit a version in the code. Tag a release following SemVer: patch for a fix, minor for a new feature or a visible behaviour change, major for an incompatible change such as a new `kMagicVersion`. Tag only when the user asks.

## Documentation

- Update the existing doc that owns the fact. Create a new file only when asked.
- Write current facts. Leave out history, session notes and "we first tried". A rejected approach gets one row in the "Disproved, do not retry" table of its doc.
- Plans and open questions go into `docs/ideas.md`, not into reference docs.
- When a fact changes, edit the sentence that states it. Do not append a correction at the end.
- Run the `humanizer` skill on prose before finishing a doc change.
- `README.md` is the showcase. It keeps the images and the app description, and sends detail to `docs/`.
