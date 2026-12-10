#include <Arduino.h>

#include "project_config.h"
#include "battery_monitor.h"
#include "boot_id.h"
#include "lora_link.h"
#include "oled_home.h"
#include "oled_ui.h"
#include "protocol.h"
#include "status_led.h"
#include "encryption.h"
#include "secrets.h"
#include "menu_handler.h"
#include "status_codec.h"
#include "lora_airtime.h"
#include "range_test.h"
#include "replay_guard.h"
#include "sender_ble_map.h"
#include "tx_auto.h"
#include "tx_power.h"
#if defined(ENABLE_BLE) && ENABLE_BLE
#include "fw_update.h"
#include "prov_control.h"
#include "sender_ble.h"
#include "ui_text.h"
#include <esp_sleep.h>
#include <driver/rtc_io.h>
#endif

// ---------------------------------------------------------------------------------------------
// Sender-only constants (WP4). Defaults here because include/project_config.h is not owned by this
// package. The coordinator may move these into project_config.h:
//   SENDER_JOB_TIMEOUT_MS, SENDER_KEEPALIVE_MS, SENDER_STATUS_INTERVAL_MS, SENDER_USER_ACTIVE_MS,
//   SENDER_INACTIVE_HINT_MS, SENDER_DEFAULT_CLIMATE_C, SENDER_DEFAULT_CLIMATE_MIN
// ---------------------------------------------------------------------------------------------
#ifndef SENDER_JOB_TIMEOUT_MS
#define SENDER_JOB_TIMEOUT_MS 20000       // overall deadline of one command job
#endif
#ifndef SENDER_KEEPALIVE_MS
#define SENDER_KEEPALIVE_MS 600000        // QueryStatus when the last status is older (user active only)
#endif
#ifndef SENDER_STATUS_INTERVAL_MS
#define SENDER_STATUS_INTERVAL_MS 10000   // expected receiver status interval; "veraltet" after 3 of them
#endif
#ifndef SENDER_DEEP_SLEEP_MS
#define SENDER_DEEP_SLEEP_MS 180000       // deep sleep this long after the last activity (battery); button wakes
#endif
#ifndef SENDER_USER_ACTIVE_MS
#define SENDER_USER_ACTIVE_MS 120000      // gUserActive stays true this long after the last activity
#endif
#ifndef SENDER_INACTIVE_HINT_MS
#define SENDER_INACTIVE_HINT_MS 1800000   // UI_TXT("Sender inaktiv", "Sender inactive") hint (receiver stops sending after 30 min)
#endif
#ifndef SENDER_DEFAULT_CLIMATE_C
#define SENDER_DEFAULT_CLIMATE_C 20
#endif
#ifndef SENDER_DEFAULT_CLIMATE_MIN
#define SENDER_DEFAULT_CLIMATE_MIN 120
#endif
static constexpr uint32_t kSenderJobTimeoutMs = SENDER_JOB_TIMEOUT_MS;
static constexpr uint32_t kSenderKeepaliveMs = SENDER_KEEPALIVE_MS;
static constexpr uint32_t kSenderStatusIntervalMs = SENDER_STATUS_INTERVAL_MS;
static constexpr uint32_t kSenderUserActiveMs = SENDER_USER_ACTIVE_MS;
static constexpr uint32_t kSenderDeepSleepMs = SENDER_DEEP_SLEEP_MS;
static bool gLoraOk = false;  // LoRa.begin() result: false shows "Funkmodul defekt" on the home screen
static bool gForceSleep = false;  // serial "sleep" (bench): deep sleep now, not after kSenderDeepSleepMs

// Menu "Aus": after the Stop job finished Ok, sleep (see serviceSleepAfterStop()).
enum class StopSleep : uint8_t { Off, WaitJob, WaitRelease, Armed };
static StopSleep gStopSleep = StopSleep::Off;
static uint32_t gStopSleepAtMs = 0;       // earliest sleep (result overlay stays visible until then)
static uint32_t gStopSleepGiveUpMs = 0;   // the button was never released: do not sleep
static uint32_t gStopSleepReleasedMs = 0; // button high since (debounce), 0 = not released yet
static constexpr uint32_t kStopSleepShowMs = 1500;
static constexpr uint32_t kStopSleepReleaseWaitMs = 4000;
static constexpr uint32_t kStopSleepDebounceMs = 80;
static constexpr uint32_t kSenderInactiveHintMs = SENDER_INACTIVE_HINT_MS;

// Job result reporting (values match the BLE result characteristic: ble::Stage and wh::CmdResult).
enum : uint8_t { kStageSent = 1, kStageAcked = 2, kStageDone = 3, kStageFailed = 4 };
enum : uint8_t { kResOk = 1, kResNotAdopted = 3, kResUnsupported = 4, kResNoBus = 6, kResTimeout = 8 };

static OledUi ui;
static OledHome home;
static wh::HomeNav gNav;
static wh::HomeInput gNavInput;  // last rendered data, used for short-press page stepping
static wh::OledOverlay gOverlay;
static LoRaLink loraLink;
static StatusLed statusLed;
static MenuHandler menu;

static uint16_t gSeq = 1;
static wh::ReplayGuard gRxReplay;  // receiver packets: counter must rise (RAM, from 0 at every boot)
static uint16_t gLastMinutes = DEFAULT_RUN_MINUTES;            // Start / run N
static uint8_t gClimateTargetC = SENDER_DEFAULT_CLIMATE_C;     // last used climate target
static uint16_t gClimateMinutes = SENDER_DEFAULT_CLIMATE_MIN;  // last used climate duration

// Last received status (decoded) and its receive time. gStatusRxMs == 0: none yet.
// LoRa TX power of this device in dBm (run-time menu / serial / BLE). Main loop only. After every reset
// LORA_TX_POWER_DBM (clamped to 2..20), not stored in flash. A request waits in gTxPending while a TX is on air.
static int gTxDbm = wh::dbmFromBuildFlag(LORA_TX_POWER_DBM);  // level the radio uses now
// TX power Auto (default after every reset): every command job starts at the remembered level and goes up
// 5 dB with each retry without ACK (lib/webasto_core/tx_auto.h). A manual level switches it off.
static bool gTxAuto = true;
static wh::TxAutoSender gTxAutoSender(LORA_TX_POWER_AUTO_MAX);
static int8_t gTxPending = -1;          // requested setting: 0 = Auto, 2..20 = fixed dBm, -1 = none
static int16_t gTxPendingBleTag = -1;   // BLE cmdId waiting for the result, -1 = none

static wh::DecodedStatus gStatus;
static uint32_t gStatusRxMs = 0;

// User activity: set by button/menu/serial activity and by senderNoteUserActivity() (also called for BLE activity).
bool gUserActive = false;
static uint32_t gUserActivityMs = 0;
void senderNoteUserActivity()
{
  gUserActive = true;
  gUserActivityMs = millis();
}

// Battery monitoring state
static BatteryMonitor gBatt;

