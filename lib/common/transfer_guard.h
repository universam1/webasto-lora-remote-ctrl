#pragma once
// Mutual exclusion between the BLE bulk transfer and the WLAN firmware update (both take the inactive OTA slot and
// the heap). Each side first claims its own flag, then checks the other one, so at least one of two racing starts
// sees the other and answers Busy.
#include <atomic>

namespace xfer {

inline std::atomic<bool> g_bulkOpen{false};

inline bool bulkOpen() { return g_bulkOpen.load(); }
// True when this call opened it; the caller releases with bulkRelease().
inline bool bulkClaim() {
  bool expected = false;
  return g_bulkOpen.compare_exchange_strong(expected, true);
}
inline void bulkRelease() { g_bulkOpen.store(false); }

}  // namespace xfer
