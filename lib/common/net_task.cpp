#include "net_task.h"

#ifdef ENABLE_MQTT_CONTROL

#include <Arduino.h>
#include <string.h>

#include <atomic>

#include "mqtt_client.h"
#include "mqtt_codec.h"
#include "project_config.h"
#include "fw_update.h"
#include "secrets.h"
#include "task_stacks.h"
#include "task_utils.h"
#include "wifi_manager.h"

namespace {

constexpr uint32_t kPeriodMs = 50;
constexpr uint32_t kMinStateIntervalMs = 10000;  // on change, at most this often
constexpr uint32_t kMaxStateIntervalMs = 60000;  // at least this often
constexpr size_t kStateBuf = 768;

#ifndef MQTT_DIAGNOSTIC_INTERVAL_MS
#define MQTT_DIAGNOSTIC_INTERVAL_MS 60000
#endif

struct NetDiag {
  int32_t rssi;
  float snr;
  char src[16];
  bool healthy;
  bool valid;
};

struct NetCtx {
  rt::CommandQueue<rt::Command, 8>* cmdQueue;
  rt::CommandQueue<rt::CmdEvent, 8>* eventQueue;
  const rt::SnapshotBuffer<wh::SystemSnapshot>* snapshot;
};

NetCtx g_ctx;
WiFiManager g_wifi;
MQTTClient g_mqtt(g_wifi);
rt::SnapshotBuffer<NetDiag> g_diag;
volatile uint32_t g_dropped = 0;
volatile uint8_t g_linkState = 0;
volatile bool g_homeWifi = false;
volatile int8_t g_wifiRssi = 0;  // dBm while associated, 0 otherwise
std::atomic<bool> g_publishReq{false};
std::atomic<bool> g_wifiSearch{true};
std::atomic<uint32_t> g_publishCount{0};

void onCommand(const rt::Command& cmd) {
  if (g_ctx.cmdQueue && g_ctx.cmdQueue->push(cmd)) return;
  g_dropped = g_dropped + 1;
  Serial.printf("[net] command queue full, MQTT command type %u dropped (total %lu)\n",
                (unsigned)cmd.type, (unsigned long)g_dropped);
}

// True when 'now' is at or after 'deadline' (wrap safe).
inline bool reached(uint32_t now, uint32_t deadline) { return (int32_t)(now - deadline) >= 0; }

NetTripHooks g_trips;

constexpr uint32_t kTripCheckMs = 2000;
constexpr uint32_t kTripResendMs = 60000;
constexpr size_t kTripBuf = 320;

void netTaskFn(void*) {
  rt::LoopTimer timer(kPeriodMs);

  wh::SystemSnapshot snap;  // last good copy
  bool haveSnap = false;
  char lastJson[kStateBuf] = {0};
  uint32_t lastStateMs = 0;
  bool everPublished = false;
  bool forcePublish = false;
  uint32_t lastEpoch = g_mqtt.connectionEpoch();
  uint32_t lastDiagMs = 0;
  bool diagDue = true;
  char tripLast[kTripBuf] = {0};
  uint32_t tripPendingSent = 0xFFFFFFFFu;
  uint32_t lastTripCheck = 0, lastTripEpoch = lastEpoch;
  int64_t tripSentId = -1;
  uint32_t tripSentMs = 0;

  for (;;) {
    const uint32_t now = millis();

    // 1. Newest snapshot (wait-free); keep the old copy when the read fails.
    if (g_ctx.snapshot && g_ctx.snapshot->read(snap)) haveSnap = true;
    // A duration set over MQTT while the climate is off is shown as state until the controller
    // takes it over.
    if (haveSnap && !snap.climateActive && g_mqtt.commandMapper().durationSet()) {
      snap.climateDurationMin = g_mqtt.commandMapper().duration();
    }
    g_mqtt.setSystemView(snap);

    // 2. Connection state machines and incoming commands (may block up to the 2 s socket timeout).
    g_wifi.setSearchAllowed(g_wifiSearch.load());
    g_wifi.update();
    g_mqtt.update();

    g_linkState = g_mqtt.isConnected() ? 2 : (g_wifi.isConnected() ? 1 : 0);
    g_homeWifi = g_wifi.isConnected() && g_wifi.connectedSlot() == 0;
    g_wifiRssi = g_wifi.isConnected() ? (int8_t)WiFi.RSSI() : 0;

    if (g_mqtt.connectionEpoch() != lastEpoch) {
      lastEpoch = g_mqtt.connectionEpoch();
      forcePublish = true;
    }
    if (g_mqtt.takeRememberedFlag()) forcePublish = true;

    // Text of an update run for Home Assistant: the stage while it runs, the result once.
    {
      static fwu::Stage lastStage = fwu::Stage::Idle;
      static uint32_t lastSeq = 0;
      const fwu::Stage st = fwu::stage();
      const uint32_t seq = fwu::finishedSeq();
      if (g_mqtt.isConnected() && (st != lastStage || seq != lastSeq)) {
        if (g_mqtt.publishUpdateState(fwu::stageText(st))) {
          lastStage = st;
          lastSeq = seq;
        }
      }
    }

    // 3. Command results.
    rt::CmdEvent ev;
    while (g_ctx.eventQueue && g_ctx.eventQueue->pop(ev)) {
      // Only terminal stages carry a final result.
      if (ev.stage >= 3) {
        g_mqtt.publishCommandResult(ev.src, ev.result, ev.tag);
        forcePublish = true;
      }
    }

    // 4. State publishing.
    if (haveSnap && g_mqtt.isConnected()) {
      char json[kStateBuf];
      if (mqttc::buildStateJson(snap, json, sizeof json) > 0) {
        const bool changed = strcmp(json, lastJson) != 0;
        const uint32_t age = now - lastStateMs;
        if (g_publishReq.exchange(false)) forcePublish = true;
        const bool due = !everPublished || forcePublish ||
                         (changed && age >= kMinStateIntervalMs) || age >= kMaxStateIntervalMs;
        if (due && g_mqtt.publishSnapshot(snap, json)) {
          strcpy(lastJson, json);
          lastStateMs = now;
          everPublished = true;
          forcePublish = false;
          g_publishCount.fetch_add(1);
        }
      }
    } else if (!g_mqtt.isConnected()) {
      everPublished = false;  // publish at once after reconnect
    }

    // 5. Trips: one finished trip per message, resent every kTripResendMs until the consumer acknowledges it.
    if (g_trips.next && g_mqtt.isConnected() && (uint32_t)(now - lastTripCheck) >= kTripCheckMs) {
      lastTripCheck = now;
      if (g_mqtt.connectionEpoch() != lastTripEpoch) {  // reconnect: retained topics and the open trip again
        lastTripEpoch = g_mqtt.connectionEpoch();
        tripLast[0] = 0;
        tripPendingSent = 0xFFFFFFFFu;
        tripSentId = -1;
      }
      char last[kTripBuf];
      if (g_trips.last && g_trips.last(last, sizeof last) > 0 && strcmp(last, tripLast) != 0 &&
          g_mqtt.publishTripLast(last))
        strcpy(tripLast, last);
      const uint32_t pend = g_trips.pending ? g_trips.pending() : 0;
      if (pend != tripPendingSent && g_mqtt.publishTripPending(pend)) tripPendingSent = pend;
      char ev[kTripBuf];
      const int64_t id = g_trips.next(ev, sizeof ev);
      if (id >= 0 && (id != tripSentId || (uint32_t)(now - tripSentMs) >= kTripResendMs)) {
        if (g_mqtt.publishTripEvent(ev)) {
          tripSentId = id;
          tripSentMs = now;
        }
      }
    }

#ifdef MQTT_ENABLE_DIAGNOSTIC_SENSORS
    if (g_mqtt.isConnected() && (diagDue || reached(now, lastDiagMs + MQTT_DIAGNOSTIC_INTERVAL_MS))) {
      NetDiag d;
      if (g_diag.read(d) && d.valid) {
        if (g_mqtt.publishDiagnostics(d.rssi, d.snr, d.src, d.healthy, d.healthy ? "" : "transport")) {
          diagDue = false;
          lastDiagMs = now;
        }
      }
    }
#else
    (void)lastDiagMs;
    (void)diagDue;
#endif

    timer.waitNext();
  }
}

}  // namespace