// Job result hook (set by the BLE glue below, null without BLE).
void (*gJobDone)(uint8_t bleCmdId, uint8_t stage, uint8_t result) = nullptr;

// Short result text on the OLED
static String gResultText;
static bool gResultOk = true;
static uint32_t gResultUntilMs = 0;

static String readLineNonBlocking()
{
  static String buf;
  while (Serial.available())
  {
    char c = static_cast<char>(Serial.read());
    if (c == '\r')
      continue;
    if (c == '\n')
    {
      String line = buf;
      buf = "";
      line.trim();
      return line;
    }
    buf += c;
    if (buf.length() > 128)
      buf.remove(0, buf.length() - 128);
  }
  return "";
}

// ---- Command job (non-blocking replacement of sendCommandWithAck) ----------------------------

enum class JobState : uint8_t { Idle, Sending, WaitAck };

struct CmdJob
{
  JobState state = JobState::Idle;
  proto::CommandPayload cmd{};
  uint8_t bleCmdId = 0;  // 0 = none
  uint16_t seq = 0;
  uint32_t startMs = 0;
  uint32_t nextTxMs = 0;
  uint8_t txCount = 0;
  uint8_t txStep = 0;           // TX Auto escalation step of the last transmission
  bool heardSinceTx = false;    // valid packet from the receiver since the last transmission
};
static CmdJob gJob;

static const char *kindToStr(proto::CommandKind k)
{
  switch (k)
  {
  case proto::CommandKind::Stop: return "STOP";
  case proto::CommandKind::Start: return "START";
  case proto::CommandKind::RunMinutes: return "RUN";
  case proto::CommandKind::QueryStatus:
  case proto::CommandKind::QueryWake: return "QUERY";
  case proto::CommandKind::ClimateSet: return UI_TXT("KLIMA", "CLIMATE");
  case proto::CommandKind::ClimateOff: return UI_TXT("KLIMA AUS", "CLIMATE OFF");
  default: return "?";
  }
}

static bool jobBusy() { return gJob.state != JobState::Idle; }

static void jobReport(uint8_t stage, uint8_t result)
{
  if (gJobDone && gJob.bleCmdId != 0)
    gJobDone(gJob.bleCmdId, stage, result);
}

static void jobFinish(bool ok, uint8_t result, const char *text)
{
  Serial.printf("[JOB] %s seq=%u after %u tx: %s\n", ok ? "done" : "FAILED", gJob.seq, gJob.txCount, text);
  jobReport(ok ? kStageDone : kStageFailed, result);
  if (gStopSleep == StopSleep::WaitJob)
  {
    if (ok && gJob.cmd.kind == proto::CommandKind::Stop)
    {
      const uint32_t t = millis();
      gStopSleep = StopSleep::WaitRelease;
      gStopSleepAtMs = t + kStopSleepShowMs;
      gStopSleepGiveUpMs = gStopSleepAtMs + kStopSleepReleaseWaitMs;
    }
    else
      gStopSleep = StopSleep::Off;  // failure, timeout or another job: no sleep
  }
  // Query jobs are silent on the display unless they fail.
  if (!(ok && (gJob.cmd.kind == proto::CommandKind::QueryStatus || gJob.cmd.kind == proto::CommandKind::QueryWake)))
  {
    gResultText = ok ? String(kindToStr(gJob.cmd.kind)) : String(kindToStr(gJob.cmd.kind)) + " " + text;
    if (gResultText.length() > wh::kOledCols) gResultText = text;  // the overlay line holds 21 characters
    gResultText.remove(wh::kOledCols);
    gResultOk = ok;
    gResultUntilMs = millis() + 2000;
  }
  gJob.state = JobState::Idle;
  gJob.bleCmdId = 0;
  statusLed.setOff();
}

// Returns false when a job is already running.
static bool startJob(const proto::CommandPayload &cmd, uint8_t bleCmdId)
{
  if (jobBusy())
    return false;
  gJob = CmdJob{};
  gJob.cmd = cmd;
  gJob.bleCmdId = bleCmdId;
  gJob.seq = gSeq++;
  if (gSeq == 0)
    gSeq = 1;  // seq 0 is the receiver's "no command yet" value
  gJob.startMs = millis();
  gJob.nextTxMs = gJob.startMs;
  gJob.state = JobState::Sending;
  statusLed.setBlink(200);
  Serial.printf("[JOB] start %s target=%u minutes=%u seq=%u\n", kindToStr(cmd.kind), cmd.targetC, cmd.minutes, gJob.seq);
  return true;
}

static proto::Packet makeCommandPacket(const proto::CommandPayload &cmd, uint16_t seq)
{
  proto::Packet pkt{};
  pkt.h.magic_version = proto::kMagicVersion;
  pkt.h.type = proto::MsgType::Command;
  pkt.h.src = LORA_NODE_SENDER;
  pkt.h.dst = LORA_NODE_RECEIVER;
  pkt.h.seq = seq;
  pkt.p.cmd = cmd;
  return pkt;
}

// Call every loop iteration. Never blocks.
static void serviceJob(uint32_t now)
{
  if (!jobBusy())
    return;

  // `now` is taken at the top of the loop; a job started later in the same pass (serial, BLE,
  // menu) has startMs > now. Signed difference so that case counts as "just started", not as
  // a wrapped 49-day age that failed the job at once with Timeout.
  if ((int32_t)(now - gJob.startMs) >= (int32_t)kSenderJobTimeoutMs)
  {
    if (gTxAuto)
      gTxAutoSender.onFailed();  // next job starts at the ceiling
    jobFinish(false, kResTimeout, "Timeout");
    return;
  }

  if (gJob.state == JobState::WaitAck && (int32_t)(now - gJob.nextTxMs) >= 0)
    gJob.state = JobState::Sending;

  if (gJob.state == JobState::Sending && (int32_t)(now - gJob.nextTxMs) >= 0 && !loraLink.txBusy())
  {
    // TX power Auto: apply the level of this (re)transmission right before it goes out. setTxPowerDbm()
    // fails while the radio is on air (not the case here, txBusy() was checked) or is not configured: then
    // nothing is sent and the next pass tries again, never at a stale level.
    uint8_t txStepNow = gJob.txStep;
    if (gTxAuto)
    {
      // Escalate only if the receiver was silent since the previous transmission.
      const uint8_t step = gJob.txCount == 0 ? 0 : wh::TxAutoSender::nextStep(gJob.txStep, gJob.heardSinceTx);
      const int level = gTxAutoSender.levelForTx(step);
      if (level != gTxDbm)
      {
        const int from = gTxDbm;
        if (!loraLink.setTxPowerDbm(level))
        {
          gJob.nextTxMs = now + 100;
          return;
        }
        gTxDbm = level;
        if (gJob.txCount > 0)
          Serial.printf("[LORA] auto: TX %d->%d dBm (retry %u)\n", from, level, (unsigned)gJob.txCount + 1);
      }
      txStepNow = step;
    }
    // Same sequence number on every retry. The ACK is the status with lastCmdSeq == seq.
    proto::CommandPayload payload = gJob.cmd;
    payload.txDbm = (uint8_t)gTxDbm;  // the receiver answers at this level
    if (loraLink.send(makeCommandPacket(payload, gJob.seq)))
    {
      statusLed.toggle();
      gJob.txCount++;
      gJob.heardSinceTx = false;
      gJob.txStep = txStepNow;
      if (gJob.txCount == 1)
        jobReport(kStageSent, 0);
      // Retry interval: own airtime + the receiver's reply airtime + margin, so the reply is not
      // lost while we transmit again (lora_airtime.h). Jitter 0..+25 % only lengthens it.
      static const uint32_t kRetryMs = []() {
        const uint32_t cmdAir = lora::airtimeUs(proto::wireSizeFor(sizeof(proto::CommandPayload)),
                                                LORA_SF, (uint32_t)LORA_BW, LORA_CR, lora::kCommandPreambleSyms);
        const uint32_t replyAir = lora::airtimeUs(proto::wireSizeFor(sizeof(proto::StatusPayload)),
                                                  LORA_SF, (uint32_t)LORA_BW, LORA_CR);
        const uint32_t derived = lora::commandRetryMs(cmdAir, replyAir);
        return derived > (uint32_t)SENDER_CMD_RETRY_INTERVAL_MS ? derived : (uint32_t)SENDER_CMD_RETRY_INTERVAL_MS;
      }();
      const uint32_t jitter = (uint32_t)random(26) * kRetryMs / 100;
      gJob.nextTxMs = now + kRetryMs + jitter;
      gJob.state = JobState::WaitAck;
    }
    else
    {
      gJob.nextTxMs = now + 100;  // radio not ready, try again shortly
    }
  }
}

