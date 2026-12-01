# Hardware references

| File | What it is |
| --- | --- |
| `ttgo-lora32-sx1276-oled-pinout.png` | Pinout of the board we use, TTGO LoRa32 SX1276 OLED (LoRa RST 14, DIO0 26, OLED 4/15/16, LED 2). Matches `include/project_config.h`. |
| `wcmcu-230-schematic.png` | WCMCU-230 CAN module (SN65HVD230): Rs (pin 8) to GND through R1 = 10 kOhm, R2 = 120 Ohm across CANH/CANL. **R2 is removed on our module** (2026-11-30), see `docs/can-t5-webasto.md`. |
| `OTHER-BOARD-ttgo-t3-v1.6-schematic.pdf` | **Not our board.** Schematic of the TTGO T3 V1.6 (ESP32-PICO-D4, SD slot, LoRa RESET on IO23). Kept for reference only; do not take pin numbers from it. |
| `TTGO-LoRa32V10.webp` | Top view of the receiver board, used to measure OLED, buttons and USB for the dash case. |
| `T5_dashboard.webp` | VW T5.2 GP dashboard with the two switch blocks; the receiver case goes into the left block, lower row. |
| `case/` | 3D-printable receiver dash case (FreeCAD script, `.FCStd`, STLs). Design notes for later changes in `case/README.md`. |
