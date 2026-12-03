# Arduino 4.0 / ESP-IDF 6.1.1 proof of concept

Not for flashing. Builds with pioarduino; summary and numbers are in docs/ideas.md on main.

- Build: `PLATFORMIO_CORE_DIR=~/.platformio-idf6 pio run -e sender -e receiver` (a separate core dir avoids clashing with the IDF 4.4 packages).
- A clean build stops at `https_server.crt.S` (esp_insights, pulled in by Arduino 4.0). Generate it once from the command in `.pio/build/<env>/build.ninja` and build again.
- `poc/`: minimal Arduino 4.0 sketch with the project libraries.
- `poc_ble/`: the same GATT server with no BLE, esp-nimble-cpp, Arduino BLE on NimBLE and Arduino BLE on Bluedroid, for the flash and RAM comparison.
