#pragma once
// Stack sizes in bytes of all tasks, in one place (xTaskCreatePinnedToCore unit on ESP32).
#include <stdint.h>

namespace rt {

// Receiver sizes from the "[rt] stack" watermarks (min free of the stack, logged every 60 s) after boot, WiFi/MQTT,
// a BLE query and a LoRa query (incl. a TX power auto step). Every cut keeps about 2 KB
// above the highest peak seen.
constexpr uint32_t kStackLora = 5120;  // peak 2936 (two proto::Packet locals, crypto, Serial.printf with floats)
constexpr uint32_t kStackCtrl = 6144;  // peak 2744; DS18B20, NVS, history log: not cut
constexpr uint32_t kStackUi = 4096;    // peak 2496 (OLED page Strings, U8g2/I2C, serial console line, fwu::requestMenu)
constexpr uint32_t kStackBle = 8192;   // peak 1660; NimBLE calls of service()/notify: not cut
constexpr uint32_t kStackBleSender = 8192;  // sender bleTask (same work as the receiver's)
constexpr uint32_t kStackBulk = 4096;  // bulk transfer task (only while a transfer is open); watermark not measured
constexpr uint32_t kStackBulkOta = 8192;  // same task for an update: inflate, PSA hash, esp_ota_end (image verify); not measured
constexpr uint32_t kStackNet = 7168;   // peak 5092 with 2 x 512 B state JSON locals, about 5600 with 2 x 768 B (not measured)
constexpr uint32_t kStackCan = 3072;   // peak 956: pure decode/FSM logic, no printf, no large locals
constexpr uint32_t kStackWbus = 6144;

}  // namespace rt
