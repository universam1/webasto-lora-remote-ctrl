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

// Writers for the provisioning session (lib/common/prov_control.cpp). false = NVS write failed.
bool storeLoraKey(const uint8_t key[wsec::kLoraKeyLen]);
bool storeBleKey(const uint8_t key[wsec::kBleKeyLen]);
bool storeNet(const wsec::NetRecord& r);
bool eraseAll();  // all records of the namespace: the device falls back to the compiled values
// Starting point for a WiFi or MQTT change: the compiled values when compiledOnly (after an erase) or no
// record is stored, else what net() returns. The sender has no WiFi or MQTT values and starts empty.
void netBase(bool compiledOnly, wsec::NetRecord& out);

#ifdef ENABLE_MQTT_CONTROL
// WiFi slots and MQTT broker, port, user and password. Static storage, valid for the whole run.
const wsec::NetRecord& net();
#endif

}  // namespace secrets