// Called for every valid status from the receiver.
static void onStatusReceived(const wh::DecodedStatus &st)
{
  if (jobBusy() && gJob.txCount > 0 && st.lastCmdSeq == gJob.seq)
  {
    jobReport(kStageAcked, 0);
    if (gTxAuto)
    {
      gTxAutoSender.onAckedAtStep(gJob.txCount, gJob.txStep);
      Serial.printf("[LORA] auto: job ok at %d dBm\n", gTxDbm);
    }
    switch (st.errorCode)
    {
    case wh::kErrNotAdopted: jobFinish(false, kResNotAdopted, "nicht uebernommen"); break;
    case wh::kErrUnsupported: jobFinish(false, kResUnsupported, "nicht unterstuetzt"); break;
    case wh::kErrNoBus: jobFinish(false, kResNoBus, "kein Bus"); break;
    default: jobFinish(true, kResOk, "ok"); break;
    }
  }
}

// ---- Display text helpers ---------------------------------------------------------------------
// The OLED font (u8g2_font_6x12_tr) has no umlauts, so the display uses ae/ue/oe.

static const char *phaseToStr(wh::HeaterPhase p)
{
  switch (p)
  {
  case wh::HeaterPhase::Off: return UI_TXT("Aus", "Off");
  case wh::HeaterPhase::Heating: return UI_TXT("Heizt", "Heating");
  case wh::HeaterPhase::RunOn: return UI_TXT("Nachlauf", "Run-on");
  case wh::HeaterPhase::Ventilating: return UI_TXT("Lueftet", "Vent");
  case wh::HeaterPhase::Error: return UI_TXT("Fehler", "Error");
  default: return "?";
  }
}

static const char *climateStatusToStr(wh::ClimateStatus s)
{
  switch (s)
  {
  case wh::ClimateStatus::Off: return UI_TXT("aus", "off");
  case wh::ClimateStatus::Idle: return UI_TXT("warm genug", "warm enough");
  case wh::ClimateStatus::Starting: return UI_TXT("startet", "starting");
  case wh::ClimateStatus::HeaterRunning: return UI_TXT("heizt", "heating");
  case wh::ClimateStatus::Pause: return UI_TXT("Pause", "pause");
  case wh::ClimateStatus::SensorFault: return UI_TXT("Sensor def.", "sensor fault");
  case wh::ClimateStatus::LowBoardBattery: return UI_TXT("Boardbatt.", "board batt.");
  case wh::ClimateStatus::Failed: return UI_TXT("fehlgeschl.", "failed");
  default: return "?";
  }
}

static String fmtDC(int16_t dC)
{
  if (dC == wh::kUnknownDC)
    return "--";
  return String(dC / 10.0f, 1) + "C";
}

// ---- OLED -------------------------------------------------------------------------------------

static const char *menuLabel(MenuItem item)
{
  switch (item)
  {
  case MenuItem::Start: return UI_TXT("Heizen", "Heat");
  case MenuItem::Stop: return UI_TXT("Aus", "Off");
  case MenuItem::ClimateOn: return UI_TXT("Klima starten", "Start climate");
  case MenuItem::QueryStatus: return UI_TXT("Abfrage", "Query");
  case MenuItem::RangeTest: return "Ping-Pong";
  case MenuItem::TxPower: return UI_TXT("TX-Leistung", "TX power");
  case MenuItem::Setup: return UI_TXT("Einrichten", "Setup");
  case MenuItem::Update: return updateMenuLabel();
  default: return "-";
  }
}

// ---- Range test (ping-pong) -------------------------------------------------------------------
// Menu "Ping-Pong" or serial "ping [n]" / "pingstop". While it runs the OLED shows the live
// statistics and no heater command is sent: the receiver answers every ping with a pong that
// carries the RSSI/SNR it measured. The test needs no heater, only two radios.
static wh::RangeTest gRange;
static uint16_t gRangeLastPongSeq = 0;
static uint32_t gRangeShowUntilMs = 0;  // keep the result on the OLED for a while after the test ended

// Runs in the BLE task and reads the job and range test state of the main loop without a lock: a stale value only
// starts or refuses one update too early or too late.
static bool updateBlocked()
{
  bool b = jobBusy() || gRange.active();
#if defined(ENABLE_BLE) && ENABLE_BLE
  b = b || prov::active();
#endif
  return b;
}

static void rangeStart(uint32_t maxPings)
{
  if (jobBusy())
  {
    Serial.println("[PING] busy: a command is still running");
    return;
  }
  wh::RangeParams p = wh::rangeParamsFor(
      LORA_SF, (uint32_t)LORA_BW, LORA_CR,
      proto::wireSizeFor(0),                            // ping: header + mac
      proto::wireSizeFor(sizeof(proto::PongPayload)),   // pong
      lora::kCommandPreambleSyms);
  p.maxPings = maxPings;
  gRange.start(millis(), p);
  gRangeShowUntilMs = 0;
  senderNoteUserActivity();
  Serial.printf("[PING] start: interval %u ms, timeout %u ms, %s pings\n", (unsigned)p.intervalMs,
                (unsigned)p.timeoutMs, maxPings ? String(maxPings).c_str() : "unlimited");
}

