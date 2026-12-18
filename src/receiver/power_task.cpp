// powerTask (core 0, prio 2, 200 ms): drives wh::PowerPolicy and applies its outputs. Only with
// Automatic light sleep (IDF build, docs/power.md).
//  - esp_pm_configure(240 MHz max, crystal frequency min, light sleep on). The CPU sleeps whenever no task is ready and no
//    driver holds a PM lock: TWAI (suspended in Sleep), BLE (stopped in Sleep, no 32 kHz crystal).
//  - Sleep: all LoopTimers wait at least kSleepFloorMs, so the idle task gets long gaps.
//  - Wake sources: DIO0 high (LoRa RxDone/TxDone), button low, the timer of the next passive window.
#include "blelog.h"
#include "receiver_ctx.h"

#include <Arduino.h>
#include <driver/gpio.h>
#include <esp_pm.h>
#include <esp_sleep.h>
#include <esp_timer.h>
#include <soc/rtc.h>
#include <xtensa/hal.h>

#include "fw_update.h"
#include "heater_iface.h"
#ifdef ENABLE_MQTT_CONTROL
#include "net_task.h"
#endif
#include "power_policy.h"
#include "task_utils.h"

namespace rx {
namespace {

constexpr uint32_t kPeriodMs = 200;
constexpr uint32_t kSleepFloorMs = RX_SLEEP_FLOOR_MS;  // also the LoRa CAD scan period
constexpr uint32_t kStack = 3072;

// OLED timeout inside Active: the display goes dark this long after the last button press, routed
// command, LoRa request or the start of Active. A lit SSD1306 costs 5 to 39 mA depending on the page
// (docs/power.md, Current measurement). A button press lights it again.
#ifndef RX_OLED_IDLE_MS
#define RX_OLED_IDLE_MS (10UL * 60UL * 1000UL)
#endif
constexpr uint32_t kOledIdleMs = RX_OLED_IDLE_MS;
// The display dims this long after the last activity (contrast RX_OLED_DIM_CONTRAST, ui_task.cpp); 0 = never.
// Activity (button, command, LoRa request, wake) and an active error bring it back at once.
#ifndef RX_OLED_DIM_MS
#define RX_OLED_DIM_MS 60000UL
#endif
constexpr uint32_t kOledDimMs = RX_OLED_DIM_MS;

const char* stateName(wh::PowerState s) {
  switch (s) {
    case wh::PowerState::Sleep: return "sleep";
    case wh::PowerState::Passive: return "passive";
    default: return "active";
  }
}

// Keeps the receiver Active while the heater runs or a request is in flight. An active climate session
// does NOT: ctrlTask keeps running in Sleep (at the sleep floor of 500 ms), the DS18B20 is read every
// 5 s and the controller decides. A start request (or the bus wake before it) makes h.busy() true,
// which brings the receiver to Active, and Heating then keeps it there. Holding Active for the whole
// session of up to 8 h would cost about 140 mA instead of 20 mA.
bool heaterBusy(const wh::SystemSnapshot& s, heater::IHeater& h) {
  const wh::HeaterPhase p = s.heater.phase;
  return h.busy() || p == wh::HeaterPhase::Heating || p == wh::HeaterPhase::RunOn ||
         p == wh::HeaterPhase::Ventilating;
}

// GPIO0 press latch. The UI task polls the button only every 100 ms in Sleep and misses a short
// press. gpio_wakeup_enable() turns the pin interrupt into a low-level one, so the ISR switches
// itself off (else it fires continuously while the button is held) and powerTask re-arms it once
// the button is released.
void IRAM_ATTR onButton() {
  ctx().buttonCount.fetch_add(1);
  gpio_intr_disable((gpio_num_t)MENU_BUTTON_PIN);
}

void armButton() {
  gpio_wakeup_enable((gpio_num_t)MENU_BUTTON_PIN, GPIO_INTR_LOW_LEVEL);
  gpio_intr_enable((gpio_num_t)MENU_BUTTON_PIN);
}

// Highest CPU clock of the power manager (80, 160 or 240). BLE and the WiFi driver hold the maximum while
// they run, so this is the Active clock. Build flag, see docs/power.md ("CPU clock").
#ifndef RX_CPU_MAX_MHZ
#define RX_CPU_MAX_MHZ 160
#endif
static_assert(RX_CPU_MAX_MHZ == 80 || RX_CPU_MAX_MHZ == 160 || RX_CPU_MAX_MHZ == 240,
              "RX_CPU_MAX_MHZ must be 80, 160 or 240");

void configureWake() {
  esp_pm_config_esp32_t pm = {};
  pm.max_freq_mhz = RX_CPU_MAX_MHZ;
  // XTAL: 26 MHz on the TTGO (a fixed 40 is no valid divider of it, esp_pm_configure fails).
  pm.min_freq_mhz = (int)rtc_clk_xtal_freq_get();
  pm.light_sleep_enable = true;
  const esp_err_t e = esp_pm_configure(&pm);
  blelog::logf("[power] esp_pm_configure: %s\n", esp_err_to_name(e));
  // GPIO wake is level only. DIO0 shares int_type with the LoRa ISR: high level instead of a rising
  // edge. The ISR clears the SX1276 IRQ flags, which drops DIO0, so the level IRQ does not repeat.
  gpio_wakeup_enable((gpio_num_t)LORA_DIO0, GPIO_INTR_HIGH_LEVEL);
  attachInterrupt(MENU_BUTTON_PIN, onButton, FALLING);
  armButton();
  esp_sleep_enable_gpio_wakeup();
}

#ifdef RX_POWER_STATS
// Proof of sleep: the CPU cycle counter stops in light sleep, esp_timer does not. Mean CPU MHz over
// the window = cycles / microseconds: 240 (or 26 at the PM minimum) means awake, far below the
// minimum means asleep most of the time. Also lists the PM locks that keep the CPU from sleeping.
void reportSleepStats(bool sleep) {
  static int64_t t0 = 0;
  static uint32_t c0 = 0;
  const int64_t t = esp_timer_get_time();
  const uint32_t c = xthal_get_ccount();
  if (t0 == 0) {
    t0 = t;
    c0 = c;
    return;
  }
  if (t - t0 < 10000000LL) return;
  const uint32_t dc = c - c0;  // wraps every 17 s at 240 MHz: fine for a 10 s window
  blelog::logf("[power] %s: mean CPU %.1f MHz over %.1f s (awake share of 26 MHz: %.0f %%)\n",
                sleep ? "sleep" : "awake", (double)dc / (double)(t - t0), (double)(t - t0) / 1e6,
                100.0 * (double)dc / (26.0 * (double)(t - t0)));
  if (sleep) {
    esp_pm_dump_locks(stdout);
    static char buf[1024];
    vTaskGetRunTimeStats(buf);  // cumulative since boot: compare two dumps
    blelog::logf("[power] task time (us, %% of total):\n%s\n", buf);
  }
  t0 = t;
  c0 = c;
}
#endif  // RX_POWER_STATS

void powerTaskFn(void*) {
  Ctx& c = ctx();
  heater::IHeater& h = heater::instance();
  wh::PowerParams params;
#ifdef RX_ACTIVE_IDLE_MS
  params.activeIdleMs = RX_ACTIVE_IDLE_MS;  // bench: do not wait 10 min for the first sleep
#endif
#ifdef RX_VEHICLE_OFF_HOLD_MS
  // bench: other wait after the ignition went off than the defaults (90 s with the advertising burst, else 30 s)
  params.vehicleOffHoldMs = RX_VEHICLE_OFF_HOLD_MS;
  params.vehicleOffBurstHoldMs = RX_VEHICLE_OFF_HOLD_MS;
#endif
#if !(defined(ENABLE_BLE) && ENABLE_BLE)
  params.ignitionOffBurst = false;  // no BLE, no advertising burst, no reason for the longer wait
#endif
#ifdef RX_PASSIVE_INTERVAL_MS
  params.passiveIntervalMs = RX_PASSIVE_INTERVAL_MS;  // bench: do not wait 12 h for a passive window
#endif
#ifdef WEBASTO_NO_WIFI
  params.passiveWindows = false;  // they exist to publish over WiFi; a CAN wake only peeks (docs/power.md)
#endif
  wh::PowerPolicy policy(params);
  rt::LoopTimer timer(kPeriodMs);
  uint32_t now = millis();
  policy.begin(now);
  configureWake();

  uint32_t lastLora = c.lastSenderRequestMs.load();
  uint32_t lastCmd = c.cmdCount.load();
  uint32_t lastClimateWake = c.climateWakeCount.load();
  uint32_t lastButton = c.buttonCount.load();
#ifdef ENABLE_MQTT_CONTROL
  uint32_t pubAtRequest = netTaskPublishCount();
#endif
  wh::PowerState lastState = wh::PowerState::Active;
  uint32_t lastDisplayActivity = now;
  bool lastDisplayOn = true;
  bool lastDisplayDim = false;
  uint32_t nextTimerSeen = now + params.passiveIntervalMs;  // only for the log reason
  wh::SystemSnapshot snap;

  for (;;) {
    now = millis();
    c.snapshot.read(snap);

    wh::PowerInputs in;
    in.now = now;
    const uint32_t lora = c.lastSenderRequestMs.load();
    in.wakeLora = c.everRequested.load() && lora != lastLora;
    lastLora = lora;
    const uint32_t cmds = c.cmdCount.load();
    const bool userCmd = cmds != lastCmd;  // any routed command (MQTT, BLE, LoRa, menu)
    lastCmd = cmds;
    const uint32_t cw = c.climateWakeCount.load();
    const bool climateWake = cw != lastClimateWake;  // the climate controller wants the heater
    lastClimateWake = cw;
    in.wakeMqtt = userCmd || climateWake;
    const uint32_t presses = c.buttonCount.load();
    in.wakeButton = c.menuOpen.load() || presses != lastButton;  // any press wakes, not only the menu
    lastButton = presses;
    if (digitalRead(MENU_BUTTON_PIN) == HIGH) armButton();  // released: listen again
    in.heaterBusy = heaterBusy(snap, h);
    in.vehicleOn = c.vehicleOn.load();
    if (now > 20000) fwu::markValid();  // 20 s of normal running: keep this image after an update
    in.forceSleep = c.forceSleep.exchange(false);
    in.bleConnected = c.bleConnected.load();
#ifdef ENABLE_MQTT_CONTROL
    in.wifiConnected = netTaskLinkState() == 2;  // MQTT up, not only WiFi
    in.published = netTaskPublishCount() != pubAtRequest;
#endif
    in.solarWanted = c.victronKeySet.load();
#if RX_SLEEP_CAN_WAKE
    // CAN RX idles recessive (high). Only looked at in Sleep, outside the hold-off of the policy;
    // the level wake source is armed only then, else it would wake the CPU at every dominant bit.
    const bool canArmed = lastState == wh::PowerState::Sleep && policy.canWakeArmed(now);
    in.wakeCanRx = canArmed && digitalRead(CAN_RX_PIN) == LOW;
    if (canArmed) gpio_wakeup_enable((gpio_num_t)CAN_RX_PIN, GPIO_INTR_LOW_LEVEL);
    else gpio_wakeup_disable((gpio_num_t)CAN_RX_PIN);
#endif

    const wh::PowerOutputs out = policy.step(in);
    if (out.advBurst) c.advBurstCount.fetch_add(1);  // bleTask restarts the advertising burst
#ifdef ENABLE_MQTT_CONTROL
    if (out.requestPublish) {
      pubAtRequest = netTaskPublishCount();
      netTaskRequestPublish();
    }
#endif
    if (out.requestBusWake) {
      heater::HeaterRequest r;
      r.kind = wh::CmdKind::Wake;
      r.src = heater::Source::Climate;  // internal wake: the router sends no extra status for it
      h.submit(r);  // busy: skipped, the window still publishes what is known
    }

    const bool sleep = out.state == wh::PowerState::Sleep;
    // WiFi search costs about 100 mA (radio receiving, no light sleep). None in Sleep, in a peek or while
    // the vehicle is on (except for a firmware update); the first pass after that searches at once
    // (ignition off: home network).
#ifdef ENABLE_MQTT_CONTROL
    netTaskSetWifiSearch(!sleep && !out.peek && (!in.vehicleOn || fwu::active()));
#endif
    c.bleWanted.store(out.bleOn || out.scanOn);  // scanOn: Victron scan in the listen phase of a passive window
    // CAD outside Sleep once the sender has been quiet for RX_LORA_CAD_ACTIVE_MS (or never sent since boot); a sender
    // packet caught by a scan switches back to continuous RX for that time.
    const bool senderQuiet = RX_LORA_CAD_ACTIVE_MS > 0 &&
                             (!c.everRequested.load() ||
                              (uint32_t)(now - c.lastSenderRequestMs.load()) >= (uint32_t)RX_LORA_CAD_ACTIVE_MS);
    c.loraCad.store(RX_LORA_CAD && (sleep || senderQuiet));
    // The OLED is on in Active only, and only for kOledIdleMs after the last activity. lastState still
    // holds the previous state here, so the first pass in Active counts as activity.
    if (in.wakeLora || in.wakeButton || userCmd ||
        (out.state == wh::PowerState::Active && lastState != wh::PowerState::Active))
      lastDisplayActivity = now;
    const bool displayOn =
        out.state == wh::PowerState::Active && (uint32_t)(now - lastDisplayActivity) < kOledIdleMs;
    c.displayOn.store(displayOn);
    if (displayOn != lastDisplayOn) {
      blelog::logf("[power] display %s\n", displayOn ? "on" : "off");
      lastDisplayOn = displayOn;
    }
    const bool heaterError = snap.heater.errorCode != 0 || snap.heater.phase == wh::HeaterPhase::Error;
    const bool displayDim =
        displayOn && kOledDimMs && !heaterError && (uint32_t)(now - lastDisplayActivity) >= kOledDimMs;
    c.displayDim.store(displayDim);
    if (displayDim != lastDisplayDim) {
      blelog::logf("[power] display %s\n", displayDim ? "dim" : "bright");
      lastDisplayDim = displayDim;
    }
    h.setSuspended(sleep);
    rt::setLoopFloorMs(sleep ? kSleepFloorMs : 0);
    nextTimerSeen = out.nextTimerMs;
    if (sleep) esp_sleep_enable_timer_wakeup((uint64_t)(uint32_t)(out.nextTimerMs - now) * 1000ULL);

    if (out.state != lastState) {
      blelog::logf("[power] %s -> %s (wifi fails %u; lora=%d button=%d cmd=%d ble=%d canRx=%d timer=%d)\n",
                    stateName(lastState), stateName(out.state), policy.wifiFails(), in.wakeLora, in.wakeButton,
                    in.wakeMqtt, in.bleConnected, in.wakeCanRx, (int)((int32_t)(now - nextTimerSeen) >= 0));
      lastState = out.state;
      c.powerState.store((uint8_t)out.state);
    }
#ifdef RX_POWER_STATS
    reportSleepStats(sleep);
#endif
    timer.waitNext();
  }
}

}  // namespace

void startPowerTask() {
  rt::TaskSpec spec = {"powerTask", powerTaskFn, kStack, 2, 0, nullptr};
  rt::startTask(spec);
}

}  // namespace rx

