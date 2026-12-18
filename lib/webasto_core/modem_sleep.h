#pragma once
// Receiver: when the classic ESP32 BT controller may use modem sleep (ORIG mode, main crystal as sleep clock). In modem
// sleep the controller releases its APB lock between radio events, so the power manager can lower the CPU clock. It
// stays off while the advertising burst runs, while a bulk transfer is open and for kModemSleepHoldMs after a connect
// or disconnect, because with modem sleep on about 1 in 4 quick reconnects failed in the handshake (docs/power.md).
// Pure logic, no NimBLE.
#include <stdint.h>

namespace ble {

constexpr uint32_t kModemSleepHoldMs = 30000;

// lastLinkChangeMs: millis() of the last connect, disconnect or stack start.
inline bool modemSleepAllowed(uint32_t now, bool burstFast, bool bulkOpen, uint32_t lastLinkChangeMs) {
  return !burstFast && !bulkOpen && (uint32_t)(now - lastLinkChangeMs) >= kModemSleepHoldMs;
}

}  // namespace ble