static void rangeStop(const char *why)
{
  if (!gRange.active())
    return;
  gRange.stop();
  gRangeShowUntilMs = millis() + 20000;  // result stays visible for 20 s
  const wh::RangeStats &s = gRange.stats();
  Serial.printf("[PING] %s: sent=%u ok=%u lost=%u late=%u loss=%u.%u%% maxLostStreak=%u\n", why, (unsigned)s.sent,
                (unsigned)s.ok, (unsigned)s.lost, (unsigned)s.late, (unsigned)(s.lossPermille() / 10),
                (unsigned)(s.lossPermille() % 10), (unsigned)s.maxLostStreak);
  if (s.ok)
    Serial.printf("[PING] uplink rssi min/avg/max=%d/%d/%d snr min/avg=%d/%d | downlink rssi min/avg/max=%d/%d/%d snr min/avg=%d/%d | rtt min/avg/max=%d/%d/%d ms\n",
                  (int)s.upRssi.min, (int)s.upRssi.avg(), (int)s.upRssi.max, (int)s.upSnr.min, (int)s.upSnr.avg(),
                  (int)s.downRssi.min, (int)s.downRssi.avg(), (int)s.downRssi.max, (int)s.downSnr.min,
                  (int)s.downSnr.avg(), (int)s.rttMs.min, (int)s.rttMs.avg(), (int)s.rttMs.max);
}

// Sender side of the test: transmit the next ping when it is due, give up on a missing pong.
static void serviceRange(uint32_t now)
{
  if (!gRange.active())
    return;
  // A heater command has priority: it would collide with the pings on the air.
  if (jobBusy())
  {
    rangeStop("aborted by a command");
    return;
  }
  const wh::RangeTest::Event ev = gRange.poll(now);
  if (ev == wh::RangeTest::Event::Lost || ev == wh::RangeTest::Event::Finished)
  {
    const wh::RangeStats &s = gRange.stats();
    Serial.printf("[PING] seq lost (timeout), %u in a row, loss %u.%u%%\n", (unsigned)s.lostStreak,
                  (unsigned)(s.lossPermille() / 10), (unsigned)(s.lossPermille() % 10));
    if (ev == wh::RangeTest::Event::Finished)
    {
      gRangeShowUntilMs = now + 20000;
      Serial.printf("[PING] finished: sent=%u ok=%u lost=%u\n", (unsigned)s.sent, (unsigned)s.ok, (unsigned)s.lost);
    }
    return;
  }
  if (gRange.due(now) && !loraLink.txBusy())
  {
    proto::Packet pkt{};
    pkt.h.magic_version = proto::kMagicVersion;
    pkt.h.type = proto::MsgType::Ping;
    pkt.h.src = LORA_NODE_SENDER;
    pkt.h.dst = LORA_NODE_RECEIVER;
    pkt.h.seq = gSeq;
    if (loraLink.send(pkt))
    {
      statusLed.toggle();
      gRange.onSent(gSeq, now);
      Serial.printf("[PING] -> seq=%u\n", gSeq);
      gSeq++;
      if (gSeq == 0)
        gSeq = 1;
    }
  }
}

// A pong arrived (called from the receive path).
static void onPongReceived(const proto::Packet &pkt, int rssi, float snr, uint32_t now)
{
  const bool ok = gRange.onPong(pkt.p.pong.pingSeq, pkt.p.pong.rssiDbm, pkt.p.pong.snrDb, rssi, (int)snr, now);
  Serial.printf("[PING] <- pong for seq=%u %s up rssi=%d snr=%d | down rssi=%d snr=%.1f\n", pkt.p.pong.pingSeq,
                ok ? "OK" : "(late/stray)", (int)pkt.p.pong.rssiDbm, (int)pkt.p.pong.snrDb, rssi, snr);
  gRangeLastPongSeq = pkt.p.pong.pingSeq;
}

static void renderRangeTest(uint32_t now)
{
  const wh::RangeStats &s = gRange.stats();
  ui.drawProgressBar(0, 0, 0.0f);
  {
    char hdr[24];
    snprintf(hdr, sizeof(hdr), "TX %ddBm ", gTxDbm);
    ui.setLine(0, String(hdr) + (gRange.active() ? (gRange.pending() ? "..." : "") : UI_TXT("(Ende)", "(end)")));
  }
  ui.setLine(1, String("Ping ") + String(s.sent) + " ok " + String(s.ok) + " v " + String(s.lost));
  ui.setLine(2, String(UI_TXT("Verlust ", "Loss ")) + String(s.lossPermille() / 10) + "." + String(s.lossPermille() % 10) + "%");
  if (s.ok == 0)
  {
    ui.setLine(3, UI_TXT("warte auf Pong", "waiting for pong"));
    ui.setLine(4, "");
  }
  else
  {
    ui.setLine(3, String(UI_TXT("Hin  ", "Up   ")) + String(s.upRssi.last) + "dBm " + String(s.upSnr.last) + "dB");
    ui.setLine(4, String(UI_TXT("Rueck ", "Down ")) + String(s.downRssi.last) + "dBm " + String(s.downSnr.last) + "dB");
  }
  if (s.ok == 0)
    ui.setLine(5, s.lostStreak ? String(UI_TXT("Keine Antwort ", "No reply ")) + String(s.lostStreak) + "x" : String(UI_TXT("Taste: Ende", "Button: end")));
  else
    ui.setLine(5, String("RTT ") + String(s.rttMs.last) + "ms min " + String(s.upRssi.min));
  (void)now;
  ui.render();
}

