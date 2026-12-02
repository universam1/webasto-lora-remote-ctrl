#include "secrets.h"

#include <Arduino.h>
#include <Preferences.h>

#include "project_config.h"
#include "psk_hex.h"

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

void loraKey(uint8_t out[wsec::kLoraKeyLen]) {
  if (loadKey("lora", wsec::kLoraKeyLen, out)) {
    Serial.println("[secrets] LoRa key from NVS");
    return;
  }
  if (!wh::parsePskHex(LORA_PSK_HEX, out)) {  // the build already refuses an invalid value
    memset(out, 0, wsec::kLoraKeyLen);
    Serial.println("[secrets] LORA_PSK_HEX invalid");
    return;
  }
  Serial.println("[secrets] LoRa key from the build");
}

void bleKey(const uint8_t fallback[wsec::kBleKeyLen], uint8_t out[wsec::kBleKeyLen]) {
  if (loadKey("ble", wsec::kBleKeyLen, out)) {
    Serial.println("[secrets] BLE key from NVS");
    return;
  }
  memcpy(out, fallback, wsec::kBleKeyLen);
  Serial.println("[secrets] BLE key from the build");
}

#ifdef ENABLE_MQTT_CONTROL
namespace {
bool fillCompiled(wsec::NetRecord& rec) {
  memset(&rec, 0, sizeof rec);
  bool ok = true;
  ok &= wsec::setStr(rec.wifi[0].ssid, sizeof rec.wifi[0].ssid, MQTT_WIFI_SSID);
  ok &= wsec::setStr(rec.wifi[0].user, sizeof rec.wifi[0].user, MQTT_WIFI_USERNAME);
  ok &= wsec::setStr(rec.wifi[0].password, sizeof rec.wifi[0].password, MQTT_WIFI_PASSWORD);
  ok &= wsec::setStr(rec.wifi[0].anonymousId, sizeof rec.wifi[0].anonymousId, MQTT_WIFI_ANONYMOUS_ID);
  ok &= wsec::setStr(rec.wifi[1].ssid, sizeof rec.wifi[1].ssid, WIFI_PSK1_SSID);
  ok &= wsec::setStr(rec.wifi[1].password, sizeof rec.wifi[1].password, WIFI_PSK1_PASSWORD);
  ok &= wsec::setStr(rec.wifi[2].ssid, sizeof rec.wifi[2].ssid, WIFI_PSK2_SSID);
  ok &= wsec::setStr(rec.wifi[2].password, sizeof rec.wifi[2].password, WIFI_PSK2_PASSWORD);
  ok &= wsec::setStr(rec.broker, sizeof rec.broker, MQTT_BROKER);
  ok &= wsec::setStr(rec.mqttUser, sizeof rec.mqttUser, MQTT_USERNAME);
  ok &= wsec::setStr(rec.mqttPassword, sizeof rec.mqttPassword, MQTT_PASSWORD);
  rec.mqttPort = MQTT_PORT;
  return ok;
}
}  // namespace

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

  const bool ok = fillCompiled(rec);
  Serial.printf("[secrets] WiFi and MQTT from the build%s\n", ok ? "" : " (a value was cut to fit)");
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

void netBase(bool compiledOnly, wsec::NetRecord& out) {
#ifdef ENABLE_MQTT_CONTROL
  if (compiledOnly) {
    memset(&out, 0, sizeof out);
    fillCompiled(out);
    wsec::finalizeNetRecord(out);
  } else {
    out = net();
  }
#else
  (void)compiledOnly;
  memset(&out, 0, sizeof out);
  wsec::finalizeNetRecord(out);
#endif
}

}  // namespace secrets
