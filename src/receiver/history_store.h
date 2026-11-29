#pragma once
// RAM history of the receiver (tiers, sampling, heap guard, BLE source). Logic: lib/webasto_core/history_ring.h.
#include <stddef.h>
#include <stdint.h>

#include "heater_types.h"
#include "history_download.h"

namespace rx {

// Safety margin: free heap that must stay available after the buffers are allocated. WiFi + MQTT (about 25 KB
// of buffers), NimBLE with up to 3 connections (about 15 KB of mbufs) and transient allocations (String, JSON
// in the MQTT discovery) come on top of what is free at boot. 40 KB leaves room for those.
// Below kHeapLowBytes at runtime downloads are refused until the free heap is back over kHeapRecoverBytes.
constexpr size_t kHeapMarginBytes = 40 * 1024;
constexpr size_t kHeapLowBytes = 24 * 1024;
constexpr size_t kHeapRecoverBytes = 32 * 1024;

// Allocates the two tiers once (call at the end of setup(), after the other tasks have started).
// Logs "[hist] buffers ..." and falls back to smaller tiers or disables the history when the margin is not met.
void historyBegin();

// ctrlTask, every loop. Appends the slots that are due and keeps the heap guard and the heap log up to date.
void historyService(uint32_t nowMs, const wh::SystemSnapshot& s);

// Source for BleServer::setHistorySource (never null on the receiver).
wh::hist::Source* historySource();

}  // namespace rx