static void renderOled(uint32_t now)
{
  if (gRange.active() || (gRangeShowUntilMs != 0 && (int32_t)(gRangeShowUntilMs - now) > 0))
  {
    renderRangeTest(now);
    return;
  }
  if (menu.getState() == MenuState::Visible)
  {
    static char txLabel[24];
    static String climLabel;
    const char *labels[static_cast<int>(MenuItem::Count)];
    const int total = menu.getItemCount();
    for (int i = 0; i < total && i < static_cast<int>(MenuItem::Count); i++)
    {
      const MenuItem item = menu.getItemAt(i);
      labels[i] = menuLabel(item);
      if (item == MenuItem::ClimateOn)
      {
        climLabel = String(menuLabel(item)) + " " + String(gClimateTargetC) + "C";
        labels[i] = climLabel.c_str();
      }
      else if (item == MenuItem::TxPower)
      {
        wh::txSettingLabel(gTxAuto, gTxDbm, txLabel, sizeof(txLabel));
        labels[i] = txLabel;
      }
    }
    home.drawMenu(labels, total, menu.getSelectedPos(), menu.getLongPressProgress());
    return;
  }

  const uint32_t ageMs = gStatusRxMs ? now - gStatusRxMs : 0;
  gNavInput = wh::HomeInput();
  wh::HomeInput &in = gNavInput;
  in.haveData = gStatusRxMs != 0;
  in.loraOk = gLoraOk;
  in.stale = in.haveData && ageMs > kSenderInactiveHintMs;
  in.remoteCellValid = gBatt.valid();  // the cell of this remote control
  in.remoteCell_mV = gBatt.mV();
  in.rssiValid = in.haveData;
  in.rssi_dBm = gStatus.rssi;
  in.snrValid = in.haveData;
  in.snr_dB = gStatus.snr;
  if (in.haveData)
  {
    wh::OledInput &p = in.p;
    p.phase = gStatus.phase;
    p.powerW = gStatus.powerW;
    p.fuelUsedMl = gStatus.fuelUsedMl;
    p.fuelRate_mlph = gStatus.fuelRate_mlph;
    p.coolant_dC = gStatus.coolant_dC;
    p.interior_dC = gStatus.interior_dC;
    p.interiorValid = gStatus.interiorValid && gStatus.interior_dC != wh::kUnknownDC;
    p.outside_dC = gStatus.outside_dC;
    p.outsideValid = gStatus.outside_dC != wh::kUnknownDC;
    p.starter_mV = gStatus.starter_mV;
    p.starterValid = gStatus.starter_mV != 0;
    p.climateActive = gStatus.climateActive;
    p.climateStatus = gStatus.climateStatus;
    p.climateTargetC = gStatus.climateTargetC;
    p.errorCode = gStatus.errorCode;
    in.assumed = gStatus.assumed;
    in.auxHeater = gStatus.auxHeater && gStatus.phase == wh::HeaterPhase::Heating;
  }

  // Feedback overlay: a running job, then its result for 2 s.
  if (jobBusy())
  {
    char sub[28];
    snprintf(sub, sizeof(sub), "%s %ux", kindToStr(gJob.cmd.kind), (unsigned)gJob.txCount);
    gOverlay.show(wh::OverlayKind::Busy, UI_TXT("Sende...", "Sending..."), sub, now);
  }
  else if (gOverlay.kind == wh::OverlayKind::Busy)
  {
    gOverlay.clear();
  }
  if (!jobBusy() && gResultUntilMs != 0 && (int32_t)(gResultUntilMs - now) > 0 && gOverlay.kind != wh::OverlayKind::Ok &&
      gOverlay.kind != wh::OverlayKind::Fail)
  {
    gOverlay.show(gResultOk ? wh::OverlayKind::Ok : wh::OverlayKind::Fail,
                  gResultOk ? UI_TXT("Gesendet", "Sent") : UI_TXT("Keine Antwort", "No reply"), gResultText.c_str(), now,
                  (uint32_t)(gResultUntilMs - now));
  }
  if (fwu::active())
  {
    char sub[20];
    snprintf(sub, sizeof sub, "%u kB", (unsigned)fwu::progressKb());
    wh::OledOverlay o;
    o.show(wh::OverlayKind::Busy, "FW Update", fwu::progressKb() ? sub : fwu::stageText(fwu::stage()), now);
    home.drawOverlay(o);
    return;
  }
  {
    static uint32_t seenFwSeq = 0;
    bool good = false;
    if (fwu::takeResult(seenFwSeq, good))
    {
      gOverlay.show(good ? wh::OverlayKind::Ok : wh::OverlayKind::Fail, "FW Update", fwu::stageText(fwu::stage()), now,
                    fwu::kResultShowMs);
      senderNoteUserActivity();
    }
  }
#if defined(ENABLE_BLE) && ENABLE_BLE
  {
    char provCode[wprov::kCodeLen + 1];
    uint32_t provLeft = 0;
    if (prov::displayText(provCode, provLeft))
    {
      home.drawSetupCode(provCode, provLeft);
      return;
    }
  }
#endif
  if (gOverlay.active(now))
  {
    home.drawOverlay(gOverlay);
    return;
  }

  const wh::HomePage page = gNav.tick(now, in);
  if (page == wh::HomePage::Home)
    home.drawHome(in);
  else
    home.drawPage(wh::formatHomePage(page, in), wh::homePageCount(in), wh::homePageIndex(page, in));
}

static void requestTxDbm(int dbm, int16_t bleTag);  // see "LoRa TX power" below

// ---- BLE glue (commands from the PWA, results back) -------------------------------------------
#if defined(ENABLE_BLE) && ENABLE_BLE
static uint8_t gBleLastCmdId = 0;
static uint8_t gBleLastCmdResult = 0;

static void bleEmit(uint8_t cmdId, uint8_t stage, uint8_t result)
{
  // Push with timeout 0: never blocks the loop. A full queue drops the event (the PWA times out).
  sbl::shared().events.push(wh::makeBleJobEvent(cmdId, stage, result));
}

// Job hook: sent / acked / done / failed of a job that came from BLE.
static void bleJobDone(uint8_t cmdId, uint8_t stage, uint8_t result)
{
  bleEmit(cmdId, stage, result);
  if (stage == kStageDone || stage == kStageFailed)
  {
    gBleLastCmdId = cmdId;
    gBleLastCmdResult = result;
  }
}

// Takes the commands the NimBLE host queued. One job at a time: while a job runs, further
// commands are answered with Busy (the same code as the receiver).
static void serviceBleCommands()
{
  sbl::Shared &b = sbl::shared();
  rt::Command c;
  while (b.cmdQueue.pop(c))
  {
    senderNoteUserActivity();
    if (c.type == rt::CmdType::TxPower)  // local radio setting, not a LoRa command and not a job
    {
      if (c.targetC != 0 && !wh::validTxDbm(c.targetC))  // 0 = Auto
      {
        bleEmit(c.tag, ble::STAGE_FAILED, (uint8_t)wh::CmdResult::Unsupported);
        continue;
      }
      requestTxDbm(c.targetC, c.tag);
      bleEmit(c.tag, ble::STAGE_QUEUED, (uint8_t)wh::CmdResult::Pending);
      continue;
    }
    proto::CommandPayload p{};
    if (!wh::bleCommandToPayload(c, gLastMinutes, p))
    {
      bleEmit(c.tag, ble::STAGE_FAILED, (uint8_t)wh::CmdResult::Unsupported);
      continue;
    }
    if (!startJob(p, c.tag))
    {
      bleEmit(c.tag, ble::STAGE_FAILED, (uint8_t)wh::CmdResult::Busy);
      continue;
    }
    bleEmit(c.tag, ble::STAGE_QUEUED, (uint8_t)wh::CmdResult::Pending);
  }
  // BLE connect/subscribe counts as activity: keeps the receiver sending status while the PWA looks.
  static uint32_t seenActivity = 0;
  const uint32_t act = b.lastActivityMs.load();
  if (act != seenActivity)
  {
    seenActivity = act;
    senderNoteUserActivity();
  }
}

// Publish the state for bleTask (single writer: the main loop).
static void publishBleSnapshot(uint32_t now)
{
  static uint32_t lastMs = 0;
  if (now - lastMs < 100)
    return;
  lastMs = now;
  sbl::Snap s;
  s.status = gStatus;
  s.rxMs = gStatusRxMs;
  s.lastCmdId = gBleLastCmdId;
  s.lastCmdResult = gBleLastCmdResult;
  s.txDbm = (uint8_t)gTxDbm;
  s.txAuto = gTxAuto;
  sbl::shared().snap.write(s);
}
#endif

