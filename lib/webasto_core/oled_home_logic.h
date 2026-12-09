#pragma once
// Pure logic of the OLED home screen, the extra pages, the menu list and the feedback overlay.
// Shared by receiver and sender: each fills a HomeInput from its own data source. No Arduino or
// U8g2 includes, no float printf. Drawing lives in lib/common/oled_home.cpp.
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "oled_page_logic.h"
#include "ui_text.h"

namespace wh {

// Link state of the WiFi/MQTT uplink (receiver only).
enum class HomeNet : uint8_t { None = 0, Connecting = 1, Up = 2 };

struct HomeInput {
  OledPageInput p;           // heater, temperatures, voltage, climate, error
  bool haveData = false;     // false until the first status (receiver: snapshot, sender: LoRa status)
  bool assumed = false;      // phase extrapolated while the bus sleeps
  bool auxHeater = false;    // heater started by itself (Zuheizer)
  bool loraOk = true;        // radio chip works
  bool stale = false;        // sender: the last status is too old
  bool busFault = false;     // receiver: CAN / W-Bus transport fault
  uint8_t faultDetail = 0;   // HeaterSnapshot::healthDetail
  HomeNet net = HomeNet::None;
  bool bleShown = false;     // BLE is available on this device
  bool bleConnected = false;
  char bleName[20] = {0};
  bool solarValid = false;   // receiver: fresh Victron record
  uint16_t solarBatt_mV = 0;
  uint16_t solarPv_W = 0;
  bool solarPvValid = false;
  bool battValid = false;    // sender: own battery
  uint16_t batt_mV = 0;
  bool rssiValid = false;    // RSSI of the last packet from the other device (sender: status, receiver: command)
  int16_t rssi_dBm = 0;
  bool snrValid = false;     // SNR of that same packet
  int8_t snr_dB = 0;
  int8_t wifiRssi_dBm = 0;   // receiver: WiFi RSSI while associated, 0 unknown
};

// Icons in the status line (right aligned, in this order).
enum : uint8_t { kIconRadio = 1, kIconWifi = 2, kIconBle = 4, kIconWarn = 8 };

struct HomeText {
  char status[24];   // state in plain words
  char value[12];    // big value
  char unit[4];      // unit next to it
  char side1[12];    // small text right of the value ("Ziel", "Aussen", "Innen")
  char side2[12];    // second small line ("22C")
  char sub[40];      // one explaining sentence
  uint8_t icons;
  uint8_t radioBars;  // 0..4 filled bars of the radio icon, from rssi_dBm (0 = no RSSI known)
  uint8_t wifiArcs;   // 1..3 arcs of the WiFi icon (plus the dot), from wifiRssi_dBm (3 when unknown)
  bool alert;        // full screen inverted
  char errTitle[16]; // alert: error name
  char errHint[40];  // alert: what to do
};

namespace home_detail {

using oled_detail::fmtTenths;
using oled_detail::roundDeg;
using oled_detail::setStr;

inline const char* errorHint(uint8_t code) {
  switch (code) {
    case 1: return UI_TXT("Batterie laden", "Charge the battery");
    case 2: return UI_TXT("Tank fuellen", "Refuel");
    case 3: return UI_TXT("Heizung pruefen lassen", "Have the heater checked");
    case 4: return UI_TXT("Crash-Sperre pruefen", "Check the crash lock");
    case 6: return UI_TXT("Abkuehlen lassen", "Let it cool down");
    default: return UI_TXT("Aus und neu starten", "Switch off and restart");
  }
}

inline const char* climateWords(ClimateStatus s) {
  switch (s) {
    case ClimateStatus::Idle: return UI_TXT("Klima: am Ziel", "Climate: on target");
    case ClimateStatus::Starting: return UI_TXT("Klima: startet", "Climate: starting");
    case ClimateStatus::HeaterRunning: return UI_TXT("Klima: heizt", "Climate: heating");
    case ClimateStatus::Pause: return UI_TXT("Klima: Pause", "Climate: pause");
    case ClimateStatus::SensorFault: return UI_TXT("Klima: Fuehler?", "Climate: sensor?");
    case ClimateStatus::LowVoltage: return UI_TXT("Klima: Spannung", "Climate: voltage");
    case ClimateStatus::Failed: return UI_TXT("Klima: Fehler", "Climate: failed");
    default: return UI_TXT("Klima aktiv", "Climate on");
  }
}

inline void fmtLeft(char* dst, size_t n, unsigned minutes) {
  if (minutes >= 60) snprintf(dst, n, UI_TXT("Noch %uh%02u", "%uh%02u left"), minutes / 60u, minutes % 60u);
  else snprintf(dst, n, UI_TXT("Noch %u min", "%u min left"), minutes);
}

}  // namespace home_detail

// Filled bars of the radio icon. SF12 BW125 receives down to about -137 dBm (SX1276 datasheet), so the steps
// are spread over the usable range: 4 at -100 dBm and above, 3 down to -115, 2 down to -125, 1 below.
inline uint8_t radioBars(bool valid, int rssi_dBm) {
  if (!valid) return 0;
  if (rssi_dBm >= -100) return 4;
  if (rssi_dBm >= -115) return 3;
  if (rssi_dBm >= -125) return 2;
  return 1;
}

// Arcs of the WiFi icon above its dot: 3 at -67 dBm and above, 2 down to -75, 1 below, so even the weakest
// link keeps the WiFi shape. Unknown (0) shows 3.
inline uint8_t wifiArcs(int rssi_dBm) {
  if (rssi_dBm == 0 || rssi_dBm >= -67) return 3;
  if (rssi_dBm >= -75) return 2;
  return 1;
}

// Home screen text: state, big value, side text, one sentence, icons.
inline HomeText formatHome(const HomeInput& in) {
  using namespace home_detail;
  HomeText t;
  memset(&t, 0, sizeof(t));
  const OledPageInput& p = in.p;
  char tmp[16];

  // Icons.
  if (in.loraOk && !in.stale && in.haveData) t.icons |= kIconRadio;
  t.radioBars = radioBars(in.rssiValid, in.rssi_dBm);
  if (in.net == HomeNet::Up) t.icons |= kIconWifi;
  t.wifiArcs = wifiArcs(in.wifiRssi_dBm);
  if (in.bleConnected) t.icons |= kIconBle;
  const bool err = oledErrorActive(p);
  if (err || !in.loraOk || in.busFault || in.stale) t.icons |= kIconWarn;

  if (!in.haveData) {
    setStr(t.status, sizeof(t.status), UI_TXT("Warte auf Daten", "Waiting for data"));
    setStr(t.value, sizeof(t.value), "--");
    setStr(t.sub, sizeof(t.sub), in.loraOk ? UI_TXT("Noch kein Status empfangen", "No status received yet")
                                           : UI_TXT("Funkmodul defekt", "Radio module fault"));
    return t;
  }

  if (err) {
    t.alert = true;
    setStr(t.status, sizeof(t.status), UI_TXT("Fehler", "Error"));
    setStr(t.errTitle, sizeof(t.errTitle), oled_detail::errorText(p.errorCode));
    setStr(t.errHint, sizeof(t.errHint), errorHint(p.errorCode));
    return t;
  }

  // State in plain words.
  switch (p.phase) {
    case HeaterPhase::Heating:
      setStr(t.status, sizeof(t.status),
             in.auxHeater ? UI_TXT("Zuheizer", "Aux heater") : (p.climateActive ? climateWords(ClimateStatus::HeaterRunning) : UI_TXT("Heizt", "Heating")));
      break;
    case HeaterPhase::RunOn: setStr(t.status, sizeof(t.status), UI_TXT("Nachlauf", "Run-on")); break;
    case HeaterPhase::Ventilating: setStr(t.status, sizeof(t.status), UI_TXT("Lueftet", "Ventilating")); break;
    case HeaterPhase::Off:
      setStr(t.status, sizeof(t.status), p.climateActive ? climateWords(p.climateStatus) : UI_TXT("Aus", "Off"));
      break;
    default: setStr(t.status, sizeof(t.status), UI_TXT("Unbekannt", "Unknown")); break;
  }

  // Big value: interior temperature, otherwise outside, otherwise nothing.
  if (p.interiorValid) {
    fmtTenths(t.value, sizeof(t.value), p.interior_dC);
    setStr(t.unit, sizeof(t.unit), "C");
    if (p.climateActive) {
      setStr(t.side1, sizeof(t.side1), UI_TXT("Ziel", "Target"));
      snprintf(t.side2, sizeof(t.side2), "%uC", (unsigned)p.climateTargetC);
    } else {
      setStr(t.side1, sizeof(t.side1), UI_TXT("Innen", "Inside"));
    }
  } else if (p.outsideValid) {
    fmtTenths(t.value, sizeof(t.value), p.outside_dC);
    setStr(t.unit, sizeof(t.unit), "C");
    setStr(t.side1, sizeof(t.side1), UI_TXT("Aussen", "Outside"));
  } else {
    setStr(t.value, sizeof(t.value), "--");
  }

  // One sentence, most important first.
  if (!in.loraOk) {
    setStr(t.sub, sizeof(t.sub), UI_TXT("Funkmodul defekt", "Radio module fault"));
  } else if (in.busFault) {
    setStr(t.sub, sizeof(t.sub), in.faultDetail == 4 ? UI_TXT("W-Bus gestoert", "W-Bus fault") : UI_TXT("CAN-Bus gestoert", "CAN bus fault"));
  } else if (in.stale) {
    setStr(t.sub, sizeof(t.sub), UI_TXT("Funk zum Fahrzeug schwach", "Weak link to the vehicle"));
  } else if (in.assumed) {
    setStr(t.sub, sizeof(t.sub), UI_TXT("Bus schlaeft, geschaetzt", "Bus asleep, estimated"));
  } else if (p.climateActive && p.climateRemainingMin > 0) {
    fmtLeft(t.sub, sizeof(t.sub), p.climateRemainingMin);
  } else if (p.phase == HeaterPhase::Heating) {
    unsigned w = p.powerW;
    if (w >= 1000) {
      unsigned tenths = (w + 50u) / 100u;
      snprintf(t.sub, sizeof(t.sub), UI_TXT("Heizt mit %u,%u kW", "Heating at %u.%u kW"), tenths / 10u, tenths % 10u);
    } else {
      snprintf(t.sub, sizeof(t.sub), UI_TXT("Heizt mit %u W", "Heating at %u W"), w);
    }
  } else if (p.phase == HeaterPhase::RunOn) {
    if (p.coolant_dC != kUnknownDC) {
      snprintf(tmp, sizeof(tmp), "%d", roundDeg(p.coolant_dC));
      snprintf(t.sub, sizeof(t.sub), UI_TXT("Kuehlt ab, Wasser %sC", "Cooling down, water %sC"), tmp);
    } else {
      setStr(t.sub, sizeof(t.sub), UI_TXT("Kuehlt ab", "Cooling down"));
    }
  } else if (p.phase == HeaterPhase::Off) {
    setStr(t.sub, sizeof(t.sub), UI_TXT("Lang druecken: Menue", "Hold the button: menu"));
  }
  return t;
}

// ---- Extra pages (short button press) ------------------------------------------------------------

enum class HomePage : uint8_t { Home, Outside, Voltage, Battery, Solar, Fuel, Link, Wifi, Count };

inline bool homePageAvailable(HomePage pg, const HomeInput& in) {
  if (!in.haveData && pg != HomePage::Home && pg != HomePage::Link && pg != HomePage::Battery && pg != HomePage::Wifi &&
      pg != HomePage::Solar)
    return false;
  switch (pg) {
    case HomePage::Home:
    case HomePage::Link: return true;
    case HomePage::Outside: return in.p.outsideValid;
    case HomePage::Voltage: return in.p.voltageValid;
    case HomePage::Battery: return in.battValid;
    case HomePage::Solar: return in.solarValid;
    case HomePage::Fuel: return true;
    case HomePage::Wifi: return in.net != HomeNet::None;
    default: return false;
  }
}

inline uint8_t homePageCount(const HomeInput& in) {
  uint8_t n = 0;
  for (uint8_t i = 0; i < (uint8_t)HomePage::Count; i++) n += homePageAvailable((HomePage)i, in) ? 1 : 0;
  return n;
}

inline uint8_t homePageIndex(HomePage pg, const HomeInput& in) {
  uint8_t idx = 0;
  for (uint8_t i = 0; i < (uint8_t)HomePage::Count; i++) {
    if ((HomePage)i == pg) return idx;
    if (homePageAvailable((HomePage)i, in)) idx++;
  }
  return 0;
}

// Next available page after pg, wrapping around to Home.
inline HomePage nextHomePage(HomePage pg, const HomeInput& in) {
  for (uint8_t step = 1; step <= (uint8_t)HomePage::Count; step++) {
    const HomePage c = (HomePage)(((uint8_t)pg + step) % (uint8_t)HomePage::Count);
    if (homePageAvailable(c, in)) return c;
  }
  return HomePage::Home;
}

// Text of an extra page (title, value, unit, sub). Reuses the heater page formats for voltage and fuel.
inline PageText formatHomePage(HomePage pg, const HomeInput& in) {
  using namespace home_detail;
  PageText t;
  memset(&t, 0, sizeof(t));
  switch (pg) {
    case HomePage::Outside:
      setStr(t.title, sizeof(t.title), UI_TXT("AUSSEN", "OUTSIDE"));
      fmtTenths(t.value, sizeof(t.value), in.p.outside_dC);
      setStr(t.unit, sizeof(t.unit), "C");
      if (in.p.interiorValid) {
        char tmp[16];
        fmtTenths(tmp, sizeof(tmp), in.p.interior_dC);
        snprintf(t.sub, sizeof(t.sub), UI_TXT("Innen %s", "Inside %s"), tmp);
      }
      break;
    case HomePage::Voltage: t = formatPage(OledPage::Voltage, in.p); break;
    case HomePage::Battery: {
      setStr(t.title, sizeof(t.title), UI_TXT("AKKU", "BATTERY"));
      const unsigned hundredths = ((unsigned)in.batt_mV + 5u) / 10u;
      snprintf(t.value, sizeof(t.value), "%u" UI_DEC_FMT "%02u", hundredths / 100u, hundredths % 100u);
      setStr(t.unit, sizeof(t.unit), "V");
      break;
    }
    case HomePage::Solar: {  // house battery (Victron voltage) and the solar yield right now
      setStr(t.title, sizeof(t.title), UI_TXT("SOLAR", "SOLAR"));
      if (in.solarPvValid) snprintf(t.value, sizeof(t.value), "%u", (unsigned)in.solarPv_W);
      else setStr(t.value, sizeof(t.value), "--");
      setStr(t.unit, sizeof(t.unit), "W");
      const unsigned hundredths = ((unsigned)in.solarBatt_mV + 5u) / 10u;
      snprintf(t.sub, sizeof(t.sub), UI_TXT("Bordbatt. %u,%02u V", "House %u.%02u V"), hundredths / 100u, hundredths % 100u);
      break;
    }
    case HomePage::Fuel: t = formatPage(OledPage::Fuel, in.p); break;
    case HomePage::Link:
      setStr(t.title, sizeof(t.title), UI_TXT("VERBINDUNG", "LINK"));
      if (!in.loraOk) {
        setStr(t.value, sizeof(t.value), UI_TXT("Defekt", "Fault"));
      } else if (in.rssiValid) {
        snprintf(t.value, sizeof(t.value), "%d", (int)in.rssi_dBm);
        setStr(t.unit, sizeof(t.unit), "dBm");
      } else {
        setStr(t.value, sizeof(t.value), in.stale || !in.haveData ? "--" : "OK");
      }
      {
        char snr[16] = {0};
        if (in.loraOk && in.rssiValid && in.snrValid) snprintf(snr, sizeof(snr), "SNR %d dB", (int)in.snr_dB);
        char rest[24] = {0};
        if (in.bleShown && in.bleName[0]) {
          setStr(rest, sizeof(rest), in.bleName);
        } else if (in.battValid) {
          unsigned tenths = ((unsigned)in.batt_mV + 50u) / 100u;
          snprintf(rest, sizeof(rest), UI_TXT("Akku %u,%u V", "Battery %u.%u V"), tenths / 10u, tenths % 10u);
        } else if (in.stale) {
          setStr(rest, sizeof(rest), UI_TXT("Funk schwach", "Weak link"));
        }
        if (snr[0] && rest[0]) snprintf(t.sub, sizeof(t.sub), "%.10s  %.15s", snr, rest);
        else setStr(t.sub, sizeof(t.sub), snr[0] ? snr : rest);
      }
      break;
    case HomePage::Wifi: {
      setStr(t.title, sizeof(t.title), UI_TXT("WLAN", "WIFI"));
      if (in.net == HomeNet::Up && in.wifiRssi_dBm != 0) {
        snprintf(t.value, sizeof(t.value), "%d", (int)in.wifiRssi_dBm);
        setStr(t.unit, sizeof(t.unit), "dBm");
        setStr(t.sub, sizeof(t.sub),
               in.wifiRssi_dBm >= -67 ? UI_TXT("Qualitaet gut", "Quality good")
               : in.wifiRssi_dBm >= -75 ? UI_TXT("Qualitaet mittel", "Quality fair")
                                         : UI_TXT("Qualitaet schwach", "Quality weak"));
      } else {
        setStr(t.value, sizeof(t.value), "--");
        setStr(t.sub, sizeof(t.sub), in.net == HomeNet::Up ? UI_TXT("WLAN verbunden", "WiFi connected") : UI_TXT("WLAN sucht", "WiFi searching"));
      }
      break;
    }
    default: break;
  }
  return t;
}

// Page navigation: a short press steps, 10 s without input return to Home.
struct HomeNav {
  static constexpr uint32_t kReturnMs = 10000;
  HomePage page = HomePage::Home;
  uint32_t lastInputMs = 0;

