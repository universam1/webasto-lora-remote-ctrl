#pragma once
// Secrets from NVS (namespace "sec", records in lib/webasto_core/secrets_codec.h), written by the BLE setup
// (lib/common/prov_control.cpp). Nothing is compiled in. Without a valid record the keys are random for this
// boot and WiFi and MQTT are empty. Call from the task that starts the user.
#include <stdint.h>

#include "secrets_codec.h"

namespace secrets {

void loraKey(uint8_t out[wsec::kLoraKeyLen]);
void bleKey(uint8_t out[wsec::kBleKeyLen]);

// Writers for the provisioning session (lib/common/prov_control.cpp). false = NVS write failed.
bool storeLoraKey(const uint8_t key[wsec::kLoraKeyLen]);
bool storeBleKey(const uint8_t key[wsec::kBleKeyLen]);
bool storeNet(const wsec::NetRecord& r);
bool eraseAll();  // all records of the namespace: the device is not set up after the restart
// true when a valid record of that key is stored in NVS.
bool loraKeyStored();
bool bleKeyStored();
// The stored record; false when none is valid. Both roles.
bool netStored(wsec::NetRecord& out);
// Starting point for a WiFi or MQTT change: empty when `empty` (after an erase in the same window), else what
// net() returns (empty when nothing is stored). The sender has no net() and always starts empty.
void netBase(bool empty, wsec::NetRecord& out);

#ifdef ENABLE_MQTT_CONTROL
// WiFi slots and MQTT broker, port, user and password. Static storage, valid for the whole run.
const wsec::NetRecord& net();
#endif

}  // namespace secrets
