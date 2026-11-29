#pragma once
// RAM history of the receiver (tiers, sampling, heap guard, BLE source). Logic: lib/webasto_core/history_ring.h.
#include <stddef.h>
#include <stdint.h>

#include "heater_types.h"
#include "history_download.h"

namespace rx {

// Sizing. The buffers are not allocated at boot: a WPA2-Enterprise (PEAP/TLS) connect needs a transient heap
// peak of about 110 KB, and 16 KB of history allocated before it (with 120 KB free at boot) made the connect
// fail. historyService() therefore allocates once that peak has been seen (see wh::hist::AllocTrigger):
// kAllocSettleMs after the first MQTT connect, kAllocWaitMs after the first WiFi connect without MQTT, or
// kAllocWaitMs after boot without WiFi. The size is chosen from esp_get_minimum_free_heap_size() at that moment
// (it includes the peak) so that kHeapAllocMarginBytes stay free below that minimum: a later reconnect with the
// same peak still has that much left. Samples before the allocation are not recorded.
// Below kHeapLowBytes at runtime downloads are refused until the free heap is back over kHeapRecoverBytes.
// Build with -D HISTORY_DISABLE=1 to switch the history off completely (no allocation, downloads Unsupported).
// Interim: 8 KB instead of the 24 KB of the design. The PEAP connect leaves a minimum free heap of about 16 KB,
// with 24 KB the history was disabled on every boot. 8 KB still covers a repeat of the same peak (the minimum
// already includes it) plus normal fluctuation; 16 KB - 4.3 KB history leaves about 12 KB.
constexpr size_t kHeapAllocMarginBytes = 8 * 1024;
constexpr uint32_t kAllocWaitMs = 60000;
constexpr uint32_t kAllocSettleMs = 10000;
constexpr size_t kHeapLowBytes = 24 * 1024;
constexpr size_t kHeapRecoverBytes = 32 * 1024;

// Creates the mutex and logs that the allocation is deferred (call at the end of setup()).
void historyBegin();

// ctrlTask, every loop. Allocates the tiers when due (logs "[hist] buffers ...", falls back to smaller tiers or
// disables the history when the margin is not met), appends the slots that are due and keeps the heap guard and
// the heap log up to date.
void historyService(uint32_t nowMs, const wh::SystemSnapshot& s);

// Source for BleServer::setHistorySource (null with HISTORY_DISABLE: downloads are answered Unsupported).
wh::hist::Source* historySource();

}  // namespace rx