// ---- LoRa TX power ------------------------------------------------------------------------------

static void requestTxDbm(int dbm, int16_t bleTag)
{
#if defined(ENABLE_BLE) && ENABLE_BLE
  if (gTxPendingBleTag >= 0)  // an older BLE request is replaced
    bleEmit((uint8_t)gTxPendingBleTag, ble::STAGE_FAILED, (uint8_t)wh::CmdResult::Busy);
#endif
  gTxPending = dbm == 0 ? 0 : (int8_t)wh::clampTxDbm(dbm);  // 0 = Auto
  gTxPendingBleTag = bleTag;
}

// Applies a pending request (the radio must not be on air, otherwise the next pass tries again).
static void serviceTxPower(uint32_t now)
{
  if (gTxPending < 0)
    return;
  const int dbm = gTxPending;
  if (dbm == 0)  // Auto: the radio keeps its level until the next job sets one
  {
    gTxAuto = true;
    Serial.println("[LORA] auto: on");
  }
  else
  {
    if (!loraLink.setTxPowerDbm(dbm))
      return;
    gTxDbm = dbm;
    gTxAuto = false;
  }
  gTxPending = -1;
  char buf[24];
  wh::txSettingLabel(gTxAuto, gTxDbm, buf, sizeof(buf));
  gResultText = buf;
  gResultOk = true;
  gResultUntilMs = now + 2000;
#if defined(ENABLE_BLE) && ENABLE_BLE
  if (gTxPendingBleTag >= 0)
    bleEmit((uint8_t)gTxPendingBleTag, ble::STAGE_DONE, (uint8_t)wh::CmdResult::Ok);
#endif
  gTxPendingBleTag = -1;
}

// ---- Commands from menu / serial ------------------------------------------------

static bool submit(proto::CommandKind kind, uint8_t targetC, uint16_t minutes)
{
  proto::CommandPayload c{};
  c.kind = kind;
  c.targetC = targetC;
  c.minutes = minutes;
  if (!startJob(c, 0))
  {
    Serial.println("[JOB] busy, command ignored");
    gResultText = UI_TXT("Beschaeftigt", "Busy");
    gResultOk = false;
    gResultUntilMs = millis() + 2000;
    return false;
  }
  return true;
}

// Menu: Aus (Stop) is first and covers heater, climate session and range test; there is no separate
// "Klima aus" item. After the Stop job finished Ok and the result overlay was shown for 1.5 s, the sender
// (only the sender, no LoRa command) goes into deep sleep once the button is released. A failed Stop, a
// button press, the menu or a serial line before that cancels the sleep.
static uint32_t gMenuFlashStartMs = 0;
static bool gMenuFlashActive = false;

static void handleMenuSelection(MenuItem item)
{
  Serial.printf("[MENU] Activated: %s (%s)\n", menuItemToStr(item), menuLabel(item));
  senderNoteUserActivity();
  gStopSleep = StopSleep::Off;  // any new selection cancels a pending sleep

  gMenuFlashStartMs = millis();
  gMenuFlashActive = true;
  ui.setInverted(true);
  ui.drawProgressBar(0, 0, 0.0f);

  switch (item)
  {
  case MenuItem::Start: submit(proto::CommandKind::Start, 0, gLastMinutes); break;
  case MenuItem::Stop:
    // "Aus" stops everything: a running range test, and the Stop command ends the heater and the
    // climate session on the receiver (an accepted Stop ends the session there).
    if (gRange.active()) rangeStop("stopped by menu (Aus)");
    if (submit(proto::CommandKind::Stop, 0, 0))
    {
      gStopSleep = StopSleep::WaitJob;
      gStopSleepReleasedMs = 0;
    }
    break;
  case MenuItem::ClimateOn: submit(proto::CommandKind::ClimateSet, gClimateTargetC, gClimateMinutes); break;
  case MenuItem::QueryStatus: submit(proto::CommandKind::QueryWake, 0, 0); break;  // a person asked: wake the bus
  case MenuItem::TxPower:
    requestTxDbm(wh::nextMenuSetting(gTxPending >= 0 ? gTxPending : (gTxAuto ? 0 : gTxDbm)), -1);
    break;
#if defined(ENABLE_BLE) && ENABLE_BLE
  case MenuItem::Setup: prov::request(); break;
#endif
  case MenuItem::Update:
  {
    const uint8_t r = fwu::requestMenu();
    if (r != (uint8_t)wh::CmdResult::Ok)
      gOverlay.show(wh::OverlayKind::Fail, r == (uint8_t)wh::CmdResult::Unsupported ? UI_TXT("Kein WLAN", "No WLAN") : UI_TXT("Beschaeftigt", "Busy"), "", millis());
    break;
  }
  case MenuItem::RangeTest:
    // Toggle: a second activation ends the test and keeps the result on the display for 20 s.
    if (gRange.active())
      rangeStop("stopped by menu");
    else
      rangeStart(0);
    break;
  default: break;
  }
}

