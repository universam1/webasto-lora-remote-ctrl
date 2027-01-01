#pragma once
// Provisioning of the secrets over BLE, device side (lib/webasto_core/prov.h, docs/ble.md). Compiled only with
// -D ENABLE_BLE=1. A menu item calls request(). The BLE owner task calls service() every tick: it opens the window,
// derives the key from the code, and closes it again. The display shows the code while active() is true.
#if defined(ENABLE_BLE) && ENABLE_BLE

#include <stddef.h>
#include <stdint.h>

#include "ble_server.h"
#include "prov.h"

namespace prov {

// Any task (menu): ask for a provisioning window. Dropped when the BLE stack is not running within 5 s. With
// serialCode the code is also printed to the serial port (console command prov, never to the BLE log); the menu
// passes false and shows it on the display only.
void request(bool serialCode = false);
// Any task (button gesture of the light): ask for a window without a code (BleServer::openProvisioningEcdh).
void requestButton();
// Any task: true while a window is open. Copies the code and the time left, for the display.
bool active();
bool displayText(char code[wprov::kCodeLen + 1], uint32_t& remainingMs);
// BLE owner task, every tick.
void service(BleServer& ble, uint32_t now);
// BleServer::ProvHandler: runs in the BLE owner task. Returns a wh::CmdResult value, 1 = Ok.
uint8_t handle(uint8_t op, const uint8_t* args, size_t n);
// BleServer net handler (OP_NET_SET / OP_NET_COMMIT on a normal connection). Only WiFi slots and MQTT; the
// keys can only change inside the setup window. Staged values are dropped after 60 s without a COMMIT.
uint8_t handleNet(uint8_t op, const uint8_t* args, size_t n);

}  // namespace prov

#endif  // ENABLE_BLE
