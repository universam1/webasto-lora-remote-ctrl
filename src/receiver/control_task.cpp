// ctrlTask (core 1, prio 3, 100 ms): the only task that touches OneWire (DS18B20) and NVS.
// It owns the climate controller and the command router, reads the heater snapshot and writes
// the SystemSnapshot that every other task reads.
#include "blelog.h"
#include <Arduino.h>
#include <Preferences.h>

#include "command_router.h"
#include "climate_controller.h"
#include "ds18b20_sensor.h"
#include "heater_iface.h"
#include "history_store.h"
#include "power_policy.h"
#include "trip_store.h"
#include "project_config.h"
#include "receiver_ctx.h"
#include "task_stacks.h"
#include "task_utils.h"
#ifdef ENABLE_MQTT_CONTROL
#include "net_task.h"
#endif

namespace rx {
namespace {

constexpr uint32_t kPeriodMs = 100;
constexpr uint32_t kRemainingSaveMs = 15UL * 60 * 1000;

// Result of the last finished command, for the ACK status (LoRa) and the BLE status.
struct LastCmd {
  uint8_t id = 0;
  wh::CmdResult result = wh::CmdResult::Ok;
};

class Sink : public EventSink {
 public:
  void emit(const rt::CmdEvent& ev) override {
    Ctx& c = ctx();
    if (ev.stage >= 3) {
      lastCmd.id = ev.tag;
      lastCmd.result = (wh::CmdResult)ev.result;
      c.lastCmdSource.store((uint8_t)ev.src);
    }
    // Every event goes to the queue of its own source only. A full queue drops the event (counted;
    // loraTask answers a lost LoRa result by its pending timeout, the BLE client times out after
    // 25 s). Menu and Climate events have no consumer: counted as unrouted, not as dropped.
    bool queued = true;
    switch (ev.src) {
      case rt::Source::Lora:
        queued = c.loraEvents.push(ev);
        break;
      case rt::Source::Ble:
        queued = c.bleEvents.push(ev);
        break;
      case rt::Source::Mqtt:
        queued = c.netEvents.push(ev);
        break;
      default:
        c.eventsUnrouted.fetch_add(1);
        break;
    }
    if (!queued) {
      c.eventsDropped.fetch_add(1);
      if (ev.isStop) c.stopEventsDropped.fetch_add(1);
    }
  }
  void forceStatus() override { ctx().forceStatus.store(true); }
  LastCmd lastCmd;
};

Sink g_sink;
wh::ClimateController g_climate;
wh::VehicleEdge g_vehicleEdge;
Ds18b20 g_ds;
Preferences g_prefs;

void loadClimate(uint32_t now) {
  wh::ClimateSettings s;
  g_prefs.begin("climate", true);
  s.targetC = g_prefs.getUChar("target", 20);
  s.durationMin = g_prefs.getUShort("duration", 120);
  const bool active = g_prefs.getBool("active", false);
  const uint16_t remaining = g_prefs.getUShort("remaining", 0);
  g_prefs.end();
  g_climate.restore(s, active, remaining, now);
  blelog::logf("[ctrl] climate restored: target=%u duration=%u active=%d remaining=%u\n", s.targetC,
                s.durationMin, active, remaining);
}

void saveClimate(uint32_t now) {
  const wh::ClimateSettings s = g_climate.settings();
  g_prefs.begin("climate", false);
  g_prefs.putUChar("target", s.targetC);
  g_prefs.putUShort("duration", s.durationMin);
  g_prefs.putBool("active", g_climate.enabled());
  g_prefs.putUShort("remaining", g_climate.remainingMin(now));
  g_prefs.end();
}

const char* climateName(wh::ClimateStatus s) {
  switch (s) {
    case wh::ClimateStatus::Off: return "off";
    case wh::ClimateStatus::Idle: return "idle";
    case wh::ClimateStatus::Starting: return "starting";
    case wh::ClimateStatus::HeaterRunning: return "running";
    case wh::ClimateStatus::Pause: return "pause";
    case wh::ClimateStatus::SensorFault: return "sensor-fault";
    case wh::ClimateStatus::LowBoardBattery: return "low-board-battery";
    case wh::ClimateStatus::Failed: return "failed";
  }
  return "?";
}

// Prints one diagnostic event of the CAN task (ctrlTask owns the console output so canTask keeps its small stack).
void printHeaterLog(const heater::LogEvent& e) {
  const float t = e.ms / 1000.0f;
  switch (e.code) {
    case heater::LogCode::Install:
      blelog::logf("[can] %.3f install %s: %s (esp_err %u)\n", t, e.v[0] ? "normal" : "listen-only",
                    e.v[1] == 2 ? "ok" : (e.v[1] == 1 ? "twai_start failed" : "twai_driver_install failed"),
                    (unsigned)e.v[2]);
      break;
    case heater::LogCode::Tx:
      blelog::logf("[can] %.3f TX %03X dlc=%u %02X %02X %02X %02X %02X %02X %02X %02X %s\n", t,
                    (unsigned)(e.v[0] & 0xFFFF), (unsigned)((e.v[0] >> 16) & 0xFF), (unsigned)(e.v[1] & 0xFF),
                    (unsigned)((e.v[1] >> 8) & 0xFF), (unsigned)((e.v[1] >> 16) & 0xFF), (unsigned)((e.v[1] >> 24) & 0xFF),
                    (unsigned)(e.v[2] & 0xFF), (unsigned)((e.v[2] >> 8) & 0xFF), (unsigned)((e.v[2] >> 16) & 0xFF),
                    (unsigned)((e.v[2] >> 24) & 0xFF), ((e.v[0] >> 24) & 1) ? "queued" : "NOT QUEUED");
      break;
    case heater::LogCode::TxResult:
      blelog::logf("[can] %.3f TX %s\n", t,
                    e.v[0] == 1 ? "ACKed (somebody on the bus acknowledged)" : (e.v[0] == 2 ? "FAILED (no ACK or error)" : "arbitration lost"));
      break;
    case heater::LogCode::Request:
      blelog::logf("[can] %.3f request kind=%u src=%u result=%u%s txOk=%u txFailed=%u\n", t, (unsigned)(e.v[0] & 0xFF),
                    (unsigned)((e.v[0] >> 8) & 0xFF), (unsigned)((e.v[0] >> 16) & 0xFF),
                    ((e.v[0] >> 24) & 1) ? "" : " (poll wake)", (unsigned)e.v[1], (unsigned)e.v[2]);
      break;
    case heater::LogCode::Status: {
      static const char* const kState[] = {"stopped", "running", "bus-off", "recovering"};
      blelog::logf("[can] %.3f leaving normal mode: twai=%s tec=%u rec=%u msgs_to_tx=%u tx_failed=%u\n", t,
                    e.v[0] < 4 ? kState[e.v[0]] : "?", (unsigned)(e.v[1] & 0xFFFF), (unsigned)(e.v[1] >> 16),
                    (unsigned)(e.v[2] & 0xFFFF), (unsigned)(e.v[2] >> 16));
      break;
    }
    case heater::LogCode::Bus:
      if (e.v[0]) blelog::logf("[can] %.3f bus awake, first frame %03X\n", t, (unsigned)e.v[1]);
      else blelog::logf("[can] %.3f bus silent\n", t);
      break;
    case heater::LogCode::Park:
      if (e.v[0]) blelog::logf("[can] %.3f driver parked (bus silent)\n", t);
      else blelog::logf("[can] %.3f driver unparked%s\n", t, e.v[1] ? " (RX dominant)" : "");
      break;
    case heater::LogCode::Alert:
      blelog::logf("[can] %.3f alert %s\n", t,
                    e.v[0] == 1 ? "error-passive" : (e.v[0] == 2 ? "bus-off" : (e.v[0] == 3 ? "recovered" : "rx-queue-full")));
      break;
  }
}

rt::CmdEvent txPowerEvent(const rt::Command& cmd, wh::CmdResult result, uint8_t stage) {
  rt::CmdEvent ev{};
  ev.src = cmd.src;
  ev.tag = cmd.tag;
  ev.loraSeq = cmd.loraSeq;
  ev.result = (uint8_t)result;
  ev.stage = stage;
  return ev;
}

void forwardTxPower(const rt::Command& cmd) {
  Ctx& c = ctx();
  if (cmd.targetC != 0 && !wh::validTxDbm(cmd.targetC)) {  // 0 = Auto
    g_sink.emit(txPowerEvent(cmd, wh::CmdResult::Unsupported, 4));
  } else if (!c.txPowerQueue.push(cmd)) {
    g_sink.emit(txPowerEvent(cmd, wh::CmdResult::Busy, 4));
  } else {
    g_sink.emit(txPowerEvent(cmd, wh::CmdResult::Pending, 0));  // queued, loraTask sends done
  }
}

void controlTaskFn(void*) {
  Ctx& c = ctx();
  heater::IHeater& h = heater::instance();
  CommandRouter router(g_climate, h, g_sink);
  rt::LoopTimer timer(kPeriodMs);

  g_ds.begin();
  tripBegin();
  uint32_t now = millis();
  loadClimate(now);
  uint32_t lastSave = now;
  bool lastEnabled = g_climate.enabled();
  wh::ClimateStatus lastClimate = wh::ClimateStatus::Off;
  wh::HeaterPhase lastPhase = wh::HeaterPhase::Unknown;
  bool lastBusAwake = false;

  for (;;) {
    now = millis();
    const wh::HeaterSnapshot hs = h.snapshot();
    g_ds.step(now);

    // 1. Commands from all sources, then the retry of a parked request.
    rt::Command cmd;
    while (c.cmdQueue.pop(cmd)) {
      c.lastCmdSource.store((uint8_t)cmd.src);
      c.cmdCount.fetch_add(1);
      blelog::logf("[ctrl] command type=%u src=%u target=%u minutes=%u\n", (unsigned)cmd.type, (unsigned)cmd.src,
                    (unsigned)cmd.targetC, (unsigned)cmd.minutes);
      if (cmd.type == rt::CmdType::TxPower) {  // radio setting: loraTask applies it, the router never sees it
        forwardTxPower(cmd);
        continue;
      }
      router.route(cmd, now);
    }
    rt::CmdEvent txEv;  // results of the TX power requests from loraTask
    while (c.txPowerDone.pop(txEv)) g_sink.emit(txEv);
    router.service(now);

    // 2. Results from the heater.
    heater::HeaterEvent hev;
    while (h.popEvent(hev)) {
      blelog::logf("[ctrl] heater result: kind=%u src=%u result=%u\n", (unsigned)hev.req.kind, (unsigned)hev.req.src,
                    (unsigned)hev.result);
      router.onHeaterEvent(hev, now);
    }
    heater::LogEvent hl;
    for (int i = 0; i < 16 && h.popLog(hl); i++) printHeaterLog(hl);  // at most 16 lines per pass

    // The Victron record is read once per pass: the climate protection and the snapshot use the same value.
    wh::Sig<wvic::Solar> solar;
    {
      VictronFix vf;
      if (c.victron.read(vf) && vf.valid) {
        // bleTask stamps with its own millis(), which can be a few ms ahead of this loop's `now`. Only that small
        // lead is clamped: an old record must keep its stamp, or it would look fresh after 24.8 days of silence.
        const uint32_t ahead = vf.atMs - now;
        solar.set(vf.solar, (ahead - 1u) < 1000u ? now : vf.atMs);
      }
    }

    // 3. Climate controller.
    wh::ClimateInputs in;
    in.now = now;
    in.interiorValid = g_ds.valid();
    in.interior_dC = g_ds.temp_dC();
    in.phase = hs.phase;
    in.phaseTrusted = hs.phase != wh::HeaterPhase::Unknown && !hs.phaseAssumed;
    in.errorCode = hs.errorCode;
    in.boardValid = wh::boardVoltage_mV(solar, hs, now, in.board_mV);  // unknown does not block
    in.heaterBusy = h.busy();
    in.transportHealthy = hs.healthy;
    const wh::ClimateOutput out = g_climate.step(in);
    if (out.requestStart || out.requestBusWake) c.climateWakeCount.fetch_add(1);  // Active for the heater work
    if (out.status != lastClimate) {
      blelog::logf("[climate] %s -> %s (interior %s%.1f C, target %u C, phase %u%s, trusted=%d, healthy=%d, busy=%d, err=%u)\n",
                    climateName(lastClimate), climateName(out.status), in.interiorValid ? "" : "invalid ",
                    in.interiorValid ? in.interior_dC / 10.0f : 0.0f, (unsigned)g_climate.settings().targetC,
                    (unsigned)in.phase, hs.phaseAssumed ? " assumed" : "", in.phaseTrusted, in.transportHealthy,
                    in.heaterBusy, (unsigned)in.errorCode);
      lastClimate = out.status;
    }
    if (out.requestBusWake) blelog::logln("[climate] request bus wake (phase unknown or assumed, next try in 15 min)");
    if (out.requestStart) blelog::logln("[climate] request heat start");
    if (out.requestStart) router.startClimate(now);
    if (out.requestBusWake) {
      // Phase unknown or assumed while the bus sleeps: wake it so the next steps see a fresh 0x3E5.
      // Internal request (the router ignores its result); a busy mailbox is retried at once.
      heater::HeaterRequest wake;
      wake.kind = wh::CmdKind::Wake;
      wake.src = heater::Source::Climate;
      if (!h.submit(wake)) g_climate.notifyBusWakeNotSent();
    }

    if (hs.phase != lastPhase) {
      blelog::logf("[heater] phase %u -> %u%s\n", (unsigned)lastPhase, (unsigned)hs.phase, hs.phaseAssumed ? " (assumed)" : "");
      lastPhase = hs.phase;
    }
    if (hs.busAwake != lastBusAwake) {
      blelog::logf("[heater] bus %s\n", hs.busAwake ? "awake" : "asleep");
      lastBusAwake = hs.busAwake;
    }

    // 4. Persist: on every settings/active change, and the remaining time every 15 minutes.
    const bool enabled = g_climate.enabled();
    if (enabled != lastEnabled) {  // session ended by itself or by a command
      lastEnabled = enabled;
      saveClimate(now);
      lastSave = now;
    } else if (router.takePersist()) {
      saveClimate(now);
      lastSave = now;
    } else if (enabled && (uint32_t)(now - lastSave) >= kRemainingSaveMs) {
      saveClimate(now);
      lastSave = now;
    }

    // 5. System snapshot for everybody else.
    wh::SystemSnapshot s;
    s.heater = hs;
    s.interiorValid = g_ds.valid();
    s.interior_dC = g_ds.valid() ? g_ds.temp_dC() : wh::kUnknownDC;
    s.solar = solar;
    s.climateStatus = out.status;
    s.climateActive = enabled;
    s.climateTargetC = g_climate.settings().targetC;
    s.climateDurationMin = g_climate.settings().durationMin;
    s.climateRemainingMin = out.remainingMin;
    s.lastCmdId = g_sink.lastCmd.id;
    s.lastCmdResult = g_sink.lastCmd.result;
    s.senderActive = c.everRequested.load() &&
                     (uint32_t)(now - c.lastSenderRequestMs.load()) < (uint32_t)LORA_SENDER_ACTIVE_MS;
    s.nowMs = now;
    c.snapshot.write(s);
    historyService(now, s);  // RAM history + heap guard
    tripService(now, s);     // trip logger (departure and arrival), sets Ctx::vehicleOn

    // Ignition on: publish the values like a person's query would. The bus is awake (vehicleOn needs a fresh
    // 0x575), so no wake frame is needed; the status goes out over LoRa (inside the sender window) and MQTT.
    if (g_vehicleEdge.step(now, c.vehicleOn.load())) {
      blelog::logln("[vehicle] ignition on: status");
      c.forceStatus.store(true);
#ifdef ENABLE_MQTT_CONTROL
      netTaskRequestPublish();
#endif
    }

    timer.waitNext();
  }
}

}  // namespace

void startControlTask() {
  rt::TaskSpec spec = {"ctrlTask", controlTaskFn, rt::kStackCtrl, 3, 1, nullptr};
  rt::startTask(spec);
}

}  // namespace rx
