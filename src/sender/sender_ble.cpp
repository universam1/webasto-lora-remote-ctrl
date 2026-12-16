// bleTask of the sender (core 0, prio 2, 100 ms): the only caller of BleServer::service() and
// notifyResult(). See sender_ble.h for the data flow.
#include "sender_ble.h"

#if defined(ENABLE_BLE) && ENABLE_BLE

#include <Arduino.h>
#include <esp_mac.h>

#include "ble_server.h"
#include "bulk_task.h"
#include "fw_update.h"
#include "prov_control.h"
#include "secrets.h"
#include "project_config.h"
#include "sender_ble_map.h"
#include "task_stacks.h"
#include "task_utils.h"

// The BLE key comes from NVS (secrets::bleKey); a device that is not set up uses a random one.

namespace sbl {
namespace {

constexpr uint32_t kPeriodMs = 100;
constexpr uint32_t kBulkPeriodMs = 10;  // while a bulk transfer is open: ACKs must not wait for the 100 ms tick

BleServer g_ble;
uint32_t g_staleAfterMs = 30000;

// Called from service() inside bleTask. Reads the latest snapshot, never blocks.
bool provideStatus(uint8_t out[ble::kStatusLen]) {
  Snap s;
  if (!shared().snap.read(s)) return false;
  const uint32_t now = millis();
  wh::buildSenderBleStatus(s.rxMs != 0, s.status, s.rxMs ? now - s.rxMs : 0, g_staleAfterMs,
                           s.lastCmdId, s.lastCmdResult, s.txDbm, s.txAuto, out);
  return true;
}

void bleTaskFn(void*) {
  Shared& c = shared();
  rt::LoopTimer timer(kPeriodMs);
  bool fast = false;
  for (;;) {
    const uint32_t now = millis();
    g_ble.service(now);
    prov::service(g_ble, now);
    rt::CmdEvent ev;
    while (c.events.pop(ev)) g_ble.notifyResult(ev);
    c.connected.store(g_ble.connected());
    c.lastActivityMs.store(g_ble.lastActivityMs());
    if (g_ble.bulkOpen()) {
      vTaskDelay(pdMS_TO_TICKS(kBulkPeriodMs));
      fast = true;
    } else {
      if (fast) timer = rt::LoopTimer(kPeriodMs);  // restart the drift-free period after the fast phase
      fast = false;
      timer.waitNext();
    }
  }
}

}  // namespace

Shared& shared() {
  static Shared s;
  return s;
}

bool start(uint32_t staleAfterMs) {
  Shared& c = shared();
  g_staleAfterMs = staleAfterMs;
  if (!c.cmdQueue.valid() || !c.events.valid()) {
    Serial.println("[setup] BLE queues failed");
    return false;
  }
  uint8_t mac[6] = {0};
  esp_read_mac(mac, ESP_MAC_BT);
  if (!ble::makeBleName(c.name, sizeof(c.name), ble::RoleSender, mac)) {
    Serial.println("[setup] BLE name failed");
    return false;
  }
  Serial.printf("[setup] BLE name: %s\n", c.name);
  // Transport "none": the sender has no heater transport, it relays over LoRa.
  uint8_t bleKey[wsec::kBleKeyLen];
  secrets::bleKey(bleKey);
  const bool bleBegun = g_ble.begin(c.cmdQueue, ble::RoleSender, ble::TransportNone, FW_VERSION, c.name, bleKey);
  memset(bleKey, 0, sizeof bleKey);
  if (!bleBegun) {
    Serial.println("[setup] BLE begin failed");
    return false;
  }
  g_ble.setStatusProvider(provideStatus);
  g_ble.setProvHandler(prov::handle);
  g_ble.setUpdateHandler(fwu::requestBle);
  g_ble.setNetHandler(prov::handleNet);
  g_ble.setBulkSink(xfer::bulkSink());
  rt::TaskSpec spec = {"bleTask", bleTaskFn, rt::kStackBleSender, 2, 0, nullptr};
  if (!rt::startTask(spec)) return false;
  c.ok.store(true);
  return true;
}

}  // namespace sbl

#endif  // ENABLE_BLE
