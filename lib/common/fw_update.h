#pragma once
// Firmware update from GitHub releases (docs/ble.md, section Firmware update). One run at a time, on request
// from the BLE op 0x33 or the menu. A task joins a WLAN, reads the newest release tag, compares it with FW_VERSION
// and installs <role>.bin into the free OTA slot. The device restarts after a successful install.
#include <stdint.h>

#include "command_queue.h"
#include "commands.h"

namespace fwu {

enum class Stage : uint8_t { Idle, Joining, Checking, Downloading, Installed, UpToDate, NoWifi, Busy, Timeout, Failed };

using BusyCheck = bool (*)();  // true: the device must not update now (heater, command, setup in progress)

// Once at start. sink: queue drained by the BLE task (result events of BLE requests), may be null.
void begin(BusyCheck blocked, rt::CommandQueue<rt::CmdEvent, 8>* sink);
// wh::CmdResult value: Ok = started, otherwise the reason (Busy, Unsupported = no WLAN stored).
uint8_t requestBle(uint8_t tag);
uint8_t requestMenu();
// true while the busy check given to begin() says the device must not restart now.
bool blocked();

bool active();
// true from the start of a run until the restart, also in stage Installed (active() is false there).
bool busy();
Stage stage();
uint32_t progressKb();
uint32_t finishedSeq();  // counts finished runs, for the display
const char* stageText(Stage s);
// Result for the display: true once per finished run since `seenSeq` (updates it); `good` for Installed and
// UpToDate. The UI shows stageText(stage()) for kResultShowMs. Call every draw pass.
constexpr uint32_t kResultShowMs = 5000;
bool takeResult(uint32_t& seenSeq, bool& good);

// Cancels the rollback of a freshly installed image. Call once the device runs fine (docs/ble.md).
void markValid();

}  // namespace fwu
