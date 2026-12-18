#pragma once
// Shared objects of the receiver tasks: queues, the snapshot buffer and a few atomics.
// Every hardware has exactly one owner task (see main.cpp); everything here is thread safe
// and never blocks.
#include <atomic>
#include <stdint.h>

#include "ble_name.h"
#include "command_queue.h"
#include "commands.h"
#include "heater_types.h"
#include "snapshot_buffer.h"
#include "project_config.h"
#include "tx_power.h"
#include "victron_adv.h"

namespace rx {

// Latest decoded Victron record, written by bleTask only (src/receiver/victron_scan.cpp). valid = false after the
// key was cleared.
struct VictronFix {
  wvic::Solar solar;
  uint32_t atMs = 0;
  bool valid = false;
};

struct Ctx {
  rt::CommandQueue<rt::Command, 8> cmdQueue;       // all sources -> ctrlTask
  rt::CommandQueue<rt::CmdEvent, 8> loraEvents;    // ctrlTask -> loraTask
  rt::CommandQueue<rt::CmdEvent, 8> bleEvents;     // ctrlTask -> bleTask
  rt::CommandQueue<rt::CmdEvent, 8> netEvents;     // ctrlTask -> netTask
  rt::SnapshotBuffer<wh::SystemSnapshot> snapshot;  // ctrlTask -> everybody
  rt::SnapshotBuffer<VictronFix> victron;           // bleTask -> ctrlTask (copied into the snapshot)
  // LoRa TX power (never touches the heater): ctrlTask (BLE op) and uiTask (menu) -> loraTask, the only owner
  // of the SX1276. The dBm value is in Command.targetC. loraTask answers BLE requests through txPowerDone, so the
  // result takes the normal path (ctrlTask emit -> bleEvents).
  rt::CommandQueue<rt::Command, 4> txPowerQueue;
  rt::CommandQueue<rt::CmdEvent, 4> txPowerDone;   // loraTask -> ctrlTask
  // Current TX power in dBm, written by loraTask only after the radio has applied it. Starts with
  // LORA_TX_POWER_DBM (clamped), not stored in flash.
  std::atomic<uint8_t> txDbm{(uint8_t)wh::dbmFromBuildFlag(LORA_TX_POWER_DBM)};
  // TX power Auto (default after every reset): loraTask sets the level of every status to the one the sender
  // reported in its last command (wh::receiverFollowDbm). A manual level (menu, serial, BLE) clears it.
  // A request with targetC == 0 selects Auto.
  std::atomic<bool> txAuto{true};

  // LoRa send window: written by loraTask on every valid sender packet, read by ctrlTask.
  std::atomic<uint32_t> lastSenderRequestMs{0};
  std::atomic<bool> everRequested{false};
  // Any task other than loraTask asks for an immediate status packet (Query from MQTT, BLE, menu).
  std::atomic<bool> forceStatus{false};
  std::atomic<uint8_t> lastCmdSource{0xFF};  // rt::Source of the last routed command
  // Activity counters for the LED (uiTask looks at changes).
  std::atomic<uint32_t> loraRxCount{0};
  std::atomic<uint32_t> loraTxCount{0};
  std::atomic<uint32_t> pingCount{0};  // range test: pings received / pongs sent
  std::atomic<uint32_t> pongCount{0};
  // Diagnostics (logged by loraTask): result events that could not be delivered.
  std::atomic<uint32_t> eventsDropped{0};      // per-source queue full
  std::atomic<uint32_t> stopEventsDropped{0};  // subset of eventsDropped: events of Stop commands
  std::atomic<uint32_t> eventsUnrouted{0};     // source without a consumer (menu, climate)
  std::atomic<bool> bleConnected{false};
  char bleName[ble::kNameLen] = {0};  // written once by startBleTask before bleOk is set
  std::atomic<bool> bleOk{false};  // BLE stack started (set by startBleTask); the OLED shows bleName only then
  // powerTask -> bleTask/uiTask: BLE and the OLED are on only in the Active power state.
  // bleTask stops/starts the stack to match; uiTask switches the display.
  std::atomic<bool> bleWanted{true};  // BLE stack on: Active, or the scan of a passive window
  std::atomic<bool> victronKeySet{false};  // bleTask -> powerTask: a Victron key is stored
  std::atomic<bool> displayOn{true};
  std::atomic<bool> displayDim{false};  // display on, but no activity for RX_OLED_DIM_MS: uiTask lowers the contrast
  // Activity for powerTask: commands popped by ctrlTask (any source), menu open (uiTask).
  std::atomic<uint32_t> cmdCount{0};
  // ctrlTask: the climate controller wants the heater (bus wake or start). Wakes powerTask from Sleep
  // like a command does, but does not count as a user action (the OLED stays dark).
  std::atomic<uint32_t> climateWakeCount{0};
  std::atomic<bool> menuOpen{false};
  // ctrlTask -> powerTask: the trip detector sees the ignition on (engine running or not) in a fresh 0x575 frame.
  std::atomic<bool> vehicleOn{false};
  // powerTask -> bleTask: counts the ignition-off events with no client connected; each one restarts the advertising burst.
  std::atomic<uint32_t> advBurstCount{0};
  // uiTask (serial "sleep") -> powerTask: leave Active now, one shot. Bench only; a busy heater refuses.
  std::atomic<bool> forceSleep{false};
  // powerTask -> serial console: current wh::PowerState (0 Sleep, 1 Passive, 2 Active), for the "status" line.
  std::atomic<uint8_t> powerState{2};
  // powerTask -> loraTask: true with RX_LORA_CAD in Sleep, and outside Sleep RX_LORA_CAD_ACTIVE_MS after the last
  // sender packet: the radio scans (CAD) instead of listening.
  std::atomic<bool> loraCad{false};
  std::atomic<uint32_t> buttonCount{0};  // GPIO0 presses latched by the interrupt in powerTask
  // loraTask -> ctrlTask/uiTask: last received packet and radio state.
  std::atomic<int32_t> loraRssi{-157};
  std::atomic<float> loraSnr{-20.0f};
  std::atomic<bool> loraOk{false};
};

// Created by the first call (from setup()), never destroyed.
Ctx& ctx();

// Each start function initialises its hardware and creates its task. Call from setup().
void startControlTask();
bool startLoraTask();
void startUiTask();
// bleTask -> uiTask: run one checked console line as the serial console would. False while one is pending.
bool requestConsole(const char* line);
#if defined(ENABLE_BLE) && ENABLE_BLE
void startBleTask();
#endif
void startPowerTask();

}  // namespace rx