static void handleSerialLine(const String &line)
{
  if (line.equalsIgnoreCase("pingstop"))
  {
    if (gRange.active())
      rangeStop("stopped by serial");
    else
      Serial.println("[PING] not running");
  }
  else if (line.startsWith("ping") || line.startsWith("PING"))
  {
    // ping [count]: range test, 0 or no count = until "pingstop" or the menu stops it
    int space = line.indexOf(' ');
    long n = space < 0 ? 0 : line.substring(space + 1).toInt();
    if (n < 0 || n > 100000)
    {
      Serial.println("Usage: ping [count 1..100000]  (no count: until pingstop)");
      return;
    }
    rangeStart((uint32_t)n);
  }
  else if (line.equalsIgnoreCase("stop"))
  {
    submit(proto::CommandKind::Stop, 0, 0);
  }
  else if (line.equalsIgnoreCase("start"))
  {
    submit(proto::CommandKind::Start, 0, gLastMinutes);
  }
  else if (line.equalsIgnoreCase("query"))
  {
    submit(proto::CommandKind::QueryStatus, 0, 0);
  }
#if defined(ENABLE_BLE) && ENABLE_BLE
  else if (line.equalsIgnoreCase("update"))
  {
    // Same as the menu item FW aktualisieren: Ok = started, follow the [fwu] lines.
    const uint8_t r = fwu::requestMenu();
    Serial.printf("[fwu] serial request: %s\n", r == (uint8_t)wh::CmdResult::Ok ? "started"
                  : r == (uint8_t)wh::CmdResult::Unsupported ? "not provisioned" : "busy");
  }
#endif
  else if (line.equalsIgnoreCase("climateoff"))
  {
    submit(proto::CommandKind::ClimateOff, 0, 0);
  }
  else if (line.startsWith("climate") || line.startsWith("CLIMATE"))
  {
    int s1 = line.indexOf(' ');
    int s2 = s1 < 0 ? -1 : line.indexOf(' ', s1 + 1);
    if (s1 < 0 || s2 < 0)
    {
      Serial.println("Usage: climate <targetC 10..24> <minutes 10..480>");
      return;
    }
    int t = line.substring(s1 + 1, s2).toInt();
    int m = line.substring(s2 + 1).toInt();
    if (t < 10 || t > 24 || m < 10 || m > 480)
    {
      Serial.println("climate: target 10..24, minutes 10..480");
      return;
    }
    gClimateTargetC = (uint8_t)t;
    gClimateMinutes = (uint16_t)m;
    submit(proto::CommandKind::ClimateSet, gClimateTargetC, gClimateMinutes);
  }
  else if (line.startsWith("run") || line.startsWith("RUN"))
  {
    int space = line.indexOf(' ');
    if (space < 0)
    {
      Serial.println("Usage: run <minutes>");
      return;
    }
    int minutes = line.substring(space + 1).toInt();
    if (minutes <= 0 || minutes > 480)
    {
      Serial.println("Minutes must be 1..480");
      return;
    }
    gLastMinutes = static_cast<uint16_t>(minutes);
    submit(proto::CommandKind::RunMinutes, 0, gLastMinutes);
  }
  else if (line.startsWith("txpower") || line.startsWith("TXPOWER"))
  {
    String arg = line.length() > 7 ? line.substring(8) : String();
    arg.trim();
    long v = -1;
    if (arg.equalsIgnoreCase("min"))
      v = wh::kTxDbmMin;
    else if (arg.equalsIgnoreCase("std"))
      v = wh::kTxDbmDefault;
    else if (arg.equalsIgnoreCase("power"))
      v = wh::kTxDbmMax;
    else if (arg.equalsIgnoreCase("auto"))
      v = 0;
    else if (arg.length() > 0 && arg.toInt() != 0)
      v = arg.toInt();
    if (v == 0 || wh::validTxDbm((int)v))
      requestTxDbm((int)v, -1);
    else
      Serial.printf("Usage: txpower <2..20> | min | std | power | auto  (now: %s%d dBm)\n", gTxAuto ? "auto " : "", gTxDbm);
  }
  else if (line.equalsIgnoreCase("sleep"))
  {
    gForceSleep = true;  // serviceDeepSleep() acts on it in the same pass
  }
  else
  {
    Serial.println("Unknown command. Use: start | stop | run <min> | climate <C> <min> | climateoff | query | ping [n] | pingstop | txpower <2..20>|min|std|power|auto | sleep");
  }
}

void setup()
{
  Serial.begin(115200);
  while (!Serial && millis() < 1000) {
    yield();  // Wait up to 1s for serial, allow RTOS tasks
  }

  Serial.println("\n\n==================================");
  Serial.println("  WEBASTO LORA SENDER");
  Serial.println("  Device ID: SENDER");
  printBootId(ble::RoleSender);
  Serial.println("==================================");

  statusLed.begin();
  statusLed.setOff();
  senderNoteUserActivity();  // boot (or a button wake from deep sleep) counts as activity

  ui.begin();
  home.begin(ui.display());

  bool ok = loraLink.begin();
  gLoraOk = ok;

  // LoRa key from NVS (secrets::loraKey); random when the sender is not set up
  {
    uint8_t loraKey[wsec::kLoraKeyLen];
    secrets::loraKey(loraKey);
    crypto::AES128CTR::setKey(loraKey);
    memset(loraKey, 0, sizeof loraKey);
  }
  // Random first seq: a status from before this boot cannot carry lastCmdSeq of the first job by chance
  // (1 in 65535). The epoch keeps the counter rising, a wrap starts a new epoch (LoRaLink::send).
  gSeq = (uint16_t)(1 + esp_random() % 0xFFFF);
  Serial.println("[SETUP] AES-128-CTR encryption initialized");

  // Initialize button/menu on GPIO0
  menu.begin(MENU_BUTTON_PIN);
#if defined(ENABLE_BLE) && ENABLE_BLE
  gJobDone = bleJobDone;
  sbl::start(3 * kSenderStatusIntervalMs);
  fwu::begin(updateBlocked, &sbl::shared().events);
#endif
#if defined(ENABLE_BLE) && ENABLE_BLE
  menu.setVisibleMask(kMenuCommonMask | kMenuRangeMask | kMenuTxPowerMask | kMenuSetupMask | kMenuUpdateMask);
#else
  menu.setVisibleMask(kMenuCommonMask | kMenuRangeMask | kMenuTxPowerMask | kMenuUpdateMask);
#endif
  Serial.println("[SETUP] Menu button initialized on GPIO0");

  gBatt.begin();

  // Enable LoRa interrupt LAST to avoid any interference from other setup
  if (ok) {
    loraLink.enableInterrupt();
  }

  Serial.println("Sender ready. Commands: start | stop | run <min> | climate <C> <min> | climateoff | query | update");
}

// Receive path: parse every valid status, overwrite RSSI/SNR with our own values.
static void pumpLoRaRx(uint32_t now)
{
  loraLink.service();
  if (!loraLink.hasPacket())
    return;
  proto::Packet pkt{};
  int rssi = 0;
  float snr = 0;
  if (!loraLink.recv(pkt, rssi, snr))
    return;
  if (pkt.h.src != LORA_NODE_RECEIVER || pkt.h.dst != LORA_NODE_SENDER)
    return;
  // Replay check in RAM only: a recorded status shows old values at most, it switches nothing.
  {
    const uint32_t counter = proto::counterOf(pkt.h);
    if (gRxReplay.check(counter) != wh::ReplayGuard::Verdict::Fresh)
    {
      Serial.printf("[LORA] drop: old receiver packet (counter %u.%u)\n", (unsigned)(counter >> 16),
                    (unsigned)(counter & 0xFFFF));
      return;
    }
    gRxReplay.accept(counter);
  }
  statusLed.toggle();
  if (pkt.h.src == LORA_NODE_RECEIVER && pkt.h.dst == LORA_NODE_SENDER &&
      (pkt.h.type == proto::MsgType::Pong || pkt.h.type == proto::MsgType::Status))
    gJob.heardSinceTx = true;  // link is alive: a retry keeps its TX level
  if (pkt.h.type == proto::MsgType::Pong && pkt.h.src == LORA_NODE_RECEIVER && pkt.h.dst == LORA_NODE_SENDER)
  {
    onPongReceived(pkt, rssi, snr, now);
    return;
  }
  if (pkt.h.type == proto::MsgType::Status && pkt.h.src == LORA_NODE_RECEIVER)
  {
    wh::DecodedStatus st = wh::unpackLoraStatus(pkt.p.status);
    st.rssi = (int8_t)rssi;
    st.snr = (int8_t)snr;
    gStatus = st;
    gStatusRxMs = now ? now : 1;
    Serial.printf("[LOOP] status phase=%u lastCmdSeq=%u job=%u\n", (unsigned)st.phase, st.lastCmdSeq, gJob.seq);
    onStatusReceived(st);
  }
}

