#pragma once
// One boot line that names the board, like its BLE name does over the air:
//   [id] role=receiver ble=Webasto-RX-89CA mac=30:ae:a4:37:89:c8 fw=aeec07a-dirty
// All CP2102 boards report USB serial 0001, so the /dev/ttyWEBASTO* aliases follow the USB port,
// not the board. mcp-serial-debug parses this line and warns when a port carries another board.
// mac is the base (eFuse) MAC; the BLE name uses the BT MAC (base + 2) as the firmware does.
#include <Arduino.h>
#include <esp_mac.h>
#include <esp_app_desc.h>
#include <esp_ota_ops.h>

#include "ble_name.h"

inline void printBootId(uint8_t role) {
  uint8_t base[6] = {0};
  uint8_t bt[6] = {0};
  esp_read_mac(base, ESP_MAC_WIFI_STA);
  esp_read_mac(bt, ESP_MAC_BT);
  char ble[ble::kNameLen] = {0};
  ble::makeBleName(ble, sizeof(ble), role, bt);
  const esp_app_desc_t* app = esp_app_get_description();
  Serial.printf("[id] role=%s ble=%s mac=%02x:%02x:%02x:%02x:%02x:%02x fw=%s\n",
                role == ble::RoleSender ? "sender" : "receiver", ble, base[0], base[1], base[2], base[3],
                base[4], base[5], app ? app->version : "?");
}
