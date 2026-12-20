#pragma once
// Pure logic of the OLED home screen, the extra pages, the menu list and the feedback overlay.
// Shared by receiver and sender: each fills a HomeInput from its own data source. No Arduino or
// U8g2 includes, no float printf. Drawing lives in lib/common/oled_home.cpp.
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "oled_input.h"
#include "ui_text.h"

namespace wh {

// Link state of the WiFi/MQTT uplink (receiver only).
enum class HomeNet : uint8_t { None = 0, Connecting = 1, Up = 2 };

struct HomeInput {
  OledInput p;               // heater, temperatures, starter battery, climate, error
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
  bool boardValid = false;   // receiver: board battery voltage known (Victron record, W-BUS: heater supply)
  uint16_t board_mV = 0;
  bool pvValid = false;      // receiver: PV power from a fresh Victron record
  uint16_t pv_W = 0;
  bool loadValid = false;    // receiver: load output current from the same Victron record
  uint16_t load_dA = 0;
  bool remoteCellValid = false;  // sender only: the cell of this remote control, no car battery
  uint16_t remoteCell_mV = 0;
  bool rssiValid = false;    // RSSI of the last packet from the other device (sender: status, receiver: command)
  int16_t rssi_dBm = 0;
  bool snrValid = false;     // SNR of that same packet
  int8_t snr_dB = 0;
  int8_t wifiRssi_dBm = 0;   // receiver: WiFi RSSI while associated, 0 unknown
  bool linkPage = true;      // show the Link page (sender: RSSI and own cell; receiver: false)
};

// Width of the 6x12 sentence font: 21 characters in 128 px. Every sentence and every wrapped line stays within it.
constexpr size_t kOledCols = 21;
// The status line shares its row with up to four icons (48 px): 13 characters of 6x12 remain.
constexpr size_t kOledStatusCols = 13;

// Icons in the status line (right aligned, in this order).
enum : uint8_t { kIconRadio = 1, kIconWifi = 2, kIconBle = 4, kIconWarn = 8 };

struct HomeText {
  char status[24];   // state in plain words
  char value[12];    // big value
  char unit[4];      // unit next to it
  char side1[12];    // small text right of the single value ("Innen", "Aussen")
  bool tiles;        // interior and outside known: two tiles of 64 px instead of one big value
  char tileLabel[2][8];  // tiles: "Innen", "Aussen"
  char tileValue[2][8];  // tiles: whole degrees, large ("-12")
  char tileDec[2][4];    // tiles: the decimal, small next to the degrees (",3")
  uint8_t icons;
  uint8_t radioBars;  // 0..4 filled bars of the radio icon, from rssi_dBm (0 = no RSSI known)
  uint8_t wifiArcs;   // 1..3 arcs of the WiFi icon (plus the dot), from wifiRssi_dBm (3 when unknown)
};

namespace home_detail {

using oled_detail::fmtTenths;
using oled_detail::roundDeg;
using oled_detail::setStr;

inline const char* errorHint(uint8_t code) {
  switch (code) {
    case 1: return UI_TXT("Boardbatterie laden", "Charge the board battery");
    case 2: return UI_TXT("Tank fuellen", "Refuel");
    case 3: return UI_TXT("Heizung pruefen lassen", "Have the heater checked");
    case 4: return UI_TXT("Crash-Sperre pruefen", "Check the crash lock");
    case 6: return UI_TXT("Abkuehlen lassen", "Let it cool down");
    default: return UI_TXT("Aus und neu starten", "Switch off and restart");
  }
}

// Fault shown in the status line. The bus fault texts stay at 11 characters (up to four icons leave 69 px of 6x12),
// the radio texts at 12 (no radio icon then, so three icons).
inline const char* faultWords(const HomeInput& in) {
  if (!in.loraOk) return UI_TXT("Funk defekt", "Radio fault");
  if (in.busFault) return in.faultDetail == 4 ? UI_TXT("WBUS-Fehler", "WBUS fault") : UI_TXT("CAN-Fehler", "CAN fault");
  return UI_TXT("Funk schwach", "Weak radio");
}

// Status line texts, at most kOledStatusCols characters.
inline const char* climateWords(ClimateStatus s) {
  switch (s) {
    case ClimateStatus::Idle: return UI_TXT("Klima am Ziel", "Climate ok");
    case ClimateStatus::Starting: return UI_TXT("Klima startet", "Climate start");
    case ClimateStatus::HeaterRunning: return UI_TXT("Klima heizt", "Climate heat");
    case ClimateStatus::Pause: return UI_TXT("Klima Pause", "Climate pause");
    case ClimateStatus::SensorFault: return UI_TXT("Klima Fuehler", "Sensor fault");
    case ClimateStatus::LowBoardBattery: return UI_TXT("Klima Batt.", "Low battery");
    case ClimateStatus::Failed: return UI_TXT("Klima Fehler", "Climate fail");
    default: return UI_TXT("Klima aktiv", "Climate on");
  }
}

// Copies src and, when it is longer than kOledCols, breaks it at the last space that leaves the first line
// within kOledCols ('\n' between the lines). The second line is cut at kOledCols. Without a space the break is hard.
inline void wrapHint(char* dst, size_t n, const char* src) {
  if (n == 0) return;
  const size_t len = strlen(src);
  if (len <= kOledCols) {
    oled_detail::setStr(dst, n, src);
    return;
  }
  size_t brk = kOledCols;  // hard break when there is no space
  for (size_t i = kOledCols; i > 0; i--) {
    if (src[i] == ' ') {
      brk = i;
      break;
    }
  }
  size_t o = 0;
  for (size_t i = 0; i < brk && o + 1 < n; i++) dst[o++] = src[i];
  if (o + 1 < n) dst[o++] = '\n';
  size_t rest = brk + (src[brk] == ' ' ? 1 : 0);
  for (size_t c = 0; src[rest] && c < kOledCols && o + 1 < n; rest++, c++) dst[o++] = src[rest];
  dst[o] = 0;
}

// Big value and unit of a power page: "2,1" kW from 1000 W, "850" W below.
inline void fmtPowerBig(char* val, size_t vn, char* unit, size_t un, unsigned w) {
  if (w >= 1000) {
    const unsigned tenths = (w + 50u) / 100u;
    snprintf(val, vn, "%u" UI_DEC_FMT "%u", tenths / 10u, tenths % 10u);
    setStr(unit, un, "kW");
  } else {
    snprintf(val, vn, "%u", w);
    setStr(unit, un, "W");
  }
}

// Extra page tile: label, large part, small part and unit.
inline void setTile(PageText& t, int i, const char* label, const char* value, const char* dec, const char* unit) {
  setStr(t.tileLabel[i], sizeof(t.tileLabel[i]), label);
  setStr(t.tileValue[i], sizeof(t.tileValue[i]), value);
  setStr(t.tileDec[i], sizeof(t.tileDec[i]), dec);
  setStr(t.tileUnit[i], sizeof(t.tileUnit[i]), unit);
}

// Extra page tiles use the home tile size, so the large part has at most two digits and the small part one or two.

// Tile with kilowatts and one decimal ("2" ",5" kW, "0" ",8" kW) from watts.
inline void setTileKw(PageText& t, int i, const char* label, unsigned w) {
  const unsigned tenths = (w + 50u) / 100u;
  char val[8], dec[4];
  snprintf(val, sizeof(val), "%u", tenths / 10u);
  snprintf(dec, sizeof(dec), UI_DEC_FMT "%u", tenths % 10u);
  setTile(t, i, label, val, dec, "kW");
}

// Tile with litres from millilitres: two decimals below 10 l ("0" ",25" l), one decimal from 10 l ("12" ",3" l).
inline void setTileLitres(PageText& t, int i, const char* label, unsigned ml) {
  char val[8], dec[4];
  if (ml < 9995u) {
    const unsigned hundredths = (ml + 5u) / 10u;
    snprintf(val, sizeof(val), "%u", hundredths / 100u);
    snprintf(dec, sizeof(dec), UI_DEC_FMT "%02u", hundredths % 100u);
  } else {
    const unsigned tenths = (ml + 50u) / 100u;
    snprintf(val, sizeof(val), "%u", tenths / 10u);
    snprintf(dec, sizeof(dec), UI_DEC_FMT "%u", tenths % 10u);
  }
  setTile(t, i, label, val, dec, "l");
}

// Solar page: the right tile (load current) starts here, the PV tile on the left is 80 px wide.
constexpr uint8_t kSolarTileSplit = 80;

// Tile with a value in tenths and one decimal ("1" ",2" A).
inline void setTileTenths(PageText& t, int i, const char* label, uint16_t tenths, const char* unit) {
  char val[8], dec[4];
  snprintf(val, sizeof(val), "%u", (unsigned)(tenths / 10u));
  snprintf(dec, sizeof(dec), UI_DEC_FMT "%u", (unsigned)(tenths % 10u));
  setTile(t, i, label, val, dec, unit);
}

// Tile with volts and one decimal ("12" ",4" V).
inline void setTileVolts(PageText& t, int i, const char* label, unsigned mV) {
  const unsigned tenths = (mV + 50u) / 100u;
  char val[8], dec[4];
  snprintf(val, sizeof(val), "%u", tenths / 10u);
  snprintf(dec, sizeof(dec), UI_DEC_FMT "%u", tenths % 10u);
  setTile(t, i, label, val, dec, "V");
}

// Home tile: whole degrees ("-12", "-0" below zero) and the decimal (",3") from tenths of a degree.
inline void fmtTile(char* ip, size_t in, char* dec, size_t dn, int dC) {
  const unsigned a = (unsigned)(dC < 0 ? -dC : dC);
  snprintf(ip, in, "%s%u", dC < 0 ? "-" : "", a / 10u);
  snprintf(dec, dn, UI_DEC_FMT "%u", a % 10u);
}

// Tile with degrees as on the home screen: whole degrees large, the decimal small ("85" ",3" C).
inline void setTileDeg(PageText& t, int i, const char* label, int dC) {
  char val[8], dec[4];
  fmtTile(val, sizeof(val), dec, sizeof(dec), dC);
  setTile(t, i, label, val, dec, "C");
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

// Home screen text: state or fault, big value, side text, icons.
inline HomeText formatHome(const HomeInput& in) {
  using namespace home_detail;
  HomeText t;
  memset(&t, 0, sizeof(t));
  const OledInput& p = in.p;

  // Icons.
  if (in.loraOk && !in.stale && in.haveData) t.icons |= kIconRadio;
  t.radioBars = radioBars(in.rssiValid, in.rssi_dBm);
  if (in.net == HomeNet::Up) t.icons |= kIconWifi;
  t.wifiArcs = wifiArcs(in.wifiRssi_dBm);
  if (in.bleConnected) t.icons |= kIconBle;
  const bool err = oledErrorActive(p);
  if (err || !in.loraOk || in.busFault || in.stale) t.icons |= kIconWarn;

  if (!in.haveData) {
    setStr(t.status, sizeof(t.status), in.loraOk ? UI_TXT("Keine Daten", "No data") : faultWords(in));
    setStr(t.value, sizeof(t.value), "--");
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
    setStr(t.side1, sizeof(t.side1), UI_TXT("Innen", "Inside"));
    if (p.outsideValid) {  // both known: two tiles, whole degrees large and the decimal small
      t.tiles = true;
      setStr(t.tileLabel[0], sizeof(t.tileLabel[0]), UI_TXT("Innen", "In"));
      fmtTile(t.tileValue[0], sizeof(t.tileValue[0]), t.tileDec[0], sizeof(t.tileDec[0]), p.interior_dC);
      setStr(t.tileLabel[1], sizeof(t.tileLabel[1]), UI_TXT("Aussen", "Out"));
      fmtTile(t.tileValue[1], sizeof(t.tileValue[1]), t.tileDec[1], sizeof(t.tileDec[1]), p.outside_dC);
    }
  } else if (p.outsideValid) {
    fmtTenths(t.value, sizeof(t.value), p.outside_dC);
    setStr(t.unit, sizeof(t.unit), "C");
    setStr(t.side1, sizeof(t.side1), UI_TXT("Aussen", "Outside"));
  } else {
    setStr(t.value, sizeof(t.value), "--");
  }

  // An error and a fault replace the state in the status line, the most important first: the error, then the radio and
  // bus faults. The details of the error are on the Fehler page.
  if (err) setStr(t.status, sizeof(t.status), oled_detail::errorStatus(p.errorCode));
  else if (!in.loraOk || in.busFault || in.stale) setStr(t.status, sizeof(t.status), faultWords(in));
  return t;
}

// ---- Extra pages (short button press) ------------------------------------------------------------

// Heater: power and fuel used. Temps: heater and engine coolant. Battery: starter and board battery.
enum class HomePage : uint8_t { Home, Error, Climate, Solar, Heater, Temps, Battery, Link, Wifi, Count };

// A page without data is skipped. Home always exists, Link on the sender (the receiver sets linkPage = false).
// Heater, Temps and Battery show two values side by side when both are known, otherwise the one that is.
inline bool homePageAvailable(HomePage pg, const HomeInput& in) {
  const OledInput& p = in.p;
  switch (pg) {
    case HomePage::Home: return true;
    case HomePage::Link: return in.linkPage;
    case HomePage::Solar: return in.pvValid;  // from the receiver's own Victron link, no LoRa status needed
    case HomePage::Battery:  // board voltage from the receiver's own Victron link, no LoRa status needed
      if (in.boardValid) return true;
      break;
    case HomePage::Wifi: return in.net != HomeNet::None;
    default: break;
  }
  if (!in.haveData) return false;
  switch (pg) {
    case HomePage::Heater: return true;  // fuel used always, the power only while heating
    case HomePage::Error: return oledErrorActive(p);  // an active heater error; Home shows its short name
    case HomePage::Climate: return p.climateActive;
    case HomePage::Temps: return p.coolant_dC != kUnknownDC || p.engineCoolantValid;
    case HomePage::Battery: return p.starterValid;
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

// Text of an extra page (title, value, unit, sub). The title stays short (11 characters at most, the page dots
// take the right half of the line); the sub line carries the full battery names.
inline PageText formatHomePage(HomePage pg, const HomeInput& in) {
  using namespace home_detail;
  PageText t;
  memset(&t, 0, sizeof(t));
  const OledInput& p = in.p;
  switch (pg) {
    case HomePage::Error:  // error name large, the hint below; the code in the title
      if (p.errorCode) snprintf(t.title, sizeof(t.title), UI_TXT("FEHLER %u", "ERROR %u"), (unsigned)p.errorCode);
      else setStr(t.title, sizeof(t.title), UI_TXT("FEHLER", "ERROR"));
      setStr(t.value, sizeof(t.value), oled_detail::errorText(p.errorCode));
      wrapHint(t.sub, sizeof(t.sub), errorHint(p.errorCode));
      break;
    case HomePage::Climate:  // remaining time large, the target below; the state is in the Home status line
      setStr(t.title, sizeof(t.title), UI_TXT("KLIMA", "CLIMATE"));
      if (p.climateRemainingMin >= 60) {
        snprintf(t.value, sizeof(t.value), "%u:%02u", (unsigned)p.climateRemainingMin / 60u, (unsigned)p.climateRemainingMin % 60u);
        setStr(t.unit, sizeof(t.unit), "h");
      } else if (p.climateRemainingMin > 0) {
        snprintf(t.value, sizeof(t.value), "%u", (unsigned)p.climateRemainingMin);
        setStr(t.unit, sizeof(t.unit), "min");
      } else {
        setStr(t.value, sizeof(t.value), "--");
      }
      snprintf(t.sub, sizeof(t.sub), UI_TXT("Ziel %uC", "Goal %uC"), (unsigned)p.climateTargetC);
      break;
    case HomePage::Heater:
      if (p.phase == HeaterPhase::Heating) {  // power and fuel used
        t.tiles = true;
        setStr(t.title, sizeof(t.title), UI_TXT("HEIZUNG", "HEATER"));
        setTileKw(t, 0, UI_TXT("Leistung", "Power"), p.powerW);
        setTileLitres(t, 1, UI_TXT("Verbrauch", "Fuel"), p.fuelUsedMl);
      } else {  // fuel used of the last run
        setStr(t.title, sizeof(t.title), UI_TXT("VERBRAUCH", "FUEL"));
        snprintf(t.value, sizeof(t.value), "%u", (unsigned)p.fuelUsedMl);
        setStr(t.unit, sizeof(t.unit), "ml");
      }
      break;
    case HomePage::Solar:
      setStr(t.title, sizeof(t.title), UI_TXT("SOLAR", "SOLAR"));
      fmtPowerBig(t.value, sizeof(t.value), t.unit, sizeof(t.unit), in.pv_W);
      if (in.loadValid) {  // PV power and the load output current side by side
        t.tiles = true;
        // PV in whole watts (up to 220 W on this charger, "220 W" is 69 px) needs the wider tile, the load current (up
        // to 9 A, "9,9 A" 39 px) the narrower one.
        char w[8];
        snprintf(w, sizeof w, "%u", (unsigned)in.pv_W);
        setTile(t, 0, UI_TXT("PV", "PV"), w, "", "W");
        setTileTenths(t, 1, UI_TXT("Last", "Load"), in.load_dA, "A");
        t.tileSplit = kSolarTileSplit;
      }  // a charger without load output: the PV power alone, full screen
      break;
    case HomePage::Temps: {  // heater coolant (0x3E5) and engine coolant (0x35B, not while the bus sleeps)
      setStr(t.title, sizeof(t.title), UI_TXT("KUEHLMITTEL", "COOLANT"));
      const bool heater = p.coolant_dC != kUnknownDC;
      if (heater && p.engineCoolantValid) {
        t.tiles = true;
        setTileDeg(t, 0, UI_TXT("Heizung", "Heater"), p.coolant_dC);
        setTileDeg(t, 1, UI_TXT("Motor", "Engine"), p.engineCoolant_dC);
      } else {
        snprintf(t.value, sizeof(t.value), "%d", roundDeg(heater ? p.coolant_dC : p.engineCoolant_dC));
        setStr(t.unit, sizeof(t.unit), "C");  // interior and outside are on the Home screen
        setStr(t.sub, sizeof(t.sub), heater ? UI_TXT("Heizung", "Heater") : UI_TXT("Motor", "Engine"));
      }
      break;
    }
    case HomePage::Battery:  // starter: CAN 0x571; board: Victron record (W-BUS build: the heater supply)
      if (p.starterValid && in.boardValid) {
        t.tiles = true;
        setStr(t.title, sizeof(t.title), UI_TXT("BATTERIE", "BATTERY"));
        setTileVolts(t, 0, UI_TXT("Starter", "Starter"), p.starter_mV);
        setTileVolts(t, 1, UI_TXT("Board", "Board"), in.board_mV);
      } else if (p.starterValid) {
        setStr(t.title, sizeof(t.title), UI_TXT("STARTER", "STARTER"));
        oled_detail::fmtVolts(t.value, sizeof(t.value), p.starter_mV);
        setStr(t.unit, sizeof(t.unit), "V");
        setStr(t.sub, sizeof(t.sub), UI_TXT("Starterbatterie", "Starter battery"));
      } else {
        setStr(t.title, sizeof(t.title), UI_TXT("BOARD", "BOARD"));
        oled_detail::fmtVolts(t.value, sizeof(t.value), in.board_mV);
        setStr(t.unit, sizeof(t.unit), "V");
        setStr(t.sub, sizeof(t.sub), UI_TXT("Boardbatterie", "Board battery"));  // PV is on the Solar page
      }
      break;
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
        } else if (in.remoteCellValid) {  // sender: the cell of the remote control itself
          unsigned tenths = ((unsigned)in.remoteCell_mV + 50u) / 100u;
          snprintf(rest, sizeof(rest), UI_TXT("Akku %u,%u V", "Cell %u.%u V"), tenths / 10u, tenths % 10u);
        } else if (in.stale) {
          setStr(rest, sizeof(rest), UI_TXT("schwach", "weak"));
        }
        // One sentence of kOledCols: SNR and the rest when both fit, otherwise the rest (BLE name) alone.
        if (snr[0] && rest[0] && strlen(snr) + 1 + strlen(rest) <= kOledCols) {
          char both[48];
          snprintf(both, sizeof(both), "%s %s", snr, rest);
          setStr(t.sub, sizeof(t.sub), both);
        } else {
          setStr(t.sub, kOledCols + 1, rest[0] ? rest : snr);
        }
      }
      break;
    case HomePage::Wifi:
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
    default: break;
  }
  return t;
}

// Page navigation: a short press steps, 5 min without input return to Home. Every press starts the time again.
struct HomeNav {
  static constexpr uint32_t kReturnMs = 5UL * 60UL * 1000UL;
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
