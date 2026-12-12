#pragma once
// Net task: owns WiFi and MQTT (PubSubClient is not thread safe). All blocking connection
// set-ups happen here, on core 0. Other tasks never call into wifi_manager/mqtt_client; they
// use the queues and the snapshot buffer passed to netTaskStart().
#ifdef ENABLE_MQTT_CONTROL

#include <stddef.h>
#include <stdint.h>

#include "command_queue.h"
#include "commands.h"
#include "heater_types.h"
#include "snapshot_buffer.h"

// Starts the task (core 0, prio 2, 8192 bytes stack, 50 ms period). Call once from setup(),
// after the queues and the snapshot buffer exist. Returns false if the task could not be created.
//  cmdQueue:   MQTT commands are pushed here (non blocking; full queue: counted, logged, dropped).
//  eventQueue: command results (rt::CmdEvent) are popped here and published to last_cmd/state.
//              Events of every source are published; the net task is its only reader.
//  snapshot:   latest SystemSnapshot written by the control task; the net task only reads it.
bool netTaskStart(rt::CommandQueue<rt::Command, 8>& cmdQueue,
                  rt::CommandQueue<rt::CmdEvent, 8>& eventQueue,
                  const rt::SnapshotBuffer<wh::SystemSnapshot>& snapshot);

// Diagnostic values for the HA diagnostic sensors. Any single writer task may call this
// (wait-free, no library calls); the net task publishes them every MQTT_DIAGNOSTIC_INTERVAL_MS.
// cmdSource: "lora", "mqtt", "button", ... (truncated to 15 characters).
void netTaskSetDiagnostics(int loraRssi, float loraSnr, const char* cmdSource, bool transportHealthy);

// Link state for the OLED: 0 = no WiFi, 1 = WiFi only, 2 = WiFi and MQTT. Wait-free, any task.
uint8_t netTaskLinkState();
// True while the receiver is connected to the first configured network (the home network). Wait-free, any task.
bool netTaskHomeWifi();
// false: WiFi does not scan or connect and its radio stays off while not connected; an existing
// connection is kept. true (default): normal search. Any task.
void netTaskSetWifiSearch(bool allowed);
// WiFi RSSI in dBm while associated, 0 when not connected. Any task.
int8_t netTaskWifiRssi();

// Light sleep: publish the state at the next cycle (any task), and the number of state publishes
// so far (a change tells the caller that it went out).
void netTaskRequestPublish();
uint32_t netTaskPublishCount();

// Trip logger hooks (set once before netTaskStart). The net task calls them from its own task.
//  next:    fills the JSON of the oldest finished trip that is not acknowledged yet; returns its id, -1 = none.
//  ack:     the consumer stored every trip up to and including this id.
//  pending: trips waiting for the acknowledgement.
//  last:    JSON of the newest finished trip (0 = none).
struct NetTripHooks {
  int64_t (*next)(char* buf, size_t n) = nullptr;
  void (*ack)(uint32_t id) = nullptr;
  uint32_t (*pending)() = nullptr;
  size_t (*last)(char* buf, size_t n) = nullptr;
};
void netTaskSetTripHooks(const NetTripHooks& hooks);

// Number of MQTT commands dropped because the command queue was full.
uint32_t netTaskDroppedCommands();

#endif  // ENABLE_MQTT_CONTROL
