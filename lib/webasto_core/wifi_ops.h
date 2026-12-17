#pragma once
// Build without WiFi (-D WEBASTO_NO_WIFI, docs/firmware.md, section Build without WiFi). Pure decisions: which
// BLE ops and provisioning types need WiFi, and whether this build answers them. Host-testable.
#include <stdint.h>

#include "ble_profile.h"
#include "prov.h"

namespace wh {

#ifdef WEBASTO_NO_WIFI
constexpr bool kWifiBuild = false;
#else
constexpr bool kWifiBuild = true;
#endif

// WLAN firmware update, WiFi and MQTT staging, WiFi and MQTT commit.
constexpr bool bleOpNeedsWifi(uint8_t op) {
  return op == ble::OP_UPDATE || op == ble::OP_NET_SET || op == ble::OP_NET_COMMIT;
}

// Payload types of OP_PROV_SET and OP_NET_SET that only WiFi uses.
constexpr bool provTypeNeedsWifi(uint8_t type) { return type == wprov::TypeWifi || type == wprov::TypeMqtt; }

// false: the op is answered FAILED + Unsupported.
constexpr bool bleOpSupported(uint8_t op, bool wifiBuild = kWifiBuild) { return wifiBuild || !bleOpNeedsWifi(op); }
constexpr bool provTypeSupported(uint8_t type, bool wifiBuild = kWifiBuild) {
  return wifiBuild || !provTypeNeedsWifi(type);
}

}  // namespace wh
