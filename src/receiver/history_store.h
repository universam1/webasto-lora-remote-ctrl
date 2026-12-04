#pragma once
// History of the receiver: tier 1 (1 h, 10 s) in RAM, buckets (120 s) in the raw flash partition `history`
// (lib/webasto_core/history_core.h, history_log.h). Sampling from ctrlTask, reading from bleTask.
#include <stddef.h>
#include <stdint.h>

#include "heater_types.h"
#include "history_download.h"
#include "history_log.h"

namespace rx {

// Below kHeapLowBytes at runtime downloads are refused until the free heap is back over kHeapRecoverBytes.
// Build with -D HISTORY_DISABLE=1 to switch the history off completely (downloads Unsupported).
constexpr size_t kHeapLowBytes = 24 * 1024;
constexpr size_t kHeapRecoverBytes = 32 * 1024;
constexpr size_t kHeapAllocMarginBytes = 24 * 1024;  // minimum free heap that triggers a warning in the log

// Creates the mutex, opens the flash log (scans the sector headers) and starts a run. Call at the end of setup().
void historyBegin();

// ctrlTask, every loop. Starts SNTP once WiFi is up, takes the NTP time as anchor source, appends the slots that
// are due and keeps the heap guard and the heap log up to date.
void historyService(uint32_t nowMs, const wh::SystemSnapshot& s);

// Time from the phone (BLE OP_TIME_SET). Ignored when it is implausible or NTP has already set the time.
uint8_t historySetPhoneTime(uint32_t epochS);

// Flash window for the trip log (the last sectors of the partition `history`), null without the partition.
wh::hist::NorIo* tripFlashIo();

// System time (NTP or the phone) as epoch seconds; false while the clock is not set.
bool clockEpoch(uint32_t* epochS);

// Source for BleServer::setHistorySource (null with HISTORY_DISABLE: downloads are answered Unsupported).
wh::hist::Source* historySource();

}  // namespace rx