  void press(uint32_t now, const HomeInput& in) {
    page = nextHomePage(current(in), in);
    lastInputMs = now;
  }
  // Page to show now. Falls back to Home when the page lost its data or the timeout ran out.
  HomePage tick(uint32_t now, const HomeInput& in) {
    if (page != HomePage::Home && (uint32_t)(now - lastInputMs) >= kReturnMs) page = HomePage::Home;
    return page = current(in);
  }
  HomePage current(const HomeInput& in) const { return homePageAvailable(page, in) ? page : HomePage::Home; }
};

// ---- Menu list ------------------------------------------------------------------------------------

constexpr uint8_t kMenuRows = 3;

// First visible row so that the selection is in view, kept in the middle where possible.
inline uint8_t menuWindowStart(uint8_t count, uint8_t selected) {
  if (count <= kMenuRows) return 0;
  const uint8_t maxStart = count - kMenuRows;
  uint8_t start = selected > 0 ? selected - 1 : 0;
  return start > maxStart ? maxStart : start;
}

inline const char* menuHelp() { return UI_TXT("kurz weiter | lang OK", "short next | long OK"); }

// ---- Feedback overlay -------------------------------------------------------------------------------

enum class OverlayKind : uint8_t { None, Ok, Fail, Busy };

struct OledOverlay {
  static constexpr uint32_t kShowMs = 2000;
  OverlayKind kind = OverlayKind::None;
  char title[16] = {0};
  char sub[28] = {0};
  uint32_t untilMs = 0;  // 0 with Busy: until replaced

  void show(OverlayKind k, const char* t, const char* s, uint32_t now, uint32_t durMs = kShowMs) {
    kind = k;
    oled_detail::setStr(title, sizeof(title), t ? t : "");
    oled_detail::setStr(sub, sizeof(sub), s ? s : "");
    untilMs = k == OverlayKind::Busy ? 0 : now + durMs;
  }
  void clear() { kind = OverlayKind::None; }
  bool active(uint32_t now) {
    if (kind == OverlayKind::None) return false;
    if (kind != OverlayKind::Busy && (int32_t)(untilMs - now) <= 0) {
      kind = OverlayKind::None;
      return false;
    }
    return true;
  }
};

}  // namespace wh