// "Aus" follow-up: sleep once the Stop result was shown and the button is released (ext0 wakes on a low
// level, a held button would wake the sender at once). The sleep itself goes through gForceSleep.
static void serviceSleepAfterStop(uint32_t now)
{
  if (gStopSleep == StopSleep::Off)
    return;
  const bool pressed = digitalRead(MENU_BUTTON_PIN) == LOW || menu.getState() == MenuState::Visible;
  if (gStopSleep == StopSleep::WaitJob)
  {
    // The activating press may still be held. A press after its release, or an open menu, is new user activity.
    if (!pressed)
    {
      if (gStopSleepReleasedMs == 0)
        gStopSleepReleasedMs = now ? now : 1;
    }
    else if (gStopSleepReleasedMs != 0 || menu.getState() == MenuState::Visible)
      gStopSleep = StopSleep::Off;
    return;
  }
  if (gStopSleep == StopSleep::Armed)
  {
    if (pressed)
    {
      gStopSleep = StopSleep::Off;  // new user activity
      return;
    }
    gStopSleep = StopSleep::Off;
    gForceSleep = true;  // serviceDeepSleep() acts on it in the same pass
    return;
  }
  // WaitRelease: the activating press may still be held
  if (pressed)
  {
    if (gStopSleepReleasedMs != 0 || menu.getState() == MenuState::Visible)
    {
      gStopSleep = StopSleep::Off;  // pressed again after the release: new user activity
      return;
    }
    if ((int32_t)(now - gStopSleepGiveUpMs) > 0)
    {
      Serial.println("[sleep] Aus: button not released, no sleep");
      gStopSleep = StopSleep::Off;
    }
    return;
  }
  if (gStopSleepReleasedMs == 0)
    gStopSleepReleasedMs = now ? now : 1;
  if ((int32_t)(now - gStopSleepAtMs) >= 0 && (now - gStopSleepReleasedMs) >= kStopSleepDebounceMs)
    gStopSleep = StopSleep::Armed;
}

// Deep sleep (battery): after kSenderDeepSleepMs without activity (button, menu, serial, BLE, a job or a
// result on the display) the sender powers the OLED and the radio down and sleeps until the button
// (GPIO0, low) is pressed. The menu item "Aus" forces it after a successful Stop (serviceSleepAfterStop).
// A wake is a normal boot (about 2 s). Activity: senderNoteUserActivity().
static void enterDeepSleep()
{
  fwu::markValid();  // a planned reset must not roll back a fresh image
  Serial.println("[sleep] idle: deep sleep, button wakes");
  Serial.flush();
  ui.setPowerSave(true);
  loraLink.sleep();
  statusLed.setOff();
  esp_sleep_enable_ext0_wakeup((gpio_num_t)MENU_BUTTON_PIN, 0);
  esp_deep_sleep_start();
}

static void serviceDeepSleep(uint32_t now)
{
  if (gForceSleep)
  {
    gForceSleep = false;
    if (jobBusy() || gRange.active())
      Serial.println("[sleep] refused: a command or the range test is running");
    else
      enterDeepSleep();
    return;
  }
  if (kSenderDeepSleepMs == 0)
    return;
  bool busy = jobBusy() || gRange.active() || menu.getState() == MenuState::Visible ||
              digitalRead(MENU_BUTTON_PIN) == LOW || gOverlay.active(now) ||
              (gResultUntilMs != 0 && (int32_t)(gResultUntilMs - now) > 0);
#if defined(ENABLE_BLE) && ENABLE_BLE
  busy = busy || sbl::shared().connected.load() || prov::active() || fwu::active();
#endif
  if (busy)
  {
    gUserActivityMs = now;  // the idle time starts when the last of these ends
    return;
  }
  // signed: gUserActivityMs may be newer than `now` (set by millis() later in this pass, e.g. by a serial line)
  if ((int32_t)(now - gUserActivityMs) < (int32_t)kSenderDeepSleepMs)
    return;
  enterDeepSleep();
}

// Keep-alive: the receiver transmits only while a sender is active (packet younger than 30 min).
// While the user is active, query when the last status is older than kSenderKeepaliveMs.
// Without any status yet, retry once a minute.
static void serviceKeepalive(uint32_t now)
{
  static uint32_t lastTryMs = 0;
  static bool tried = false;
  if (!gUserActive || jobBusy() || gRange.active())
    return;
  const bool statusOld = gStatusRxMs == 0 || (now - gStatusRxMs) > kSenderKeepaliveMs;
  const uint32_t retryMs = gStatusRxMs == 0 ? 60000UL : kSenderKeepaliveMs;
  if (statusOld && !(tried && (now - lastTryMs) < retryMs))
  {
    proto::CommandPayload c{};
    c.kind = proto::CommandKind::QueryStatus;
    if (startJob(c, 0))
    {
      tried = true;
      lastTryMs = now;
    }
  }
}

// One pass of the sender main loop. Never blocks (no delay, no waiting loops).
static void senderLoopOnce()
{
  const uint32_t now = millis();

  pumpLoRaRx(now);

  String line = readLineNonBlocking();
  if (line.length() > 0)
  {
    senderNoteUserActivity();
    gStopSleep = StopSleep::Off;
    handleSerialLine(line);
  }

  statusLed.update();

  if (gMenuFlashActive && now - gMenuFlashStartMs >= 150)
  {
    ui.setInverted(false);
    gMenuFlashActive = false;
  }

  menu.update();
  if (menu.getState() == MenuState::Visible || digitalRead(MENU_BUTTON_PIN) == LOW)
    senderNoteUserActivity();
  if (menu.consumePageRequest())
  {
    // Short press: next page. The page logic needs the current data, so it is recomputed at render time.
    gNav.press(now, gNavInput);
  }
  // signed: gUserActivityMs may be newer than `now` (set by millis() earlier in this pass)
  if (gUserActive && (int32_t)(now - gUserActivityMs) > (int32_t)kSenderUserActiveMs)
    gUserActive = false;

  MenuItem activatedItem;
  if (menu.isItemActivated(activatedItem))
    handleMenuSelection(activatedItem);

#if defined(ENABLE_BLE) && ENABLE_BLE
  serviceBleCommands();
#endif
  serviceTxPower(now);
  serviceJob(now);
  serviceRange(now);
  serviceKeepalive(now);
#if defined(ENABLE_BLE) && ENABLE_BLE
  publishBleSnapshot(now);
#endif
  if (now > 20000) fwu::markValid();
  serviceSleepAfterStop(now);
  serviceDeepSleep(now);
  gBatt.update(now);

  // OLED refresh: faster in the menu (progress bar), slower otherwise. I2C, short.
  static uint32_t lastUiMs = 0;
  const uint32_t uiInterval = (menu.getState() == MenuState::Visible) ? 50 : 250;
  if (now - lastUiMs > uiInterval)
  {
    lastUiMs = now;
    renderOled(now);
  }
}

void loop()
{
  senderLoopOnce();
}
