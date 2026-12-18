// bleTask (core 0, prio 2, 100 ms): the only caller of BleServer::service() and notifyResult().
// The NimBLE host callbacks only push into cmdQueue and an internal ring (see ble_server.h).
#include "blelog.h"
#include "receiver_ctx.h"

#if defined(ENABLE_BLE) && ENABLE_BLE

#include <Arduino.h>
#include <esp_mac.h>

#include "ble_name.h"
#include "ble_server.h"
#include "bulk_task.h"
#include "log_stream.h"
#include "can_monitor.h"
#include "fw_update.h"
#include "prov_control.h"
#include "history_store.h"
#include "trip_store.h"
#include "secrets.h"
#include "project_config.h"
#include "status_codec.h"
#include "task_stacks.h"
#include "task_utils.h"
#include "victron_scan.h"

// The BLE key comes from NVS (secrets::bleKey); a device that is not set up uses a random one.

namespace rx {
namespace {

constexpr uint32_t kPeriodMs = 100;
// BT controller modem sleep outside the advertising burst and link changes (modem_sleep.h, docs/power.md). 0 = never.
#ifndef RX_BLE_MODEM_SLEEP
#define RX_BLE_MODEM_SLEEP 1
#endif
constexpr uint32_t kBulkPeriodMs = 10;  // while a bulk transfer is open: ACKs must not wait for the 100 ms tick

BleServer g_ble;

// Called from service() inside bleTask: reads the latest SystemSnapshot, never blocks.
bool provideStatus(uint8_t out[ble::kStatusLen]) {
  wh::SystemSnapshot s;
  if (!ctx().snapshot.read(s)) return false;
  const wh::HeaterSnapshot& h = s.heater;
  const uint32_t now = millis();

  wh::DecodedStatus d;
  d.phase = h.phase;
  d.busAwake = h.busAwake;
  d.climateActive = s.climateActive;
  d.interiorValid = s.interiorValid;
  d.transportHealthy = h.healthy;
  d.ignitionOn = h.ignitionOn.fresh(now, wh::kIgnitionFreshMs) && h.ignitionOn.v;  // like vehicleOn: no stale "on"
  d.errorCode = h.errorCode;
  d.errorStored = h.errorStored;
  d.assumed = h.phaseAssumed;
  d.climateStatus = s.climateStatus;
  d.powerW = wh::heatingPowerW(h.powerRaw);
  d.fuelUsedMl = h.fuelUsedMl;
  d.fuelRate_mlph = wh::fuelRate_mlph(h.powerRaw);
  d.coolant_dC = h.coolant_dC;
  d.interior_dC = s.interiorValid ? s.interior_dC : wh::kUnknownDC;
  d.outside_dC = h.outside_dC.seen ? h.outside_dC.v : wh::kUnknownDC;
  d.starter_mV = h.starter_mV.seen ? h.starter_mV.v : 0;
  d.odometer_km = h.odometer_km.seen ? h.odometer_km.v : 0xFFFFFFFFu;
  d.climateTargetC = s.climateActive ? s.climateTargetC : 0;
  d.auxHeater = h.auxHeater;

  wh::BleExtra x;
  x.engineCoolant_dC = h.engineCoolant_dC.seen ? h.engineCoolant_dC.v : wh::kUnknownDC;
  x.durationMin = s.climateDurationMin;
  x.remainingMin = s.climateRemainingMin;
  x.lastCmdId = s.lastCmdId;
  x.lastCmdResult = (uint8_t)s.lastCmdResult;
  x.kl30Lost = h.kl30Lost;
  x.txDbm = ctx().txDbm.load();
  x.txAuto = ctx().txAuto.load();
  // Fast signals stop when the bus sleeps: only report them while fresh.
  if (h.engineRpm.fresh(now, wh::kDriveMaxAgeMs)) x.rpm = h.engineRpm.v;
  if (h.speed_dKmh.fresh(now, wh::kDriveMaxAgeMs)) x.speed_dKmh = h.speed_dKmh.v;
  if (h.fuelLevel_l.seen && h.fuelLevel_l.v != ble::kFuelUnknown) x.fuelLevel_l = h.fuelLevel_l.v;
  if (h.engineRunning.fresh(now, wh::kIgnitionMaxAgeMs)) {
    x.engineRunningKnown = true;
    x.engineRunning = h.engineRunning.v;
  }
  if (h.clutchPressed.fresh(now, wh::kDriveMaxAgeMs) && h.brakePressed.fresh(now, wh::kDriveMaxAgeMs)) {
    x.pedalsKnown = true;
    x.clutchPressed = h.clutchPressed.v;
    x.brakePressed = h.brakePressed.v;
  }
  wh::BodyView b = wh::bodyView(h, now);
  x.bodyKnown = b.bodyKnown;
  x.driverDoorOpen = b.driverDoorOpen;
  x.lowBeam = b.lowBeam;
  x.reverseGear = b.reverseGear;
  x.blowerKnown = b.blowerKnown;
  x.cabinBlowerOn = b.cabinBlowerOn;
  x.gear = b.gear;
  // Board battery: the Victron record while it is younger than kSolarMaxAgeMs, in the W-BUS build the heater supply.
  uint16_t boardMv = 0;
  if (wh::boardVoltage_mV(s, boardMv)) x.board_mV = boardMv;
  // Charger values: only with a fresh Victron record, otherwise they stay unknown.
  if (s.solar.fresh(now, wh::kSolarMaxAgeMs)) {
    const wvic::Solar& sol = s.solar.v;
    if (sol.pvValid) x.solarPv_W = sol.pv_W;
    if (sol.yieldValid) x.solarYield_Wh = sol.yield_Wh > 0xFFFEu ? 0xFFFEu : (uint16_t)sol.yield_Wh;
    if (sol.currentValid) x.solarCurrent_dA = sol.current_dA == INT16_MIN ? (int16_t)(INT16_MIN + 1) : sol.current_dA;
    x.solarState = sol.state;
    x.solarError = sol.error;
  }
  wh::packBleStatus(d, x, out);
  return true;
}

// OP_CONSOLE: the serial commands (see log_stream.h), run by uiTask. Busy while the previous one is still pending.
uint8_t handleConsole(uint8_t, const uint8_t* args, size_t n) {
  char line[wh::logstream::kConsoleMax];
  if (!wh::logstream::parseConsole(args, n, line, sizeof line)) return (uint8_t)wh::CmdResult::Unsupported;
  return requestConsole(line) ? (uint8_t)wh::CmdResult::Ok : (uint8_t)wh::CmdResult::Busy;
}

void bleTaskFn(void*) {
  Ctx& c = ctx();
  rt::LoopTimer timer(kPeriodMs);
  bool fast = false;
  uint32_t lastBurst = c.advBurstCount.load();
  for (;;) {
    const uint32_t now = millis();
    const bool wanted = c.bleWanted.load();
    if (!wanted && g_ble.running()) {
      victronStop();
      g_ble.stop();
      blelog::logln("[ble] stopped (sleep)");
    } else if (wanted && !g_ble.running()) {
      blelog::logln(g_ble.start() ? "[ble] started" : "[ble] start failed");
    }
    g_ble.service(now);
    const uint32_t burst = c.advBurstCount.load();
    if (burst != lastBurst) {
      lastBurst = burst;
      if (g_ble.running() && !g_ble.connected()) {
        g_ble.restartBurst(now);
        blelog::logln("[ble] advertising burst (ignition off)");
      }
    }
    victronService(now, g_ble.running(), g_ble.connected());
    prov::service(g_ble, now);
    rt::CmdEvent ev;
    while (c.bleEvents.pop(ev)) g_ble.notifyResult(ev);
    c.bleConnected.store(g_ble.connected());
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

void startBleTask() {
#if defined(HEATER_TRANSPORT_WBUS) && HEATER_TRANSPORT_WBUS
  const uint8_t transport = ble::TransportWbus;
#else
  const uint8_t transport = ble::TransportCan;
#endif
  uint8_t mac[6] = {0};
  esp_read_mac(mac, ESP_MAC_BT);
  char* name = ctx().bleName;
  if (!ble::makeBleName(name, sizeof(ctx().bleName), ble::RoleReceiver, mac)) {
    blelog::logln("[setup] BLE name failed");
    return;
  }
  blelog::logf("[setup] BLE name: %s\n", name);
  uint8_t bleKey[wsec::kBleKeyLen];
  secrets::bleKey(bleKey);
  const bool bleBegun = g_ble.begin(ctx().cmdQueue, ble::RoleReceiver, transport, FW_VERSION, name, bleKey);
  memset(bleKey, 0, sizeof bleKey);
  if (!bleBegun) {
    blelog::logln("[setup] BLE begin failed");
    return;  // bleOk stays false
  }
  rt::logHeap("BLE init + advertising");
  g_ble.enableModemSleep(RX_BLE_MODEM_SLEEP != 0);
  g_ble.setStatusProvider(provideStatus);
  g_ble.setProvHandler(prov::handle);
  g_ble.setUpdateHandler(fwu::requestBle);
  g_ble.setNetHandler(prov::handleNet);
  victronBegin();
  g_ble.setVictronHandler(victronHandle);
  g_ble.setHistorySource(historySource());
  g_ble.setTimeHandler(historySetPhoneTime);
  g_ble.setTripSource(tripSource());
  g_ble.setLogSource(blelog::popChunk, blelog::setEnabled);
  g_ble.setConsoleHandler(handleConsole);
  g_ble.setBulkSink(xfer::bulkSink());
  ctx().bleOk.store(true);
  rt::TaskSpec spec = {"bleTask", bleTaskFn, rt::kStackBle, 2, 0, nullptr};
  rt::startTask(spec);
  rt::logHeap("bleTask");
}

}  // namespace rx

#endif  // ENABLE_BLE
