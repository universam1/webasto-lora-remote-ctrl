#pragma once
// Stack sizes in bytes of all tasks, in one place (xTaskCreatePinnedToCore unit on ESP32).
#include <stdint.h>

namespace rt {

// Receiver sizes from the "[rt] stack" watermarks (min free of the stack, logged every 60 s) after boot, WiFi/MQTT,
// a BLE query and a LoRa query, measured on 2026-11-29 with 6144 each. Every cut keeps >= 1.8 KB above the peak.
constexpr uint32_t kStackLora = 4096;  // peak 2252 (two proto::Packet locals + Serial.printf with floats)
constexpr uint32_t kStackCtrl = 6144;  // peak 2744; DS18B20, NVS, history allocation: not cut
constexpr uint32_t kStackUi = 4096;    // peak 1924 (OLED page Strings, U8g2/I2C, serial console line)
constexpr uint32_t kStackBle = 4096;   // peak 1660; NimBLE calls of service()/notify: not cut
constexpr uint32_t kStackBleSender = 4096;  // sender bleTask (same work as the receiver's)
constexpr uint32_t kStackNet = 7168;   // peak 4812 (MQTT connect, discovery JSON, state JSON 2 x 512 B locals)
constexpr uint32_t kStackCan = 3072;   // peak 736: pure decode/FSM logic, no printf, no large locals
constexpr uint32_t kStackWbus = 6144;

}  // namespace rt
