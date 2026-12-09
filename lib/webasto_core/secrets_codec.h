#pragma once
// Secrets stored in NVS (namespace "sec"): record layout, checksum and validity. Host-testable, no
// Arduino includes. The device reads a record only when magic, version, length and CRC-32 match,
// otherwise it counts as not set up (lib/common/secrets.cpp).
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include "wifi_select.h"

namespace wsec {

constexpr uint32_t kMagic = 0x43455357u;  // "WSEC"
constexpr uint8_t kVersion = 1;
constexpr size_t kLoraKeyLen = 16;
constexpr size_t kBleKeyLen = 32;
constexpr size_t kVictronKeyLen = 16;  // Victron Instant readout key, stored as a KeyRecord
constexpr size_t kWifiSlots = 3;  // slot 0 is the WPA2-Enterprise (PEAP) network, 1 and 2 are WPA2-PSK

// One key: the LoRa pre-shared key (16 bytes) or the BLE key K (32 bytes, derived from the passphrase).
struct KeyRecord {
  uint32_t magic;
  uint8_t version;
  uint8_t len;  // 16 or 32
  uint8_t reserved[2];
  uint8_t key[kBleKeyLen];
  uint32_t crc;  // CRC-32 over all bytes before this field
};
static_assert(sizeof(KeyRecord) == 44, "KeyRecord layout");

inline uint32_t keyRecordCrc(const KeyRecord& r) { return wsel::crc32(&r, offsetof(KeyRecord, crc)); }

inline KeyRecord makeKeyRecord(const uint8_t* key, size_t len) {
  KeyRecord r;
  memset(&r, 0, sizeof r);
  r.magic = kMagic;
  r.version = kVersion;
  if (key && (len == kLoraKeyLen || len == kBleKeyLen)) {
    r.len = (uint8_t)len;
    memcpy(r.key, key, len);
  }
  r.crc = keyRecordCrc(r);
  return r;
}

// An all-zero key is never accepted: it is what a failed write or an erased flash looks like.
inline bool keyRecordValid(const KeyRecord& r, size_t expectedLen) {
  if (r.magic != kMagic || r.version != kVersion || r.len != expectedLen || r.crc != keyRecordCrc(r)) return false;
  for (size_t i = 0; i < expectedLen; ++i)
    if (r.key[i]) return true;
  return false;
}

struct WifiSlot {
  char ssid[33];
  char user[65];  // PEAP only
  char password[65];
  char anonymousId[33];  // PEAP only
};

// WiFi and MQTT values of the receiver. Empty ssid = slot unused.
struct NetRecord {
  uint32_t magic;
  uint8_t version;
  uint8_t reserved[3];
  WifiSlot wifi[kWifiSlots];
  uint16_t mqttPort;
  uint8_t pad[2];
  char broker[65];
  char mqttUser[65];
  char mqttPassword[65];
  uint32_t crc;  // CRC-32 over all bytes before this field
};

inline uint32_t netRecordCrc(const NetRecord& r) { return wsel::crc32(&r, offsetof(NetRecord, crc)); }

// Copies src into a char array of capacity cap. false (dst holds the cut string) when it does not fit.
inline bool setStr(char* dst, size_t cap, const char* src) {
  if (!dst || cap == 0) return false;
  const size_t n = src ? strlen(src) : 0;
  const size_t k = n < cap ? n : cap - 1;
  if (k) memcpy(dst, src, k);
  dst[k] = 0;
  return n < cap;
}

inline void finalizeNetRecord(NetRecord& r) {
  r.magic = kMagic;
  r.version = kVersion;
  r.crc = netRecordCrc(r);
}

inline bool terminated(const char* s, size_t cap) { return memchr(s, 0, cap) != nullptr; }

inline bool netRecordValid(const NetRecord& r) {
  if (r.magic != kMagic || r.version != kVersion || r.crc != netRecordCrc(r)) return false;
  for (size_t i = 0; i < kWifiSlots; ++i) {
    const WifiSlot& w = r.wifi[i];
    if (!terminated(w.ssid, sizeof w.ssid) || !terminated(w.user, sizeof w.user) ||
        !terminated(w.password, sizeof w.password) || !terminated(w.anonymousId, sizeof w.anonymousId))
      return false;
  }
  return terminated(r.broker, sizeof r.broker) && terminated(r.mqttUser, sizeof r.mqttUser) &&
         terminated(r.mqttPassword, sizeof r.mqttPassword);
}

}  // namespace wsec
