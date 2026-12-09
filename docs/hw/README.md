# Hardware references

## Board

TTGO LoRa32 SX1276 OLED V1.0 (ESP32, SX1276 LoRa, 0.96 inch SSD1306 128x64 I2C OLED), PlatformIO board `ttgo-lora32-v1`. This is the 433 MHz variant: the antenna is tuned for 433 MHz, and at 868 or 915 MHz it receives nothing (RSSI -157 dBm). The crystal is 26 MHz. Both boards carry a 16 MB GigaDevice flash (JEDEC 0xC8 0x4018, read with `esptool.py flash_id`), not the 4 MB of the PlatformIO board definition; `platformio.ini` sets `board_upload.flash_size = 16MB`. There is no 32 kHz crystal, which matters for BLE in light sleep (`docs/power.md`). Pinout overview: [Maker Advisor review](https://makeradvisor.com/esp32-sx1276-lora-ssd1306-oled), local copy `ttgo-lora32-sx1276-oled-pinout.png`.

All pins are defined in `include/project_config.h` with `#ifndef`, so a build flag (`-D LORA_RST=...`) overrides them. Application code takes pin numbers from there and never hard-codes them. If another board revision differs, change them there.

## Pin map

| Function | Signal | GPIO | Notes |
| --- | --- | --- | --- |
| LoRa SPI | SCK | 5 | `LORA_SCK` |
| LoRa SPI | MISO | 19 | `LORA_MISO` |
| LoRa SPI | MOSI | 27 | `LORA_MOSI` |
| LoRa SPI | CS | 18 | `LORA_CS` |
| LoRa | RST | 14 | `LORA_RST` |
| LoRa | DIO0 | 26 | `LORA_DIO0`, RxDone and TxDone interrupt. GPIO26 is RTC capable, so DIO0 can wake the ESP32 from sleep (`docs/power.md`). |
| OLED I2C | SDA | 4 | `OLED_SDA` |
| OLED I2C | SCL | 15 | `OLED_SCL` |
| OLED | RST | 16 | `OLED_RST`. GPIO16 is therefore not available as a W-BUS pin. |
| Status LED | LED | 2 | `STATUS_LED_PIN` = `LED_BUILTIN`, the onboard red LED |
| Menu button | BOOT | 0 | `MENU_BUTTON_PIN`, active low. Debounce 20 ms, long press 800 ms, menu closes after 10 s without input. With the menu hidden a short press requests the next page and a long press opens the menu. |

Receiver only, in the CAN build (default):

| Function | Signal | GPIO | Notes |
| --- | --- | --- | --- |
| CAN (SN65HVD230) | TX (CTX) | 32 | `CAN_TX_PIN` |
| CAN (SN65HVD230) | RX (CRX) | 33 | `CAN_RX_PIN`. The default is 25; `[env:receiver]` sets 33. GPIO33 sits on the left header between GPIO32 and GPIO25 and is labelled XTAL32 on the pinout, a pin that is free because no 32 kHz crystal is fitted. GPIO33 is RTC capable, so a dominant level on it wakes the receiver from Sleep (`docs/power.md`). |
| CAN (SN65HVD230) | Rs | 25 | `CAN_RS_PIN`. The default is -1 (Rs not wired); `[env:receiver]` sets 25. High is standby (listen only), low is normal mode. Bus electricals and the CTX pull-up are in `docs/can/webasto.md`. |
| DS18B20 interior sensor | data | 13 | `DS18B20_PIN`, with a 4.7 kOhm pull-up to 3.3 V. The pin must be able to output, so GPIO34 to 39 (input only) do not work. |

Receiver only, in the W-BUS build (`receiver_wbus`):

| Function | Signal | GPIO | Notes |
| --- | --- | --- | --- |
| W-BUS UART (`Serial2`) | TX | 17 | `WBUS_TX_PIN` |
| W-BUS UART (`Serial2`) | RX | 25 | `WBUS_RX_PIN`, the same pin as Rs in the CAN build. Details in `docs/wbus.md`. |

Both roles:

| Function | Signal | GPIO | Notes |
| --- | --- | --- | --- |
| Remote cell voltage | VBAT ADC | 35 | `VBAT_ADC_PIN`, sender only: the cell of the remote control, not one of the two car batteries. The receiver does not measure it. The board has no battery divider on GPIO35, so the pin is free. Build an external divider from the cell to GND (for example 2 x 220 kOhm, ratio 2.0 in `VBAT_DIVIDER_RATIO`) with 100 nF from the pin to GND. Only ADC1 pins (GPIO32 to 39) work, because ADC2 is blocked while WiFi is on. `VBAT_CALIBRATION` trims the divider tolerance. |

The external ESP32 Dev Module used as the W-BUS simulator is wired in `docs/wbus.md`.

## Files

| File | What it is |
| --- | --- |
| `ttgo-lora32-sx1276-oled-pinout.png` | Pinout of the board we use, TTGO LoRa32 SX1276 OLED (LoRa RST 14, DIO0 26, OLED 4/15/16, LED 2). Matches `include/project_config.h`. |
| `wcmcu-230-schematic.png` | WCMCU-230 CAN module (SN65HVD230): Rs (pin 8) to GND through R1 = 10 kOhm, R2 = 120 Ohm across CANH/CANL. R2 is removed on our module, see `docs/can/webasto.md`. |
| `OTHER-BOARD-ttgo-t3-v1.6-schematic.pdf` | Not our board. Schematic of the TTGO T3 V1.6 (ESP32-PICO-D4, SD slot, LoRa RESET on IO23). Kept for reference only; do not take pin numbers from it. |
| `TTGO-LoRa32V10.webp` | Top view of the receiver board, used to measure OLED, buttons and USB for the dash case. |
| `T5_dashboard.webp` | VW T5.2 GP dashboard with the two switch blocks; the receiver case goes into the left block, lower row. |
| `case/` | 3D-printable receiver dash case (FreeCAD script, `.FCStd`, STLs). Design notes for later changes in `case/README.md`. |

Open items: see [ideas](../ideas.md).
