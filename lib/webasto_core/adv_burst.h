#pragma once
// Short advertising interval right after BLE starts (ignition, Active) and again when the ignition goes off with no
// client connected (power_policy.h, advBurst), so a phone that scans with a low duty cycle finds the receiver within one
// scan window. It ends with the first connection or after kBurstMs, then the slow interval applies. Pure logic, no
// NimBLE: the owner task asks tick() and applies the interval.
#include <stdint.h>

namespace ble {

// Advertising interval in 0.625 ms units (plus up to 10 ms random delay added by the controller).
constexpr uint16_t kAdvFastMin = 160;  // 100 ms
constexpr uint16_t kAdvFastMax = 176;  // 110 ms
constexpr uint16_t kAdvSlowMin = 1600;  // 1 s
constexpr uint16_t kAdvSlowMax = 1680;
constexpr uint32_t kAdvBurstMs = 60000;

class AdvBurst {
 public:
  void begin(uint32_t now) {
    startMs_ = now;
    fast_ = true;
  }
  bool fast() const { return fast_; }
  // True once, when the burst has ended (first connection or timeout) and the slow interval has to be applied.
  bool tick(uint32_t now, bool connected) {
    if (!fast_) return false;
    // Signed: the caller may pass a `now` read just before begin() (millis() taken before the stack start).
    if (!connected && (int32_t)(now - startMs_) < (int32_t)kAdvBurstMs) return false;
    fast_ = false;
    return true;
  }

 private:
  uint32_t startMs_ = 0;
  bool fast_ = false;
};

}  // namespace ble
