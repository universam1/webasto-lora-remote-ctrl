#pragma once
// Victron SmartSolar MPPT readout: passive BLE scan for the Instant readout advertisement (docs/ble-pwa.md,
// "Victron SmartSolar"). Everything here runs in bleTask, except the scan callback (NimBLE host task), which only
// filters and queues the raw record.
#include <stddef.h>
#include <stdint.h>

#include "receiver_ctx.h"

#if defined(ENABLE_BLE) && ENABLE_BLE

namespace rx {

// After BleServer::begin(): loads the key from NVS.
void victronBegin();
// bleTask, every tick: decodes queued records into Ctx::victron and starts or stops the scan. The scan runs while
// the BLE stack runs, a key is stored and no phone is connected.
void victronService(uint32_t now, bool bleRunning, bool phoneConnected);
// bleTask, before BleServer::stop() (the stack deinit drops the scan).
void victronStop();
// BleServer::ProvHandler for OP_VICTRON_SET: 16 key bytes store, no bytes clear. Returns a wh::CmdResult value.
uint8_t victronHandle(uint8_t op, const uint8_t* args, size_t n);

}  // namespace rx

#endif  // ENABLE_BLE
