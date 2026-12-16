#pragma once
// Receiver side of the BLE bulk transfer (OP_BULK, docs/ble.md "Bulk transfer"): the ring that takes frames from the
// NimBLE host task and the task that checks the offsets, runs the CRC, writes the flash (mode 1) and prepares the
// ACK / NAK / DONE notifications that bleTask sends.
#if defined(ENABLE_BLE) && ENABLE_BLE

#include "ble_server.h"

namespace rx {

BleServer::BulkSink* bulkSink();

}  // namespace rx

#endif  // ENABLE_BLE
