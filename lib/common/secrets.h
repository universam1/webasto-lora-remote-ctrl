#pragma once
// Secrets with a fallback. Each getter returns the value from NVS (namespace "sec") when a valid record
// is stored (lib/webasto_core/secrets_codec.h), otherwise the value compiled in from
// include/credentials.h. Nothing writes the NVS records yet. Call from the task that starts the user.
#include <stdint.h>

#include "secrets_codec.h"

namespace secrets {

void loraKey(uint8_t out[wsec::kLoraKeyLen]);
// fallback: the key derived from BLE_PASSPHRASE at build time (kBleKey in include/ble_key.h).
void bleKey(const uint8_t fallback[wsec::kBleKeyLen], uint8_t out[wsec::kBleKeyLen]);

#ifdef ENABLE_MQTT_CONTROL
// WiFi slots and MQTT broker, port, user and password. Static storage, valid for the whole run.
const wsec::NetRecord& net();
#endif

}  // namespace secrets
