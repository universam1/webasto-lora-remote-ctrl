// uiTask (core 1, prio 1): the only task that touches the OLED (I2C), the button and the LED.
// The button is polled every 20 ms (debounce, long press); the display is refreshed every 100 ms
// (50 ms while the menu is open).
#include "blelog.h"
#include <Arduino.h>
#include <string.h>
#include <strings.h>
#include <stdlib.h>

#include <atomic>

#include "fw_update.h"
#include "heater_iface.h"
#include "menu_handler.h"
#if defined(ENABLE_BLE) && ENABLE_BLE
#include "prov_control.h"
#endif
#include "oled_home.h"
#include "oled_ui.h"
#include "project_config.h"
#include "receiver_ctx.h"
#include "status_led.h"
#include "task_stacks.h"
#include "log_stream.h"
#include "task_utils.h"
#include "tx_power.h"

#ifdef ENABLE_MQTT_CONTROL
#include "net_task.h"
#include "ui_text.h"
#endif

namespace rx {
namespace {

constexpr uint32_t kPollMs = 20;

// Panel contrast 0..255: normal (u8g2 default 0xCF) and dimmed after RX_OLED_DIM_MS without activity (power_task.cpp).
// The segment current falls with it, not linearly (datasheet: 100 uA at 0xFF, 25 uA at 0x3F). PRECHARGE and VCOMH are
// the SSD1306 reset values (u8g2: 0xF1 and 0x40), which draw less current. CLOCK 0x81 halves the display clock: with
// PRECHARGE 0x22 the frame rate is about 54 Hz instead of 107 Hz (Fosc 370 kHz / (D x 54 x 64)); 0x80 restores it.
#ifndef RX_OLED_CONTRAST
#define RX_OLED_CONTRAST 0xCF
#endif
#ifndef RX_OLED_DIM_CONTRAST
#define RX_OLED_DIM_CONTRAST 32
#endif
#ifndef RX_OLED_PRECHARGE
#define RX_OLED_PRECHARGE 0x22
#endif
#ifndef RX_OLED_VCOMH
#define RX_OLED_VCOMH 0x20
#endif
#ifndef RX_OLED_CLOCK
#define RX_OLED_CLOCK 0x81
#endif

OledUi g_ui;
OledHome g_home;
wh::HomeNav g_nav;
wh::OledOverlay g_overlay;
uint32_t g_seenFwSeq = 0;  // fwu::finishedSeq() already shown
MenuHandler g_menu;
StatusLed g_led;

const char* menuLabelFor(rt::CmdType t) {
  switch (t) {
    case rt::CmdType::Heat: return menuItemToStr(MenuItem::Start);
    case rt::CmdType::Stop: return menuItemToStr(MenuItem::Stop);
    case rt::CmdType::ClimateSet: return menuItemToStr(MenuItem::ClimateOn);
    default: return "";
  }
}

void pushMenuCommand(rt::CmdType type) {
  rt::Command c{};
  c.src = rt::Source::Menu;
  c.type = type;
  if (!ctx().cmdQueue.push(c)) {
    blelog::logln("[ui] command queue full");
    g_overlay.show(wh::OverlayKind::Fail, UI_TXT("Beschaeftigt", "Busy"), UI_TXT("Bitte nochmal", "Try again"), millis());
    return;
  }
  g_overlay.show(wh::OverlayKind::Ok, UI_TXT("Gesendet", "Sent"), menuLabelFor(type), millis());
}

void handleMenu(MenuItem item) {
  blelog::logf("[MENU] Activated: %s\n", menuItemToStr(item));
  switch (item) {
    case MenuItem::Start: pushMenuCommand(rt::CmdType::Heat); break;
    case MenuItem::Stop: pushMenuCommand(rt::CmdType::Stop); break;  // an accepted Stop also ends the climate session
    case MenuItem::ClimateOn: pushMenuCommand(rt::CmdType::ClimateSet); break;  // stored target and duration
    case MenuItem::QueryStatus: pushMenuCommand(rt::CmdType::Query); break;
    case MenuItem::TxPower: {
      const int next = wh::nextMenuSetting(ctx().txAuto.load() ? 0 : ctx().txDbm.load());  // 0 = Auto
      rt::Command c{};
      c.src = rt::Source::Menu;
      c.type = rt::CmdType::TxPower;
      c.targetC = (uint8_t)next;
      char buf[24];
      wh::txSettingLabel(next == 0, next == 0 ? ctx().txDbm.load() : next, buf, sizeof(buf));
      if (ctx().txPowerQueue.push(c)) {
        g_overlay.show(wh::OverlayKind::Ok, UI_TXT("Sendeleistung", "TX power"), buf, millis());
      } else {
        g_overlay.show(wh::OverlayKind::Fail, UI_TXT("Beschaeftigt", "Busy"), "TX", millis());
      }
      break;
    }
#if defined(ENABLE_BLE) && ENABLE_BLE
    case MenuItem::Setup:
      prov::request();  // the menu is only reachable in Active, where BLE runs
      break;
#endif
    case MenuItem::Update: {
      const uint8_t r = fwu::requestMenu();
      if (r == (uint8_t)wh::CmdResult::Ok) {
        ctx().cmdCount.fetch_add(1);  // activity: the receiver stays Active while it runs
      } else {
        g_overlay.show(wh::OverlayKind::Fail,
                       r == (uint8_t)wh::CmdResult::Unsupported ? UI_TXT("Kein WLAN", "No WLAN") : UI_TXT("Beschaeftigt", "Busy"),
                       "", millis());
      }
      break;
    }
    default: break;
  }
}

// Serial "status": one block with the state of every part that matters when the heater does not react.
void printStatus() {
  Ctx& c = ctx();
  wh::SystemSnapshot s;
  const bool have = c.snapshot.read(s);
  static const char* const kPower[] = {"sleep", "passive", "active"};
  const uint8_t ps = c.powerState.load();
  blelog::logf("[status] fw=%s up=%lus power=%s heap=%u ble=%d lora=%d rssi=%d\n", FW_VERSION,
                (unsigned long)(millis() / 1000), ps < 3 ? kPower[ps] : "?", (unsigned)ESP.getFreeHeap(),
                c.bleConnected.load(), c.loraOk.load(), (int)c.loraRssi.load());
  if (!have) {
    blelog::logln("[status] no snapshot yet");
    return;
  }
  const wh::HeaterSnapshot& h = s.heater;
  blelog::logf("[status] heater phase=%u assumed=%d bus=%s healthy=%d detail=%u error=%u stored=%d busAge=%lums\n",
                (unsigned)h.phase, h.phaseAssumed, h.busAwake ? "awake" : "asleep", h.healthy, (unsigned)h.healthDetail,
                (unsigned)h.errorCode, h.errorStored, (unsigned long)(s.nowMs - h.lastBusFrameMs));
  char interior[16] = "invalid";
  if (s.interiorValid) snprintf(interior, sizeof interior, "%.1fC", s.interior_dC / 10.0f);
  blelog::logf("[status] climate active=%d status=%u target=%uC duration=%umin remaining=%umin interior=%s\n",
               s.climateActive, (unsigned)s.climateStatus, (unsigned)s.climateTargetC, (unsigned)s.climateDurationMin,
               (unsigned)s.climateRemainingMin, interior);
  blelog::logf("[status] vehicle ign=%s starter=%s panel5D3=%s lastCmd id=%u result=%u\n",
                h.ignitionOn.seen ? (h.ignitionOn.v ? "on" : "off") : "?", h.starter_mV.seen ? "seen" : "none",
                h.panelByte0.seen ? "seen" : "none", (unsigned)s.lastCmdId, (unsigned)s.lastCmdResult);
}

// Serial "can": driver counters and the last raw 0x5D3 and 0x3E5. The ACK counters are the proof that
// somebody on the bus received our frames: txOk rises, tec stays low. txFailed and a rising tec with
// msgs_to_tx stuck above 0 mean nobody ACKs (wiring, Rs, CTX or termination).
void printCan() {
  heater::CanDiag d;
  if (!heater::instance().diag(d)) {
    blelog::logln("[can] no diagnostics (W-BUS build or not published yet)");
    return;
  }
  static const char* const kState[] = {"stopped", "running", "bus-off", "recovering"};
  const uint32_t now = millis();
  blelog::logf("[can] driver=%s mode=%s suspended=%d parked=%d twai=%s tec=%u rec=%u msgs_to_tx=%u rx_queued=%u rx_missed=%u\n",
                d.installed ? "installed" : "none", d.normal ? "normal" : "listen-only", d.suspended, d.parked,
                d.twaiState < 4 ? kState[d.twaiState] : "-", (unsigned)d.tec, (unsigned)d.rec, (unsigned)d.msgsToTx,
                (unsigned)d.rxQueued, (unsigned)d.rxMissed);
  blelog::logf("[can] rx=%u busErrors=%u errPass=%u busOff=%u queueFull=%u lastRx=%s\n", (unsigned)d.rxFrames,
                (unsigned)d.busErrors, (unsigned)d.errPass, (unsigned)d.busOff, (unsigned)d.queueFull,
                d.rxFrames ? "seen" : "never");
  if (d.rxFrames) blelog::logf("[can] last frame %lums ago\n", (unsigned long)(now - d.lastRxMs));
  blelog::logf("[can] tx queued=%u acked=%u failed=%u arbLost=%u\n", (unsigned)d.txQueued, (unsigned)d.txOk,
                (unsigned)d.txFailed, (unsigned)d.arbLost);
  blelog::logf("[can] pins: Rs(GPIO%d)=%s CRX(GPIO%d)=%s CTX=GPIO%d\n", CAN_RS_PIN,
                d.rsLevel == 0xFF ? "-" : (d.rsLevel ? "HIGH (standby)" : "LOW (normal)"), CAN_RX_PIN,
                d.rxLevel == 0xFF ? "-" : (d.rxLevel ? "recessive" : "DOMINANT"), CAN_TX_PIN);
  if (d.seen5D3)
    blelog::logf("[can] last 5D3 %02X %02X (%lums ago)\n", d.last5D3[0], d.last5D3[1], (unsigned long)(now - d.last5D3Ms));
  else
    blelog::logln("[can] no 5D3 seen");
  if (d.seen3E5)
    blelog::logf("[can] last 3E5 %02X %02X %02X %02X %02X %02X %02X %02X (%lums ago)\n", d.last3E5[0], d.last3E5[1],
                  d.last3E5[2], d.last3E5[3], d.last3E5[4], d.last3E5[5], d.last3E5[6], d.last3E5[7],
                  (unsigned long)(now - d.last3E5Ms));
  else
    blelog::logln("[can] no 3E5 seen");
}

// Serial console: "txpower <2..20>|min|std|power|auto", "sleep" and "prov" (serial only, not in the BLE console). Non-blocking, one byte at a time into a
// small buffer. txpower is a radio request: it goes into the same txPowerQueue as the menu, loraTask applies it.
// sleep asks powerTask to leave Active at once (bench: no wait for activeIdleMs).
void handleSerialLine(char* line) {
  char* cmd = strtok(line, " \t");
  if (cmd == nullptr) return;
  if (strcasecmp(cmd, "sleep") == 0) {
    ctx().forceSleep.store(true);
    blelog::logln("[ctrl] sleep requested (refused while the heater runs; the console is dead in Sleep)");
    return;
  }
  if (strcasecmp(cmd, "update") == 0) {  // same as the menu item FW aktualisieren
    const uint8_t r = fwu::requestMenu();
    if (r == (uint8_t)wh::CmdResult::Ok) ctx().cmdCount.fetch_add(1);  // activity: stays Active while it runs
    blelog::logf("[ctrl] update request: %s\n", r == (uint8_t)wh::CmdResult::Ok ? "started"
                  : r == (uint8_t)wh::CmdResult::Unsupported ? (wh::kWifiBuild ? "not provisioned" : "unsupported, no WiFi in this build")
                  : "busy");
    return;
  }
  if (strcasecmp(cmd, "status") == 0) {
    printStatus();
    return;
  }
#if defined(ENABLE_BLE) && ENABLE_BLE
  if (strcasecmp(cmd, "prov") == 0) {  // like the menu item Einrichten; the code goes to the serial port only
    prov::request(true);
    Serial.println("[prov] setup window requested, the code or the reason it failed follows on this port");
    return;
  }
#endif
  if (strcasecmp(cmd, "can") == 0) {
    const char* sub = strtok(nullptr, " \t");
    if (sub != nullptr && strcasecmp(sub, "wake") == 0) {
      // Sends a neutral 0x5D3 (equal to the roof unit's value) on the vehicle bus. Same request the climate
      // controller and the poll make; the result appears as "[can] ... request" and "TX ACKed/FAILED".
      heater::HeaterRequest r;
      r.kind = wh::CmdKind::Wake;
      r.src = heater::Source::SerialPort;
      Serial.println(heater::instance().submit(r) ? "[can] wake requested" : "[can] wake: heater busy");
    } else {
      printCan();
    }
    return;
  }
  if (strcasecmp(cmd, "txpower") != 0) {
#if defined(ENABLE_BLE) && ENABLE_BLE
    Serial.println("Commands: status | can | can wake | txpower <2..20>|min|std|power|auto | sleep | prov");
#else
    Serial.println("Commands: status | can | can wake | txpower <2..20>|min|std|power|auto | sleep");
#endif
    return;
  }
  const char* arg = strtok(nullptr, " \t");
  long v = -1;
  if (arg != nullptr) {
    if (strcasecmp(arg, "min") == 0) v = wh::kTxDbmMin;
    else if (strcasecmp(arg, "std") == 0) v = wh::kTxDbmDefault;
    else if (strcasecmp(arg, "power") == 0) v = wh::kTxDbmMax;
    else if (strcasecmp(arg, "auto") == 0) v = 0;  // follow the sender
    else v = strtol(arg, nullptr, 10);
  }
  if (v != 0 && !wh::validTxDbm((int)v)) {
    blelog::logln("[ctrl] txpower: invalid value");
    return;
  }
  rt::Command c{};
  c.src = rt::Source::Menu;
  c.type = rt::CmdType::TxPower;
  c.targetC = (uint8_t)v;
  if (!ctx().txPowerQueue.push(c)) blelog::logln("[ctrl] txpower: busy");
}

void handleSerialLine(char* line);

// Console line from BLE (OP_CONSOLE): bleTask stores one checked line, uiTask runs it like a serial line. State 0 free,
// 1 being written, 2 ready.
char g_bleLine[wh::logstream::kConsoleMax];
std::atomic<uint8_t> g_bleLineState{0};

}  // namespace

bool requestConsole(const char* line) {
  uint8_t expect = 0;
  if (!g_bleLineState.compare_exchange_strong(expect, 1)) return false;
  strlcpy(g_bleLine, line, sizeof g_bleLine);
  g_bleLineState.store(2);
  return true;
}

namespace {

void runBleConsole() {
  if (g_bleLineState.load() != 2) return;
  char line[wh::logstream::kConsoleMax];
  strlcpy(line, g_bleLine, sizeof line);
  g_bleLineState.store(0);
  handleSerialLine(line);
}

void pollSerial() {
  static char buf[48];
  static uint8_t len = 0;
  int guard = 64;  // never spend more than a few bytes per pass
  while (guard-- > 0 && Serial.available() > 0) {
    const int ch = Serial.read();
    if (ch == '\r' || ch == '\n') {
      if (len > 0) {
        buf[len] = 0;
        len = 0;
        handleSerialLine(buf);
      }
    } else if (len < sizeof(buf) - 1) {
      buf[len++] = (char)ch;
    } else {
      len = 0;  // overlong line: drop it
    }
  }
}

void drawMenu() {
  static char txLabel[24];
  const char* labels[static_cast<int>(MenuItem::Count)];
  const int total = g_menu.getItemCount();
  for (int i = 0; i < total && i < static_cast<int>(MenuItem::Count); i++) {
    const MenuItem item = g_menu.getItemAt(i);
    if (item == MenuItem::TxPower) {
      wh::txSettingLabel(ctx().txAuto.load(), ctx().txDbm.load(), txLabel, sizeof(txLabel));
      labels[i] = txLabel;
    } else {
      labels[i] = menuItemToStr(item);
    }
  }
  g_home.drawMenu(labels, total, g_menu.getSelectedPos(), g_menu.getLongPressProgress());
}

wh::HomeInput makeHomeInput(const wh::SystemSnapshot& s, bool haveSnap) {
  wh::HomeInput in;
  in.linkPage = false;  // no Link page on the receiver: RSSI and SNR are shown on the sender
  if (!haveSnap) {
    in.loraOk = ctx().loraOk.load();
    return in;
  }
  const wh::HeaterSnapshot& h = s.heater;
  in.boardValid = wh::boardVoltage_mV(s, in.board_mV);
  if (s.solar.fresh(s.nowMs, wh::kSolarMaxAgeMs) && s.solar.v.pvValid) {
    in.pvValid = true;
    in.pv_W = s.solar.v.pv_W;
    in.loadValid = s.solar.v.loadValid;
    in.load_dA = s.solar.v.load_dA;
  }
  in.p = wh::makeOledInput(s);
  in.haveData = true;
  in.assumed = h.phaseAssumed;
  in.auxHeater = h.auxHeater;
  in.loraOk = ctx().loraOk.load();
  {
    const uint32_t lastRx = ctx().lastSenderRequestMs.load();
    in.rssiValid = lastRx != 0 && (uint32_t)(millis() - lastRx) < (uint32_t)LORA_SENDER_ACTIVE_MS;
    in.rssi_dBm = (int16_t)ctx().loraRssi.load();
    in.snrValid = in.rssiValid;
    in.snr_dB = (int8_t)ctx().loraSnr.load();
  }
  in.busFault = !h.healthy;
  in.faultDetail = h.healthDetail;
#ifdef ENABLE_MQTT_CONTROL
  const uint8_t st = netTaskLinkState();
  in.net = st == 2 ? wh::HomeNet::Up : (st == 1 ? wh::HomeNet::Connecting : wh::HomeNet::None);
  if (st == 0) in.net = wh::HomeNet::Connecting;  // configured but not connected yet
  in.wifiRssi_dBm = netTaskWifiRssi();
#endif
#if defined(ENABLE_BLE) && ENABLE_BLE
  in.bleShown = ctx().bleOk.load();
  in.bleConnected = ctx().bleConnected.load();
  strncpy(in.bleName, String(ctx().bleName).c_str(), sizeof(in.bleName) - 1);
#endif
  return in;
}

void drawNormal(uint32_t now, const wh::HomeInput& in) {
  const wh::HomePage page = g_nav.tick(now, in);
  if (page == wh::HomePage::Home) {
    g_home.drawHome(in);
  } else {
    g_home.drawPage(wh::formatHomePage(page, in), wh::homePageCount(in), wh::homePageIndex(page, in));
  }
}

void uiTaskFn(void*) {
  Ctx& c = ctx();
  rt::LoopTimer timer(kPollMs);
  wh::SystemSnapshot snap;
  bool haveSnap = false;
  uint32_t lastDraw = 0;
  uint32_t lastRx = 0, lastTx = 0;
  bool lastOn = false;
  bool ledInit = false;
  bool oledOn = true, oledDim = false;

  for (;;) {
    const uint32_t now = millis();
    pollSerial();
    runBleConsole();
    g_menu.update();
    MenuItem activated;
    if (g_menu.isItemActivated(activated)) handleMenu(activated);

    if (c.snapshot.read(snap)) haveSnap = true;

    // LED: solid while the heater runs, off otherwise, short pulse on LoRa traffic.
    const bool on = haveSnap && wh::oledHeaterOn(snap.heater.phase);
    if (!ledInit || on != lastOn) {
      ledInit = true;
      lastOn = on;
      if (on) g_led.setOn(); else g_led.setOff();
    }
    const uint32_t rx = c.loraRxCount.load(), tx = c.loraTxCount.load();
    if (rx != lastRx || tx != lastTx) {
      lastRx = rx;
      lastTx = tx;
      g_led.toggle();
    }
    g_led.update();

    const bool menuOpen = g_menu.getState() == MenuState::Visible;
    const bool pageReq = g_menu.consumePageRequest();
    const wh::HomeInput homeIn = makeHomeInput(snap, haveSnap);
    // A press that only wakes the display does not step the page.
    if (pageReq && oledOn) g_nav.press(now, homeIn);
    c.menuOpen.store(menuOpen);
    const bool wantOn = ctx().displayOn.load();
    const bool wantDim = ctx().displayDim.load();
    if (wantOn != oledOn) {
      oledOn = wantOn;
      g_ui.setPowerSave(!oledOn);
      if (oledOn) g_ui.setContrast(wantDim ? RX_OLED_DIM_CONTRAST : RX_OLED_CONTRAST);
      oledDim = wantDim;
    }
    if (oledOn && wantDim != oledDim) {
      oledDim = wantDim;
      g_ui.setContrast(oledDim ? RX_OLED_DIM_CONTRAST : RX_OLED_CONTRAST);
    }
    if (!oledOn) {
      timer.waitNext();
      continue;
    }
    const uint32_t interval = (menuOpen || g_overlay.active(now)) ? 50 : 100;
    if ((uint32_t)(now - lastDraw) >= interval) {
      lastDraw = now;
      bool fwGood = false;
      if (fwu::takeResult(g_seenFwSeq, fwGood))
        g_overlay.show(fwGood ? wh::OverlayKind::Ok : wh::OverlayKind::Fail, "FW Update", fwu::stageText(fwu::stage()),
                       now, fwu::kResultShowMs);
#if defined(ENABLE_BLE) && ENABLE_BLE
      char provCode[wprov::kCodeLen + 1];
      uint32_t provLeft = 0;
      if (prov::displayText(provCode, provLeft)) {
        g_home.drawSetupCode(provCode, provLeft);
      } else
#endif
      if (fwu::active()) {
        char sub[20];
        snprintf(sub, sizeof sub, "%u kB", (unsigned)fwu::progressKb());
        wh::OledOverlay o;
        o.show(wh::OverlayKind::Busy, "FW Update", fwu::progressKb() ? sub : fwu::stageText(fwu::stage()), now);
        g_home.drawOverlay(o);
      } else if (g_overlay.active(now)) {
        g_home.drawOverlay(g_overlay);
      } else if (menuOpen) {
        drawMenu();
      } else {
        drawNormal(now, homeIn);
      }
    }
    timer.waitNext();
  }
}

}  // namespace

void startUiTask() {
  g_led.begin();
  g_ui.begin();
  g_ui.setTiming(RX_OLED_PRECHARGE, RX_OLED_VCOMH);
  g_ui.setClock(RX_OLED_CLOCK);
  g_ui.setContrast(RX_OLED_CONTRAST);
  g_ui.setLine(0, "Webasto Receiver");
  g_ui.setLine(1, "Start...");
  g_ui.render();
  g_home.begin(g_ui.display());
  g_menu.begin(MENU_BUTTON_PIN);
  #if defined(ENABLE_BLE) && ENABLE_BLE
  g_menu.setVisibleMask(kMenuCommonMask | kMenuTxPowerMask | kMenuSetupMask | kMenuUpdateMask);  // no range test on the receiver
#else
  g_menu.setVisibleMask(kMenuCommonMask | kMenuTxPowerMask | kMenuUpdateMask);
#endif
  rt::TaskSpec spec = {"uiTask", uiTaskFn, rt::kStackUi, 1, 1, nullptr};
  rt::startTask(spec);
}

}  // namespace rx
