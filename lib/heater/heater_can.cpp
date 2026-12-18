#include "heater_can.h"

#if !defined(HEATER_TRANSPORT_WBUS) || !HEATER_TRANSPORT_WBUS

#include <Arduino.h>
#include <driver/gpio.h>
#include <driver/twai.h>

#include "task_stacks.h"
#include "task_utils.h"

namespace heater {

namespace {
constexpr uint32_t kTickMs = 10;  // the 256 entry RX queue holds about 0.8 s at 330 frames/s
constexpr uint32_t kPublishMs = 100;
constexpr uint32_t kReinstallMs = 1000;
constexpr uint32_t kRetryGapMs = 2000;
constexpr uint32_t kHealthWindowMs = 600000;  // bus-off: four within this window make the transport unhealthy
// A short RX burst loss (a flash erase at boot stalls canTask for a few hundred ms, 330 frames/s fill the
// 64 entry queue) must not block the climate controller for 10 minutes. The counter stays in the "can" console.
constexpr uint32_t kOverflowWindowMs = 10000;
constexpr int kMaxFramesPerTick = 64;
constexpr uint32_t kSuspendedTickMs = 100;  // canTask period while suspended (lets light sleep run)
constexpr uint32_t kDiagMs = 250;           // refresh of the CanDiag snapshot for the serial console
constexpr uint32_t kRxSilentMs = 1500;      // no frame for this long: the bus counts as asleep in the log
// Active, bus silent this long (and as long since the last install), nothing to send: the driver is uninstalled
// ("parked") so its APB lock lets the power manager lower the clock. canTask then samples CAN RX every tick and
// installs again at the first dominant level (docs/power.md, CAN parked while the bus sleeps).
constexpr uint32_t kParkSilentMs = 3000;

#ifndef CAN_PARK_WHEN_SILENT
// 1 = uninstall the TWAI driver in Active while the bus is silent (see kParkSilentMs). 0 = keep it installed.
#define CAN_PARK_WHEN_SILENT 1
#endif

#ifndef CAN_TX_SINGLE_SHOT
// 0 = auto retransmit (same as the proven sniffer firmware). A frame sent to a sleeping bus is
// repeated until a waking node ACKs it. 1 = single shot (no retransmission, no ACK retries).
#define CAN_TX_SINGLE_SHOT 0
#endif
}  // namespace

HeaterCan::HeaterCan() : fsm_(*this), mb_(kMbEmpty), droppedEvents_(0), busOffTotal_(0), maxGapMs_(0) {
  monitor_.enableWakePoll = (CAN_WAKE_POLL != 0);
}

bool HeaterCan::begin() {
  // First thing: keep the transceiver's TXD recessive until the TWAI driver owns the pin.
  pinMode(CAN_TX_PIN, OUTPUT);
  digitalWrite(CAN_TX_PIN, HIGH);
  if (CAN_RS_PIN >= 0) {
    pinMode(CAN_RS_PIN, OUTPUT);
    digitalWrite(CAN_RS_PIN, HIGH);  // standby = listen only
  }
  if (!events_.valid()) return false;
  const bool ok = install(false);
  rt::TaskSpec spec = {"canTask", &HeaterCan::taskEntry, rt::kStackCan, 5, 1, this};
  const bool task = rt::startTask(spec) != nullptr;
  return ok && task;
}

bool HeaterCan::submit(const HeaterRequest& r) {
  uint8_t expected = kMbEmpty;
  if (!mb_.compare_exchange_strong(expected, kMbWriting, std::memory_order_acq_rel)) return false;
  req_ = r;
  mb_.store(kMbPending, std::memory_order_release);
  return true;
}

wh::HeaterSnapshot HeaterCan::snapshot() const {
  wh::HeaterSnapshot s;
  snap_.read(s);
  return s;
}

// ---------------------------------------------------------------------------------------------
// TWAI driver (canTask only, after begin() returned)
// ---------------------------------------------------------------------------------------------

void HeaterCan::uninstall() {
  if (!installed_) return;
  twai_stop();
  twai_driver_uninstall();
  installed_ = false;
  started_ = false;
}

bool HeaterCan::install(bool normal) {
  // Leaving normal mode: the TWAI counters tell whether the frames were ACKed (TEC rises and
  // msgs_to_tx stays above 0 when nobody acknowledges).
  if (installed_ && normal_ && !normal) logStatus();
  uninstall();
  if (CAN_RS_PIN >= 0) {
    digitalWrite(CAN_RS_PIN, normal ? LOW : HIGH);
    d_.rsLevel = normal ? 0 : 1;
  }

  twai_timing_config_t timing = TWAI_TIMING_CONFIG_100KBITS();
#if CAN_BITRATE != 100000
#error "HeaterCan supports 100 kbit/s only (Komfort-CAN)"
#endif
  twai_general_config_t g = TWAI_GENERAL_CONFIG_DEFAULT(
      (gpio_num_t)CAN_TX_PIN, (gpio_num_t)CAN_RX_PIN, normal ? TWAI_MODE_NORMAL : TWAI_MODE_LISTEN_ONLY);
  g.rx_queue_len = 256;  // 330 frames/s: 64 entries last only 190 ms, canTask stands still during a flash erase
  g.tx_queue_len = normal ? 8 : 0;
  g.intr_flags = ESP_INTR_FLAG_LEVEL1 | ESP_INTR_FLAG_IRAM;  // needs CONFIG_TWAI_ISR_IN_IRAM (sdkconfig.defaults)
  g.alerts_enabled = TWAI_ALERT_BUS_ERROR | TWAI_ALERT_RX_QUEUE_FULL | TWAI_ALERT_BUS_OFF |
                     TWAI_ALERT_BUS_RECOVERED | TWAI_ALERT_TX_FAILED | TWAI_ALERT_ERR_PASS |
                     TWAI_ALERT_TX_SUCCESS | TWAI_ALERT_ARB_LOST;
  twai_filter_config_t f = TWAI_FILTER_CONFIG_ACCEPT_ALL();

  const esp_err_t e1 = twai_driver_install(&g, &timing, &f);
  if (e1 != ESP_OK) {
    pushLog(LogCode::Install, normal, 0, (uint32_t)e1);
    return false;
  }
  const esp_err_t e2 = twai_start();
  if (e2 != ESP_OK) {
    twai_driver_uninstall();
    pushLog(LogCode::Install, normal, 1, (uint32_t)e2);
    return false;
  }
  installed_ = true;
  started_ = true;
  normal_ = normal;
  installedAt_ = millis();
  pushLog(LogCode::Install, normal, 2, 0);
  return true;
}

void HeaterCan::pushLog(LogCode code, uint32_t a, uint32_t b, uint32_t c) {
  LogEvent e;
  e.ms = millis();
  e.code = code;
  e.v[0] = a;
  e.v[1] = b;
  e.v[2] = c;
  log_.push(e);  // full: the newest line is dropped, the console counts nothing here
}

void HeaterCan::logStatus() {
  twai_status_info_t s;
  if (twai_get_status_info(&s) != ESP_OK) return;
  pushLog(LogCode::Status, (uint32_t)s.state, (uint32_t)s.tx_error_counter | ((uint32_t)s.rx_error_counter << 16),
          (uint32_t)s.msgs_to_tx | ((uint32_t)(s.tx_failed_count > 0xFFFF ? 0xFFFF : s.tx_failed_count) << 16));
}

void HeaterCan::noteFrame(const wh::Frame& f, uint32_t now) {
  d_.rxFrames++;
  d_.lastRxMs = now;
  if (f.id == wh::kIdMode && f.dlc >= 2) {
    d_.last5D3[0] = f.d[0];
    d_.last5D3[1] = f.d[1];
    d_.last5D3Ms = now;
    d_.seen5D3 = true;
  } else if (f.id == wh::kIdStatus && f.dlc >= 8) {
    for (int i = 0; i < 8; i++) d_.last3E5[i] = f.d[i];
    d_.last3E5Ms = now;
    d_.seen3E5 = true;
  }
  if (rxSilent_) {  // first frame after silence
    rxSilent_ = false;
    pushLog(LogCode::Bus, 1, f.id, 0);
  }
}

void HeaterCan::updateDiag(uint32_t now) {
  d_.installed = installed_;
  d_.normal = normal_;
  d_.suspended = suspended_;
  d_.parked = parked_;
  d_.busOff = busOffTotal_.load();
  d_.uptimeMs = now;
  d_.twaiState = 0xFF;
  d_.rxLevel = 0xFF;
  if (installed_) {
    twai_status_info_t s;
    if (twai_get_status_info(&s) == ESP_OK) {
      d_.twaiState = (uint8_t)s.state;
      d_.tec = (uint16_t)s.tx_error_counter;
      d_.rec = (uint16_t)s.rx_error_counter;
      d_.msgsToTx = s.msgs_to_tx;
      d_.rxQueued = s.msgs_to_rx;
      d_.rxMissed = s.rx_missed_count;
      d_.busErrors = s.bus_error_count;
    }
    d_.rxLevel = (uint8_t)gpio_get_level((gpio_num_t)CAN_RX_PIN);
  }
  diagBuf_.write(d_);
  lastDiag_ = now;
}

bool HeaterCan::setNormalMode(bool on) {
#if !CAN_ALLOW_TX
  if (on) return false;  // listen-only build: never transmit
#endif
  if (installed_ && started_ && normal_ == on) return true;
  return install(on);
}

bool HeaterCan::send(const wh::Frame& f) {
  // The only transmit path in this firmware.
#if !CAN_ALLOW_TX
  (void)f;
  return false;
#else
  if (!installed_ || !normal_) return false;
  twai_message_t m = {};
  m.identifier = f.id;
  m.extd = 0;
  m.data_length_code = f.dlc > 8 ? 8 : f.dlc;
#if CAN_TX_SINGLE_SHOT
  m.ss = 1;
#endif
  for (uint8_t i = 0; i < m.data_length_code; i++) m.data[i] = f.d[i];
  // At most 20 ms wait for a free TX slot (documented exception to "no blocking").
  const bool queued = twai_transmit(&m, pdMS_TO_TICKS(20)) == ESP_OK;
  uint32_t lo = 0, hi = 0;
  for (int i = 0; i < 4; i++) lo |= (uint32_t)m.data[i] << (8 * i);
  for (int i = 4; i < 8; i++) hi |= (uint32_t)m.data[i] << (8 * (i - 4));
  d_.txQueued += queued ? 1 : 0;
  d_.lastTxMs = millis();
  pushLog(LogCode::Tx, (uint32_t)m.identifier | ((uint32_t)m.data_length_code << 16) | ((uint32_t)queued << 24), lo, hi);
  return queued;
#endif
}

void HeaterCan::drainRx(uint32_t now, bool& got) {
  twai_message_t m;
  for (int i = 0; i < kMaxFramesPerTick && twai_receive(&m, 0) == ESP_OK; i++) {
    if (m.extd || m.rtr) continue;
    wh::Frame f;
    f.id = m.identifier;
    f.dlc = m.data_length_code > 8 ? 8 : m.data_length_code;
    for (uint8_t k = 0; k < f.dlc; k++) f.d[k] = m.data[k];
    fsm_.onFrame(f, now);
    monitor_.onFrame(f, now);
    noteFrame(f, now);
    got = true;
  }
}

void HeaterCan::handleAlerts(uint32_t now) {
  uint32_t a = 0;
  if (twai_read_alerts(&a, 0) != ESP_OK) return;
  if (a & TWAI_ALERT_TX_SUCCESS) {  // somebody ACKed our frame
    d_.txOk++;
    pushLog(LogCode::TxResult, 1);
  }
  if (a & TWAI_ALERT_TX_FAILED) {
    d_.txFailed++;
    pushLog(LogCode::TxResult, 2);
  }
  if (a & TWAI_ALERT_ARB_LOST) {
    d_.arbLost++;
    pushLog(LogCode::TxResult, 3);
  }
  if (a & TWAI_ALERT_ERR_PASS) {
    d_.errPass++;
    pushLog(LogCode::Alert, 1);
  }
  if (a & TWAI_ALERT_BUS_RECOVERED) pushLog(LogCode::Alert, 3);
  if (a & TWAI_ALERT_RX_QUEUE_FULL) {
    d_.queueFull++;
    pushLog(LogCode::Alert, 4);
    overflowSeen_ = true;
    overflowAt_ = now;
  }
  if (a & TWAI_ALERT_BUS_OFF) {
    pushLog(LogCode::Alert, 2);
    busOffTotal_++;
    // keep the last 4 bus-off times, newest at the end
    for (int i = 0; i < 3; i++) busOffAt_[i] = busOffAt_[i + 1];
    busOffAt_[3] = now;
    if (busOffN_ < 4) busOffN_++;
    fsm_.onBusEvent(true, now);  // finishes a running command with BusOff, back to listen-only
    if (installed_) twai_initiate_recovery();
  }
  if (a & TWAI_ALERT_BUS_RECOVERED) {
    if (installed_) twai_start();
    started_ = true;
    fsm_.onBusEvent(false, now);
  }
}

void HeaterCan::updateHealth(uint32_t now) {
  bool busOffBad = busOffN_ >= 4 && (uint32_t)(now - busOffAt_[0]) <= kHealthWindowMs;
  bool overflowBad = overflowSeen_ && (uint32_t)(now - overflowAt_) <= kOverflowWindowMs;
  if (busOffBad) {
    healthy_ = false;
    healthDetail_ = 1;
  } else if (overflowBad) {
    healthy_ = false;
    healthDetail_ = 2;
  } else if (!installed_ && !suspended_ && !parked_) {
    healthy_ = false;
    healthDetail_ = 3;  // driver not running: no frames can be received
  } else {
    healthy_ = true;
    healthDetail_ = 0;
  }
}

// ---------------------------------------------------------------------------------------------
// Requests
// ---------------------------------------------------------------------------------------------

void HeaterCan::pushEvent(const HeaterEvent& e) {
  if (events_.push(e)) return;
  HeaterEvent dropped;
  events_.pop(dropped);  // drop the oldest, count it
  droppedEvents_++;
  events_.push(e);
}

void HeaterCan::finishRequest(wh::CmdResult r, uint32_t now) {
  HeaterEvent e;
  e.req = req_;
  e.result = r;
  pushLog(LogCode::Request,
          (uint32_t)req_.kind | ((uint32_t)req_.src << 8) | ((uint32_t)r << 16) | (1u << 24), d_.txOk, d_.txFailed);
  monitor_.noteCommandResult(req_.kind, r, now);
  requestActive_ = false;
  retryWait_ = false;
  pushEvent(e);
  mb_.store(kMbEmpty, std::memory_order_release);  // after the event: owner sees it when !busy()
}

void HeaterCan::startPending(uint32_t now) {
  if (mb_.load(std::memory_order_acquire) != kMbPending) return;
  if (fsm_.busy()) return;  // our own wake is still running; the request waits at most 3 s
  mb_.store(kMbRunning, std::memory_order_release);
  requestActive_ = true;
  retryWait_ = false;
  retriesLeft_ = req_.kind == wh::CmdKind::Stop ? 2 : (req_.kind == wh::CmdKind::Heat ? 1 : 0);
  const wh::CmdResult r = fsm_.request(req_.kind, now);
  if (r != wh::CmdResult::Pending) finishRequest(r, now);  // Unsupported (Vent) or Busy
}

void HeaterCan::onFsmResult(wh::CmdResult r, uint32_t now) {
  if (r == wh::CmdResult::NotAdopted && retriesLeft_ > 0) {
    retriesLeft_--;
    retryWait_ = true;
    retryAt_ = now + kRetryGapMs;
    return;
  }
  finishRequest(r, now);
}

void HeaterCan::publish(uint32_t now) {
  wh::HeaterSnapshot s = monitor_.snapshot();
  s.healthy = healthy_;
  s.healthDetail = healthDetail_;
  snap_.write(s);
  lastPublish_ = now;
}

// ---------------------------------------------------------------------------------------------
// canTask
// ---------------------------------------------------------------------------------------------

void HeaterCan::taskEntry(void* arg) {
  static_cast<HeaterCan*>(arg)->run();
  vTaskDelete(nullptr);
}

void HeaterCan::run() {
  rt::LoopTimer timer(kTickMs);
  uint32_t lastRun = millis();
  for (;;) {
    const uint32_t now = millis();
    const uint32_t gap = now - lastRun;
    lastRun = now;
    if (gap > maxGapMs_.load(std::memory_order_relaxed)) maxGapMs_.store(gap, std::memory_order_relaxed);

    // Suspend only while idle; a pending request resumes the driver at once.
    const bool idle = !requestActive_ && !retryWait_ && !fsm_.busy() && mb_.load(std::memory_order_acquire) == kMbEmpty;
    if (suspendReq_.load() && idle) {
      if (!suspended_) {
        parked_ = false;
        uninstall();
        pinMode(CAN_TX_PIN, OUTPUT);
        digitalWrite(CAN_TX_PIN, HIGH);  // recessive while the driver is gone
        suspended_ = true;
        updateHealth(now);
        publish(now);
      }
      vTaskDelay(pdMS_TO_TICKS(kSuspendedTickMs));
      continue;
    }
    if (suspended_) {
      suspended_ = false;
      lastInstallTry_ = now;
      install(false);
      timer = rt::LoopTimer(kTickMs);  // no catch-up burst after the slow ticks
    }

#if CAN_PARK_WHEN_SILENT
    if (parked_) {
      // A dominant level (bus wakes) or work to do (request, retry, our own wake poll): back to listen-only. The FSM
      // installs normal mode itself when it sends.
      const bool dominant = gpio_get_level((gpio_num_t)CAN_RX_PIN) == 0;
      if (dominant || !idle || (CAN_WAKE_POLL && monitor_.wantWake(now))) {
        parked_ = false;
        pushLog(LogCode::Park, 0, dominant);
        lastInstallTry_ = now;
        install(false);
      }
    } else if (installed_ && !normal_ && idle && rxSilent_ && (uint32_t)(now - d_.lastRxMs) >= kParkSilentMs &&
               (uint32_t)(now - installedAt_) >= kParkSilentMs) {
      uninstall();
      pinMode(CAN_TX_PIN, OUTPUT);
      digitalWrite(CAN_TX_PIN, HIGH);  // recessive while the driver is gone
      gpio_input_enable((gpio_num_t)CAN_RX_PIN);
      parked_ = true;
      pushLog(LogCode::Park, 1, 0);
    }
#endif

    if (!installed_ && !parked_) {
      // driver failed or is gone: retry in listen-only mode, no frames are sent
      if ((uint32_t)(now - lastInstallTry_) >= kReinstallMs) {
        lastInstallTry_ = now;
        install(false);
      }
    }

    bool got = false;
    if (installed_) {
      drainRx(now, got);
      handleAlerts(now);
    }

    startPending(now);
    if (retryWait_ && (int32_t)(now - retryAt_) >= 0) {
      retryWait_ = false;
      const wh::CmdResult r = fsm_.request(req_.kind, now);
      if (r != wh::CmdResult::Pending) finishRequest(r, now);
    }

    fsm_.tick(now);
    wh::CmdResult res;
    uint8_t frames;
    bool fsmDone = false;
    if (fsm_.takeResult(res, frames)) {
      fsmDone = true;
      if (requestActive_) {
        onFsmResult(res, now);
      } else {
        pushLog(LogCode::Request, (uint32_t)wh::CmdKind::Wake | ((uint32_t)res << 16), d_.txOk, d_.txFailed);
        wakeActive_ = false;  // own poll wake: nobody waits for it, the log is the only trace
      }
    }
    (void)fsmDone;

    monitor_.tick(now);

    if (!rxSilent_ && (uint32_t)(now - d_.lastRxMs) > kRxSilentMs) {  // the bus went quiet
      rxSilent_ = true;
      pushLog(LogCode::Bus, 0, 0, 0);
    }
    if ((uint32_t)(now - lastDiag_) >= kDiagMs) updateDiag(now);

    // Wake policy: only when nothing else is running.
    if (CAN_WAKE_POLL && !requestActive_ && !fsm_.busy() && mb_.load(std::memory_order_acquire) == kMbEmpty &&
        monitor_.wantWake(now)) {
      if (fsm_.request(wh::CmdKind::Wake, now) == wh::CmdResult::Pending) {
        wakeActive_ = true;
        monitor_.noteWake(now);
      }
    }

    updateHealth(now);
    if (got || (uint32_t)(now - lastPublish_) >= kPublishMs) publish(now);

    timer.waitNext();
  }
}

// ---------------------------------------------------------------------------------------------

IHeater& instance() {
  static HeaterCan inst;
  return inst;
}

}  // namespace heater

#endif  // !HEATER_TRANSPORT_WBUS