bool netTaskStart(rt::CommandQueue<rt::Command, 8>& cmdQueue,
                  rt::CommandQueue<rt::CmdEvent, 8>& eventQueue,
                  const rt::SnapshotBuffer<wh::SystemSnapshot>& snapshot) {
  g_ctx = {&cmdQueue, &eventQueue, &snapshot};
  {
    // Network 0: WPA2-Enterprise (PEAP). Networks 1 and 2: WPA2-PSK (empty SSID = unused).
    WiFiManager::Network nets[wsel::kMaxNetworks];
    const wsec::NetRecord& sec = secrets::net();
    nets[0].ssid = sec.wifi[0].ssid;
    nets[0].auth = wsel::Auth::Peap;
    nets[0].user = sec.wifi[0].user;
    nets[0].password = sec.wifi[0].password;
    nets[0].anonymousId = sec.wifi[0].anonymousId;
    nets[1].ssid = sec.wifi[1].ssid;
    nets[1].password = sec.wifi[1].password;
    nets[2].ssid = sec.wifi[2].ssid;
    nets[2].password = sec.wifi[2].password;
    g_wifi.begin(nets, wsel::kMaxNetworks);
  }
  {
    const wsec::NetRecord& sec = secrets::net();
    g_mqtt.begin(sec.broker, sec.mqttPort, MQTT_CLIENT_ID, sec.mqttUser, sec.mqttPassword);
  }
  g_mqtt.setRtCommandCallback(onCommand);
  g_mqtt.setUpdateCallback(fwu::requestMenu);
  g_mqtt.setTripAckCallback(g_trips.ack);

  rt::TaskSpec spec = {"netTask", netTaskFn, rt::kStackNet, 2, 0, nullptr};
  return rt::startTask(spec) != nullptr;
}

void netTaskSetTripHooks(const NetTripHooks& hooks) { g_trips = hooks; }

uint8_t netTaskLinkState() { return g_linkState; }
int8_t netTaskWifiRssi() { return g_wifiRssi; }
bool netTaskHomeWifi() { return g_homeWifi; }

void netTaskSetWifiSearch(bool allowed) { g_wifiSearch.store(allowed); }
void netTaskRequestPublish() { g_publishReq.store(true); }
uint32_t netTaskPublishCount() { return g_publishCount.load(); }

void netTaskSetDiagnostics(int loraRssi, float loraSnr, const char* cmdSource, bool transportHealthy) {
  NetDiag d;
  memset(&d, 0, sizeof d);
  d.rssi = loraRssi;
  d.snr = loraSnr;
  if (cmdSource) strncpy(d.src, cmdSource, sizeof(d.src) - 1);
  d.healthy = transportHealthy;
  d.valid = true;
  g_diag.write(d);
}

uint32_t netTaskDroppedCommands() { return g_dropped; }

#endif  // ENABLE_MQTT_CONTROL
