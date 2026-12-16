#pragma once
// BLE bulk transfer and over-the-air update (OP_BULK, docs/ble.md "Bulk transfer"), shared by receiver and sender:
// the ring that takes frames from the NimBLE host task and the task that checks the offsets, runs the CRC, writes
// the flash (test mode 1, update), inflates and hashes the update and prepares the ACK / NAK / DONE notifications
// that bleTask sends.
#if defined(ENABLE_BLE) && ENABLE_BLE

#include "ble_server.h"

namespace xfer {

BleServer::BulkSink* bulkSink();

}  // namespace xfer

#endif  // ENABLE_BLE
