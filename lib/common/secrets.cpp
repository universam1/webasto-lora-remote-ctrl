#include "secrets.h"

#include <Arduino.h>
#include <Preferences.h>
#include <esp_random.h>

#include "project_config.h"

namespace secrets {
namespace {

constexpr const char* kNamespace = "sec";
// The epoch only ever rises: own namespace, so neither eraseAll() nor a new key resets it. A sender that is
// erased and set up again with the same passphrase therefore continues above the receiver's mark.
constexpr const char* kEpochNamespace = "lora";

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
  uint8_t old[wsec::kLoraKeyLen];
  const bool same = loadKey("lora", wsec::kLoraKeyLen, old) && memcmp(old, key, sizeof old) == 0;
  memset(old, 0, sizeof old);
  if (!store("lora", wsec::makeKeyRecord(key, wsec::kLoraKeyLen))) return false;
  if (same) return true;  // same passphrase again: keep the mark, else recorded packets would pass
  Preferences p;
  if (!p.begin(kNamespace, false)) return false;
  if (p.isKey("rxhw")) p.remove("rxhw");
  p.end();
  return true;
}

uint16_t nextLoraEpoch() {
  Preferences p;
  if (!p.begin(kEpochNamespace, false)) {
    Serial.println("[secrets] LoRa epoch: NVS not available, using 1");
    return 1;
  }
  uint16_t e = p.getUShort("epoch", 0);
  if (e == 0xFFFF) {
    Serial.println("[secrets] LoRa epoch exhausted (65535 boots)");
  } else {
    e++;
    p.putUShort("epoch", e);
  }
  p.end();
  return e;
}

uint32_t loraHighWater() {
  Preferences p;
  if (!p.begin(kNamespace, true)) return 0;
  const uint32_t v = p.getULong("rxhw", 0);
  p.end();
  return v;
}

void storeLoraHighWater(uint32_t counter) {
  Preferences p;
  if (!p.begin(kNamespace, false)) return;
  p.putULong("rxhw", counter);
  p.end();
}

bool storeBleKey(const uint8_t key[wsec::kBleKeyLen]) {
  return store("ble", wsec::makeKeyRecord(key, wsec::kBleKeyLen));
}

bool storeNet(const wsec::NetRecord& r) { return store("net", r); }

bool victronKey(uint8_t out[wsec::kVictronKeyLen]) {
  if (loadKey("vic", wsec::kVictronKeyLen, out)) return true;
  memset(out, 0, wsec::kVictronKeyLen);
  return false;
}

bool storeVictronKey(const uint8_t key[wsec::kVictronKeyLen]) {
  return store("vic", wsec::makeKeyRecord(key, wsec::kVictronKeyLen));
}

bool clearVictronKey() {
  Preferences p;
  if (!p.begin(kNamespace, false)) return false;
  const bool ok = !p.isKey("vic") || p.remove("vic");
  p.end();
  return ok;
}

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
  // Loads straight into `out`: no second 800 byte copy on the caller's stack (the display task calls it through
  // fwu::requestMenu). `out` is cleared when nothing valid is stored.
  if (load("net", out) && wsec::netRecordValid(out)) return true;
  memset(&out, 0, sizeof out);
  return false;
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
