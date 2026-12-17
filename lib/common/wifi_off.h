#pragma once
// Build without WiFi (-D WEBASTO_NO_WIFI, docs/firmware.md): one boot line that shows the WiFi driver is not
// initialised. esp_wifi_get_mode is a weak reference, so asking does not link the WiFi driver into the image:
// not linked says so, linked must answer ESP_ERR_WIFI_NOT_INIT.
#ifdef WEBASTO_NO_WIFI
#include <Arduino.h>
#include <esp_err.h>
#include <esp_wifi_types.h>

extern "C" esp_err_t esp_wifi_get_mode(wifi_mode_t* mode) __attribute__((weak));

namespace wifioff {

inline void logRadio() {
  if (&esp_wifi_get_mode == nullptr) {
    Serial.println("[radio] WiFi off (WEBASTO_NO_WIFI), esp_wifi_get_mode not linked");
    return;
  }
  wifi_mode_t mode = WIFI_MODE_NULL;
  Serial.printf("[radio] WiFi off (WEBASTO_NO_WIFI), esp_wifi_get_mode=%s\n", esp_err_to_name(esp_wifi_get_mode(&mode)));
}

}  // namespace wifioff
#endif
