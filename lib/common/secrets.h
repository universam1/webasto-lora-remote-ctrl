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
// A different LoRa key also clears the receiver's replay high-water mark; the same key again keeps it.
bool storeLoraKey(const uint8_t key[wsec::kLoraKeyLen]);
bool storeBleKey(const uint8_t key[wsec::kBleKeyLen]);
bool storeNet(const wsec::NetRecord& r);
// Receiver: key of the Victron SmartSolar MPPT (Instant readout, 16 bytes, NVS key "vic"). victronKey() is false
// when none is stored and zeroes `out`. eraseAll() removes it too.
bool victronKey(uint8_t out[wsec::kVictronKeyLen]);
bool storeVictronKey(const uint8_t key[wsec::kVictronKeyLen]);
bool clearVictronKey();
bool eraseAll();  // all records of the namespace: the device is not set up after the restart
// true when a valid record of that key is stored in NVS.
bool loraKeyStored();
bool bleKeyStored();
// The stored record; false (and `out` zeroed) when none is valid. Both roles.
bool netStored(wsec::NetRecord& out);
// Starting point for a WiFi or MQTT change: empty when `empty` (after an erase in the same window), else what
// net() returns (empty when nothing is stored). The sender has no net() and always starts empty.
void netBase(bool empty, wsec::NetRecord& out);

// LoRa replay protection (docs/radio.md, Replay check).
// Boot counter of this transmitter (namespace "lora", never reset): +1 and stored on every call. Saturates
// at 0xFFFF.
uint16_t nextLoraEpoch();
// Receiver: highest counter (epoch << 16 | seq) of an accepted sender command, 0 = none. Namespace "sec":
// eraseAll() and a different key clear it.
uint32_t loraHighWater();
void storeLoraHighWater(uint32_t counter);

#ifdef ENABLE_MQTT_CONTROL
// WiFi slots and MQTT broker, port, user and password. Static storage, valid for the whole run.
const wsec::NetRecord& net();
#endif

}  // namespace secrets
