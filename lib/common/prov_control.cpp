#if defined(ENABLE_BLE) && ENABLE_BLE

#include "prov_control.h"

#include <Arduino.h>
#include <esp_system.h>

#include <atomic>

#include "../webasto_core/heater_types.h"
#include "../webasto_core/wifi_ops.h"
#include "ble_crypto.h"
#include "fw_update.h"
#include "secrets.h"

namespace prov {
namespace {

constexpr uint32_t kRequestMaxAgeMs = 5000;
constexpr uint32_t kRestartDelayMs = 1500;  // lets the COMMIT result leave before the reboot
constexpr uint8_t kOk = (uint8_t)wh::CmdResult::Ok;
constexpr uint8_t kBad = (uint8_t)wh::CmdResult::Unsupported;  // malformed or unknown
constexpr uint8_t kFailed = (uint8_t)wh::CmdResult::NotAdopted;  // nothing to commit, or the NVS write failed

std::atomic<uint32_t> g_requestMs{0};  // 0 = none
std::atomic<bool> g_serialCode{false};  // print the next code to the serial port
std::atomic<bool> g_open{false};
std::atomic<bool> g_button{false};    // the pending request wants a window without a code
std::atomic<uint32_t> g_endMs{0};
std::atomic<uint32_t> g_seq{0};  // seqlock around g_code
char g_code[wprov::kCodeLen + 1] = {0};

// Owner task only.
wprov::Window g_window;
struct Pending {
  bool lora = false, ble = false, net = false, erase = false;
  uint8_t loraKey[wsec::kLoraKeyLen];
  uint8_t bleKey[wsec::kBleKeyLen];
  wsec::NetRecord netRec;
  void clear() {
    memset(loraKey, 0, sizeof loraKey);
    memset(bleKey, 0, sizeof bleKey);
    memset(&netRec, 0, sizeof netRec);
    lora = ble = net = erase = false;
  }
} g_pending;
bool g_restart = false;
uint32_t g_restartAt = 0;

void publishCode(const char* code) {
  g_seq.fetch_add(1);  // odd: being written
  memcpy(g_code, code, sizeof g_code);
  g_seq.fetch_add(1);
}

void closeWindow(BleServer& ble) {
  ble.closeProvisioning();
  g_window.close();
  g_open.store(false);
  g_pending.clear();
}

// WiFi and MQTT edits start from what the device uses now (or from the compiled values after a CLEAR). The apply
// functions change the record only when the whole payload is valid, so a rejected payload leaves it untouched.
template <typename Apply>
uint8_t editNet(Apply apply, const uint8_t* p, size_t len) {
  const bool wasPending = g_pending.net;
  if (!wasPending) secrets::netBase(g_pending.erase, g_pending.netRec);
  if (!apply(g_pending.netRec, p, len)) return kBad;
  g_pending.net = true;
  return kOk;
}

uint8_t commit() {
  if (!g_pending.erase && !g_pending.lora && !g_pending.ble && !g_pending.net) return kFailed;
  bool ok = true;
  if (g_pending.erase) ok &= secrets::eraseAll();
  if (g_pending.lora) ok &= secrets::storeLoraKey(g_pending.loraKey);
  if (g_pending.ble) ok &= secrets::storeBleKey(g_pending.bleKey);
  if (g_pending.net) ok &= secrets::storeNet(g_pending.netRec);
  Serial.printf("[prov] commit %s (erase=%d lora=%d ble=%d net=%d)\n", ok ? "ok" : "FAILED", g_pending.erase,
                g_pending.lora, g_pending.ble, g_pending.net);
  if (!ok) return kFailed;
  g_restart = true;
  g_restartAt = millis() + kRestartDelayMs;
  return kOk;
}

}  // namespace

void request(bool serialCode) {
  const uint32_t now = millis();
  g_serialCode.store(serialCode);
  g_requestMs.store(now ? now : 1);
}

void requestButton() {
  g_button.store(true);
  request(false);
}

bool active() { return g_open.load(); }

bool displayText(char code[wprov::kCodeLen + 1], uint32_t& remainingMs) {
  for (int tries = 0; tries < 3; ++tries) {
    const uint32_t s0 = g_seq.load();
    if (s0 & 1u) continue;
    if (!g_open.load()) return false;
    memcpy(code, g_code, sizeof g_code);
    const uint32_t end = g_endMs.load();
    if (g_seq.load() != s0) continue;
    const int32_t left = (int32_t)(end - millis());
    remainingMs = left > 0 ? (uint32_t)left : 0;
    return true;
  }
  return false;
}

void service(BleServer& ble, uint32_t now) {
  if (g_restart && (int32_t)(now - g_restartAt) >= 0) {
    fwu::markValid();  // a planned restart must not roll back a fresh image
    Serial.println("[prov] restart");
    Serial.flush();
    esp_restart();
  }
  if (g_open.load()) {
    if (!g_window.isOpen(now) || !ble.provisioning()) {
      Serial.println("[prov] window closed");
      closeWindow(ble);
    } else if (g_requestMs.load() != 0) {
      // A second request while the window is open: no new window, the serial console gets the code again.
      g_requestMs.store(0);
      if (g_serialCode.exchange(false)) {
        char code[wprov::kCodeLen + 1];
        uint32_t left = 0;
        if (displayText(code, left)) {
          Serial.printf("[prov] setup code %s, window still open for %u s\n", code, (unsigned)(left / 1000));
          memset(code, 0, sizeof code);
        }
      }
    }
    return;
  }
  const uint32_t req = g_requestMs.load();
  if (req == 0) return;
  // Signed: a request made after `now` was taken (same loop as service()) is not old.
  if ((int32_t)(now - req) > (int32_t)kRequestMaxAgeMs) {
    g_requestMs.store(0);
    if (g_serialCode.exchange(false)) Serial.println("[prov] request dropped, BLE is not running (the receiver sleeps: reset it or press the button)");
    return;
  }
  if (!ble.running()) return;  // BLE is still coming up, try again next tick
  g_requestMs.store(0);

  if (g_button.exchange(false)) {
    g_pending.clear();
    ble.openProvisioningEcdh();
    g_window.open(now);
    g_endMs.store(now + wprov::kWindowMs);
    g_open.store(true);
    Serial.println("[prov] window open (button)");
    return;
  }

  uint8_t rnd[wprov::kCodeLen];
  esp_fill_random(rnd, sizeof rnd);
  char code[wprov::kCodeLen + 1];
  wprov::makeCode(rnd, code);
  memset(rnd, 0, sizeof rnd);
  uint8_t kp[ble::auth::kKeyLen];
  if (!ble::auth::deriveProvKey(code, kp)) {
    Serial.println("[prov] key derivation failed");
    return;
  }
  g_pending.clear();
  ble.openProvisioning(kp);
  memset(kp, 0, sizeof kp);
  g_window.open(now);
  publishCode(code);
  g_endMs.store(now + wprov::kWindowMs);
  g_open.store(true);
  if (g_serialCode.exchange(false)) {
    // Serial only: USB access is physical access. Serial.printf does not reach the BLE log.
    Serial.printf("[prov] setup code %s, window open for %u s\n", code, (unsigned)(wprov::kWindowMs / 1000));
  } else {
    Serial.println("[prov] window open, the code is on the display");
  }
  memset(code, 0, sizeof code);
}

uint8_t handle(uint8_t op, const uint8_t* args, size_t n) {
  switch (op) {
    case ble::OP_PROV_CLEAR:
      if (n != 0) return kBad;
      g_pending.clear();
      g_pending.erase = true;
      return kOk;
    case ble::OP_PROV_COMMIT:
      if (n != 0) return kBad;
      return commit();
    case ble::OP_PROV_SET: {
      if (n < 1) return kBad;
      const uint8_t type = args[0];
      const uint8_t* p = args + 1;
      const size_t len = n - 1;
      switch (type) {
        case wprov::TypeLora:
          if (!wprov::parseKey(p, len, wsec::kLoraKeyLen, g_pending.loraKey)) return kBad;
          g_pending.lora = true;
          return kOk;
        case wprov::TypeBle:
          if (!wprov::parseKey(p, len, wsec::kBleKeyLen, g_pending.bleKey)) return kBad;
          g_pending.ble = true;
          return kOk;
        case wprov::TypeWifi:
          if (!wh::provTypeSupported(type)) return kBad;
          return editNet(wprov::applyWifi, p, len);
        case wprov::TypeMqtt:
          if (!wh::provTypeSupported(type)) return kBad;
          return editNet(wprov::applyMqtt, p, len);
        default:
          return kBad;
      }
    }
    default:
      return kBad;
  }
}

namespace {
constexpr uint32_t kNetStageMs = 60000;
bool g_netPending = false;
uint32_t g_netStartMs = 0;
wsec::NetRecord g_netRec;
}  // namespace

uint8_t handleNet(uint8_t op, const uint8_t* args, size_t n) {
  const uint32_t now = millis();
  if (g_netPending && (uint32_t)(now - g_netStartMs) > kNetStageMs) {
    g_netPending = false;  // an abandoned change must not land with a later one
    memset(&g_netRec, 0, sizeof g_netRec);
  }
  if (g_open.load() || g_restart) return (uint8_t)wh::CmdResult::Busy;  // setup window or restart pending
  switch (op) {
    case ble::OP_NET_SET: {
      if (n < 1) return kBad;
      const uint8_t type = args[0];
      if (type != wprov::TypeWifi && type != wprov::TypeMqtt) return kBad;  // keys only in the setup window
      if (!wh::provTypeSupported(type)) return kBad;
      if (!g_netPending) {
        secrets::netBase(false, g_netRec);  // start from what the device uses now
        g_netStartMs = now;
      }
      const bool ok = type == wprov::TypeWifi ? wprov::applyWifi(g_netRec, args + 1, n - 1)
                                              : wprov::applyMqtt(g_netRec, args + 1, n - 1);
      if (!ok) return kBad;
      g_netPending = true;
      return kOk;
    }
    case ble::OP_NET_COMMIT: {
      if (n != 0) return kBad;
      if (!g_netPending) return kFailed;
      if (fwu::blocked()) return (uint8_t)wh::CmdResult::Busy;  // the restart would cut a running heater job
      const bool ok = secrets::storeNet(g_netRec);
      Serial.printf("[prov] net change %s\n", ok ? "stored" : "FAILED");
      g_netPending = false;
      memset(&g_netRec, 0, sizeof g_netRec);
      if (!ok) return kFailed;
      g_restart = true;
      g_restartAt = millis() + kRestartDelayMs;
      return kOk;
    }
    default:
      return kBad;
  }
}

}  // namespace prov

#endif  // ENABLE_BLE
