#include "secrets.h"

#include <Arduino.h>
#include <Preferences.h>
#include <esp_random.h>

#include "project_config.h"

namespace secrets {
namespace {

constexpr const char* kNamespace = "sec";

template <typename T>
bool load(const char* key, T& rec) {
  Preferences p;
  if (!p.begin(kNamespace, true)) return false;  // namespace missing: nothing stored
  const bool ok = p.getBytesLength(key) == sizeof(T) && p.getBytes(key, &rec, sizeof(T)) == sizeof(T);
  p.end();
  return ok;
}

bool loadKey(const char* key, size_t len, uint8_t* out) {
  wsec::KeyRecord r;
  if (!load(key, r) || !wsec::keyRecordValid(r, len)) return false;
  memcpy(out, r.key, len);
  return true;
}

}  // namespace

// Not set up: a random key for this boot. It matches no other device, so LoRa packets decrypt to
// noise and a normal BLE handshake fails; only the setup window (its own key from the code) gets in.
// Called after the radio stack runs (LoRa and BLE start late in setup), so esp_fill_random has entropy.
void loraKey(uint8_t out[wsec::kLoraKeyLen]) {
  if (loadKey("lora", wsec::kLoraKeyLen, out)) {
    Serial.println("[secrets] LoRa key from NVS");
    return;
  }
  esp_fill_random(out, wsec::kLoraKeyLen);
  Serial.println("[secrets] LoRa key not set up (random until the setup)");
}

void bleKey(uint8_t out[wsec::kBleKeyLen]) {
  if (loadKey("ble", wsec::kBleKeyLen, out)) {
    Serial.println("[secrets] BLE key from NVS");
    return;
  }
  esp_fill_random(out, wsec::kBleKeyLen);
  Serial.println("[secrets] BLE key not set up (random until the setup)");
}

#ifdef ENABLE_MQTT_CONTROL
const wsec::NetRecord& net() {
  static wsec::NetRecord rec;
  static bool done = false;
  if (done) return rec;
  done = true;

  wsec::NetRecord stored;
  if (load("net", stored) && wsec::netRecordValid(stored)) {
    rec = stored;
    Serial.println("[secrets] WiFi and MQTT from NVS");
    return rec;
  }

  memset(&rec, 0, sizeof rec);  // not set up: no WiFi slot and no broker, netTask stays idle
  wsec::finalizeNetRecord(rec);
  Serial.println("[secrets] WiFi and MQTT not set up");
  return rec;
}
#endif

namespace {
template <typename T>
bool store(const char* key, const T& rec) {
  Preferences p;
  if (!p.begin(kNamespace, false)) return false;
  const bool ok = p.putBytes(key, &rec, sizeof(T)) == sizeof(T);
  p.end();
  return ok;
}
}  // namespace

bool storeLoraKey(const uint8_t key[wsec::kLoraKeyLen]) {
  return store("lora", wsec::makeKeyRecord(key, wsec::kLoraKeyLen));
}

bool storeBleKey(const uint8_t key[wsec::kBleKeyLen]) {
  return store("ble", wsec::makeKeyRecord(key, wsec::kBleKeyLen));
}

bool storeNet(const wsec::NetRecord& r) { return store("net", r); }

bool loraKeyStored() {
  uint8_t k[wsec::kLoraKeyLen];
  const bool ok = loadKey("lora", wsec::kLoraKeyLen, k);
  memset(k, 0, sizeof k);
  return ok;
}

bool bleKeyStored() {
  uint8_t k[wsec::kBleKeyLen];
  const bool ok = loadKey("ble", wsec::kBleKeyLen, k);
  memset(k, 0, sizeof k);
  return ok;
}

bool netStored(wsec::NetRecord& out) {
  wsec::NetRecord r;
  if (!load("net", r) || !wsec::netRecordValid(r)) return false;
  out = r;
  return true;
}

bool eraseAll() {
  Preferences p;
  if (!p.begin(kNamespace, false)) return false;
  const bool ok = p.clear();
  p.end();
  return ok;
}

void netBase(bool empty, wsec::NetRecord& out) {
#ifdef ENABLE_MQTT_CONTROL
  if (!empty) {
    out = net();
    return;
  }
#else
  (void)empty;
#endif
  memset(&out, 0, sizeof out);
  wsec::finalizeNetRecord(out);
}

}  // namespace secrets
