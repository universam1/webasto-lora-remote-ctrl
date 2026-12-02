#pragma once
// Provisioning of the secrets over BLE (docs/ideas.md, "Secrets in NVS"). Pure logic, host-testable.
// A menu item opens a window of kWindowMs on the device and shows a code on its display. While the window is open
// the BLE handshake uses a key derived from that code, and only then the provisioning ops are accepted.
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include "secrets_codec.h"

namespace wprov {

constexpr size_t kCodeLen = 10;            // 50 bits: an offline guess of a recorded handshake is not feasible
constexpr uint32_t kWindowMs = 120000;
constexpr uint32_t kProvIter = 4000;       // PBKDF2 iterations for the code key
constexpr const char* kProvSalt = "webasto-prov-v1";

// Payload types of the set operation: [type u8][payload]
enum Type : uint8_t { TypeLora = 1, TypeBle = 2, TypeWifi = 3, TypeMqtt = 4 };

// Code characters without 0, 1, I and O, easy to read on the display and to type.
inline void makeCode(const uint8_t rnd[kCodeLen], char out[kCodeLen + 1]) {
  static const char kAlpha[] = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  for (size_t i = 0; i < kCodeLen; ++i) out[i] = kAlpha[rnd[i] & 31];
  out[kCodeLen] = 0;
}

class Window {
 public:
  void open(uint32_t now) {
    open_ = true;
    start_ = now;
  }
  void close() { open_ = false; }
  bool isOpen(uint32_t now) {
    if (open_ && (uint32_t)(now - start_) >= kWindowMs) open_ = false;
    return open_;
  }
  uint32_t remainingMs(uint32_t now) {
    return isOpen(now) ? kWindowMs - (uint32_t)(now - start_) : 0;
  }

 private:
  bool open_ = false;
  uint32_t start_ = 0;
};

struct Reader {
  const uint8_t* p;
  size_t n;
  size_t i = 0;
  bool ok = true;
  Reader(const uint8_t* d, size_t len) : p(d), n(len) {}
  uint8_t u8() {
    if (i >= n) {
      ok = false;
      return 0;
    }
    return p[i++];
  }
  uint16_t u16() {
    const uint16_t lo = u8();
    const uint16_t hi = u8();
    return (uint16_t)(lo | (hi << 8));
  }
  // [len u8][bytes]: must fit dst with its terminating NUL.
  bool str(char* dst, size_t cap) {
    const uint8_t l = u8();
    if (!ok || l >= cap || i + l > n) {
      ok = false;
      return false;
    }
    memcpy(dst, p + i, l);
    dst[l] = 0;
    i += l;
    return true;
  }
  bool done() const { return ok && i == n; }
};

// A key payload is exactly `len` raw bytes and not all zero.
inline bool parseKey(const uint8_t* d, size_t n, size_t len, uint8_t* out) {
  if (!d || n != len) return false;
  bool any = false;
  for (size_t i = 0; i < len; ++i) any |= d[i] != 0;
  if (!any) return false;
  memcpy(out, d, len);
  return true;
}

// Wifi payload: [slot u8][ssid][user][password][anonymousId], each [len u8][bytes]. An empty ssid disables the slot.
inline bool applyWifi(wsec::NetRecord& r, const uint8_t* d, size_t n) {
  Reader rd(d, n);
  const uint8_t slot = rd.u8();
  wsec::WifiSlot w;
  memset(&w, 0, sizeof w);
  rd.str(w.ssid, sizeof w.ssid);
  rd.str(w.user, sizeof w.user);
  rd.str(w.password, sizeof w.password);
  rd.str(w.anonymousId, sizeof w.anonymousId);
  if (!rd.done() || slot >= wsec::kWifiSlots) return false;
  r.wifi[slot] = w;
  wsec::finalizeNetRecord(r);
  return true;
}

// Mqtt payload: [port u16 LE][broker][user][password], each string [len u8][bytes].
inline bool applyMqtt(wsec::NetRecord& r, const uint8_t* d, size_t n) {
  Reader rd(d, n);
  const uint16_t port = rd.u16();
  char broker[sizeof r.broker], user[sizeof r.mqttUser], pass[sizeof r.mqttPassword];
  rd.str(broker, sizeof broker);
  rd.str(user, sizeof user);
  rd.str(pass, sizeof pass);
  if (!rd.done() || port == 0 || broker[0] == 0) return false;
  r.mqttPort = port;
  memcpy(r.broker, broker, sizeof broker);
  memcpy(r.mqttUser, user, sizeof user);
  memcpy(r.mqttPassword, pass, sizeof pass);
  wsec::finalizeNetRecord(r);
  return true;
}

}  // namespace wprov
