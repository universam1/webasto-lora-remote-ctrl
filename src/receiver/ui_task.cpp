// uiTask (core 1, prio 1): the only task that touches the OLED (I2C), the button and the LED.
// The button is polled every 20 ms (debounce, long press); the display is refreshed every 100 ms
// (50 ms while the menu is open).
#include <Arduino.h>
#include <string.h>
#include <strings.h>
#include <stdlib.h>

#include "menu_handler.h"
#include "oled_pages.h"
#include "oled_ui.h"
#include "project_config.h"
#include "receiver_ctx.h"
#include "status_led.h"
#include "task_stacks.h"
#include "task_utils.h"
#include "tx_power.h"

#ifdef ENABLE_MQTT_CONTROL
#include "net_task.h"
#include "ui_text.h"
#endif

namespace rx {
namespace {

constexpr uint32_t kPollMs = 20;

// Short feedback text on the last menu line (activated items without a result event).
String g_toast;
uint32_t g_toastUntilMs = 0;

OledUi g_ui;
OledPages g_pages;
MenuHandler g_menu;
StatusLed g_led;

const char* phaseText(wh::HeaterPhase p) {
  switch (p) {
    case wh::HeaterPhase::Off: return UI_TXT("Aus", "Off");
    case wh::HeaterPhase::Heating: return UI_TXT("Heizt", "Heating");
    case wh::HeaterPhase::RunOn: return UI_TXT("Nachlauf", "Run-on");
    case wh::HeaterPhase::Ventilating: return UI_TXT("Lueftet", "Vent");
    case wh::HeaterPhase::Error: return UI_TXT("FEHLER", "ERROR");
    default: return UI_TXT("unbekannt", "unknown");
  }
}

const char* climateText(wh::ClimateStatus s) {
  switch (s) {
    case wh::ClimateStatus::Off: return UI_TXT("aus", "off");
    case wh::ClimateStatus::Idle: return UI_TXT("bereit", "ready");
    case wh::ClimateStatus::Starting: return UI_TXT("startet", "starting");
    case wh::ClimateStatus::HeaterRunning: return UI_TXT("heizt", "heating");
    case wh::ClimateStatus::Pause: return UI_TXT("Pause", "pause");
    case wh::ClimateStatus::SensorFault: return UI_TXT("Fuehler?", "sensor?");
    case wh::ClimateStatus::LowVoltage: return UI_TXT("Spannung", "voltage");
    case wh::ClimateStatus::Failed: return UI_TXT("Fehler", "failed");
  }
  return "?";
}

String temp(int16_t dC) {
  if (dC == wh::kUnknownDC) return "--";
  return String(dC / 10.0f, 1);
}

void pushMenuCommand(rt::CmdType type) {
  rt::Command c{};
  c.src = rt::Source::Menu;
  c.type = type;
  if (!ctx().cmdQueue.push(c)) Serial.println("[ui] command queue full");
}

void handleMenu(MenuItem item) {
  Serial.printf("[MENU] Activated: %s\n", menuItemToStr(item));
  switch (item) {
    case MenuItem::Start: pushMenuCommand(rt::CmdType::Heat); break;
    case MenuItem::Stop: pushMenuCommand(rt::CmdType::Stop); break;  // an accepted Stop also ends the climate session
    case MenuItem::ClimateOn: pushMenuCommand(rt::CmdType::ClimateSet); break;  // stored target and duration
    case MenuItem::QueryStatus: pushMenuCommand(rt::CmdType::Query); break;
    case MenuItem::BleClear: ctx().bleClearRequest.store(true); break;
    case MenuItem::TxPower: {
      const int next = wh::nextMenuSetting(ctx().txAuto.load() ? 0 : ctx().txDbm.load());  // 0 = Auto
      rt::Command c{};
      c.src = rt::Source::Menu;
      c.type = rt::CmdType::TxPower;
      c.targetC = (uint8_t)next;
      char buf[24];
      wh::txSettingLabel(next == 0, next == 0 ? ctx().txDbm.load() : next, buf, sizeof(buf));
      if (ctx().txPowerQueue.push(c)) {
        g_toast = buf;
      } else {
        g_toast = UI_TXT("TX: beschaeftigt", "TX: busy");
      }
      g_toastUntilMs = millis() + 3000;
      break;
    }
    default: break;
  }
}

// Serial console: "txpower <2..20>|min|std|power|auto". Non-blocking, one byte at a time into a small buffer.
// Only a radio request: it goes into the same txPowerQueue as the menu, loraTask applies it.
void handleSerialLine(char* line) {
  char* cmd = strtok(line, " \t");
  if (cmd == nullptr) return;
  if (strcasecmp(cmd, "txpower") != 0) {
    Serial.println("Commands: txpower <2..20>|min|std|power|auto");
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
    Serial.println("[ctrl] txpower: invalid value");
    return;
  }
  rt::Command c{};
  c.src = rt::Source::Menu;
  c.type = rt::CmdType::TxPower;
  c.targetC = (uint8_t)v;
  if (!ctx().txPowerQueue.push(c)) Serial.println("[ctrl] txpower: busy");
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
  const MenuItem selected = g_menu.getSelectedItem();
  const int selectedIdx = g_menu.getSelectedPos();
  const int totalItems = g_menu.getItemCount();
  const int visibleItems = 4;
  const int page = selectedIdx / visibleItems;
  const int totalPages = (totalItems + visibleItems - 1) / visibleItems;
  const int startIdx = page * visibleItems;

  g_ui.setLine(0, "=== MENU === (long press)");
  for (int i = 0; i < visibleItems; i++) {
    const int idx = startIdx + i;
    if (idx < totalItems) {
      const MenuItem item = g_menu.getItemAt(idx);
      String label = menuItemToStr(item);
      if (item == MenuItem::TxPower) {
        char buf[24];
        wh::txSettingLabel(ctx().txAuto.load(), ctx().txDbm.load(), buf, sizeof(buf));
        label = buf;
      }
      g_ui.setLine(1 + i, String(item == selected ? "> " : "  ") + label);
    } else {
      g_ui.setLine(1 + i, "");
    }
  }
  const float progress = g_menu.getLongPressProgress();
  if (progress > 0.0f) {
    g_ui.setLine(5, "Hold...");
    g_ui.drawProgressBar(55, 60, progress);
  } else if (g_toastUntilMs != 0 && (int32_t)(g_toastUntilMs - millis()) > 0) {
    g_ui.setLine(5, g_toast);
    g_ui.drawProgressBar(0, 0, 0.0f);
  } else {
    g_ui.setLine(5, String("Page ") + String(page + 1) + "/" + String(totalPages));
    g_ui.drawProgressBar(0, 0, 0.0f);
  }
}

void drawNormal(uint32_t now, const wh::SystemSnapshot& s, bool haveSnap) {
  g_ui.drawProgressBar(0, 0, 0.0f);
  if (!haveSnap) {
    g_ui.setLine(0, "Webasto Receiver");
    g_ui.setLine(1, UI_TXT("warte auf Daten...", "waiting for data..."));
    for (int i = 2; i < 6; i++) g_ui.setLine(i, "");
    return;
  }
  const wh::HeaterSnapshot& h = s.heater;
  String l0 = String("Webasto ") + (h.auxHeater ? UI_TXT("Zuheizer", "Aux heater") : phaseText(h.phase));
  if (h.phaseAssumed) l0 += "~";
  if (h.errorCode) l0 += String(" E") + String(h.errorCode);
  g_ui.setLine(0, l0);
  g_ui.setLine(1, String(UI_TXT("In ", "In ")) + temp(s.interiorValid ? s.interior_dC : wh::kUnknownDC) + " " UI_TXT("Au", "Out") " " +
                      temp(h.outside_dC.seen ? h.outside_dC.v : wh::kUnknownDC) + " " UI_TXT("Ko", "Cl") " " + temp(h.coolant_dC));
  String l2 = h.voltage_mV.seen ? String(h.voltage_mV.v / 1000.0f, 1) + "V" : String("--V");
  l2 += String(" ") + String(wh::heatingPowerW(h.powerRaw)) + "W " + String(h.fuelUsedMl) + "ml";
  g_ui.setLine(2, l2);
  String l3 = String(UI_TXT("Klima ", "Climate ")) + climateText(s.climateStatus);
  if (s.climateActive) l3 += String(" ") + String(s.climateTargetC) + "C " + String(s.climateRemainingMin) + "m";
  g_ui.setLine(3, l3);
  String l4 = String("LoRa ") + (ctx().loraOk.load() ? (s.senderActive ? UI_TXT("aktiv", "active") : UI_TXT("ruhig", "idle")) : UI_TXT("FEHLER", "ERROR"));
#if defined(ENABLE_BLE) && ENABLE_BLE
  l4 += ctx().bleConnected.load() ? " BLE:" UI_TXT("ja", "yes") : " BLE:-";
#endif
  g_ui.setLine(4, l4);
  String l5;
#ifdef ENABLE_MQTT_CONTROL
  if (l5.length() == 0) {
    const uint8_t st = netTaskLinkState();
    l5 = st == 2 ? "WiFi+MQTT OK" : (st == 1 ? "WiFi OK, MQTT..." : UI_TXT("WiFi: verbinde", "WiFi: connecting"));
  }
#endif
#if defined(ENABLE_BLE) && ENABLE_BLE
  // Every third 3 s slot shows the BLE name (so it is visible even while WiFi/MQTT text occupies the line).
  if (ctx().bleOk.load() && (now / 3000) % 3 == 2) l5 = ctx().bleName;
#endif
  if (!h.healthy) l5 = h.healthDetail == 4 ? UI_TXT("W-BUS gestoert", "W-BUS fault") : UI_TXT("CAN gestoert", "CAN fault");
  g_ui.setLine(5, l5);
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
  uint32_t lastActivityMs = millis();
  bool oledOn = true;

  for (;;) {
    const uint32_t now = millis();
    // BLE items only while the BLE stack runs (the build flag alone is not enough: begin may fail).
    g_menu.setVisibleMask(kMenuCommonMask | kMenuTxPowerMask | (c.bleOk.load() ? kMenuBleMask : 0));
    pollSerial();
    g_menu.update();
    MenuItem activated;
    if (g_menu.isItemActivated(activated)) handleMenu(activated);

    if (c.snapshot.read(snap)) haveSnap = true;

    // LED: solid while the heater runs, slow blink otherwise, short pulse on LoRa traffic.
    const bool on = haveSnap && wh::oledHeaterOn(snap.heater.phase);
    if (!ledInit || on != lastOn) {
      ledInit = true;
      lastOn = on;
      if (on) g_led.setOn(); else g_led.setBlink(1000);
    }
    const uint32_t rx = c.loraRxCount.load(), tx = c.loraTxCount.load();
    if (rx != lastRx || tx != lastTx) {
      lastRx = rx;
      lastTx = tx;
      g_led.toggle();
    }
    g_led.update();

    const bool menuOpen = g_menu.getState() == MenuState::Visible;
    if (menuOpen) lastActivityMs = now;
    c.menuOpen.store(menuOpen);
    const bool wantOn = RX_OLED_TIMEOUT_MS == 0 || (uint32_t)(now - lastActivityMs) < RX_OLED_TIMEOUT_MS;
    if (wantOn != oledOn) {
      oledOn = wantOn;
      g_ui.setPowerSave(!oledOn);
    }
    if (!oledOn) {
      timer.waitNext();
      continue;
    }
    const uint32_t interval = menuOpen ? 50 : 100;
    if ((uint32_t)(now - lastDraw) >= interval) {
      lastDraw = now;
      if (menuOpen) {
        drawMenu();
        g_ui.render();
      } else if (haveSnap && g_pages.update(now, snap)) {
        // full screen heater pages own the display (one page per second, large font)
      } else {
        drawNormal(now, snap, haveSnap);
        g_ui.render();
      }
    }
    timer.waitNext();
  }
}

}  // namespace

void startUiTask() {
  g_led.begin();
  g_ui.begin();
  g_ui.setLine(0, "Webasto Receiver");
  g_ui.setLine(1, "Start...");
  g_ui.render();
  g_pages.begin(g_ui.display());
  g_menu.begin(MENU_BUTTON_PIN);
  g_menu.setVisibleMask(kMenuCommonMask | kMenuTxPowerMask);  // BLE items: see uiTaskFn; no range test on the receiver
  rt::TaskSpec spec = {"uiTask", uiTaskFn, rt::kStackUi, 1, 1, nullptr};
  rt::startTask(spec);
}

}  // namespace rx
