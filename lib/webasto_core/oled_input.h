#pragma once
// Pure data and text helpers shared by the OLED home screen and its extra pages (oled_home_logic.h).
// No Arduino or U8g2 includes, no float printf. Receiver and sender both fill an OledInput.
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "heater_types.h"
#include "ui_text.h"

namespace wh {

// What the screens show: heater, temperatures, batteries, climate, error. Filled from a snapshot (receiver)
// or from the last LoRa status (sender).
struct OledInput {
  HeaterPhase phase = HeaterPhase::Unknown;
  uint16_t powerW = 0;
  uint16_t fuelUsedMl = 0;
  int16_t coolant_dC = kUnknownDC;  // heater coolant (0x3E5)
  int16_t engineCoolant_dC = kUnknownDC;  // engine coolant (0x35B), receiver only
  bool engineCoolantValid = false;
  int16_t interior_dC = kUnknownDC;
  bool interiorValid = false;
  int16_t outside_dC = kUnknownDC;
  bool outsideValid = false;
  uint16_t starter_mV = 0;  // starter battery (CAN 0x571)
  bool starterValid = false;
  bool climateActive = false;
  ClimateStatus climateStatus = ClimateStatus::Off;
  uint8_t climateTargetC = 20;
  uint16_t climateRemainingMin = 0;
  uint8_t errorCode = 0;
  bool senderActive = false;
};

struct PageText {
  char title[12];
  char value[16];  // long enough for "Heizg. defekt"
  char unit[8];
  char sub[48];  // sentence line, up to two lines of 21 characters separated by '\n'
  bool alert;
  bool tiles;            // two values side by side instead of value, unit and sub
  char tileLabel[2][12]; // small label above each value
  char tileValue[2][8];  // large part ("12", "850")
  char tileDec[2][4];    // small part right of it (",45"), may be empty
  char tileUnit[2][4];   // unit above the small part
  uint8_t tileSplit;     // x where the right tile starts; 0 = the middle (64)
};

// Builds the screen input from a snapshot.
inline OledInput makeOledInput(const SystemSnapshot& s) {
  OledInput in;
  const HeaterSnapshot& h = s.heater;
  in.phase = h.phase;
  in.powerW = heatingPowerW(h.powerRaw);
  in.fuelUsedMl = h.fuelUsedMl;
  in.coolant_dC = h.coolant_dC;
  in.engineCoolant_dC = h.engineCoolant_dC.v;
  in.engineCoolantValid = h.engineCoolant_dC.fresh(s.nowMs, kEngineCoolantMaxAgeMs) && h.engineCoolant_dC.v != kUnknownDC;
  in.interior_dC = s.interior_dC;
  in.interiorValid = s.interiorValid && s.interior_dC != kUnknownDC;
  in.outside_dC = h.outside_dC.v;
  in.outsideValid = h.outside_dC.seen && h.outside_dC.v != kUnknownDC;
  in.starter_mV = h.starter_mV.v;
  in.starterValid = h.starter_mV.fresh(s.nowMs, kStarterMaxAgeMs) && h.starter_mV.v != 0;
  in.climateActive = s.climateActive;
  in.climateStatus = s.climateStatus;
  in.climateTargetC = s.climateTargetC;
  in.climateRemainingMin = s.climateRemainingMin;
  in.errorCode = h.errorCode;
  in.senderActive = s.senderActive;
  return in;
}

inline bool oledErrorActive(const OledInput& in) {
  return in.errorCode != 0 || in.phase == HeaterPhase::Error;
}

// The heater is on: Heating, RunOn or Ventilating.
inline bool oledHeaterOn(HeaterPhase p) {
  return p == HeaterPhase::Heating || p == HeaterPhase::RunOn || p == HeaterPhase::Ventilating;
}

namespace oled_detail {

inline void setStr(char* dst, size_t n, const char* src) {
  size_t i = 0;
  for (; i + 1 < n && src[i]; i++) dst[i] = src[i];
  dst[i] = 0;
}

// Tenths -> "-12,5" (decimal comma; "-12.5" with UI_LANG_EN).
inline void fmtTenths(char* dst, size_t n, int tenths) {
  unsigned a = (unsigned)(tenths < 0 ? -tenths : tenths);
  snprintf(dst, n, "%s%u" UI_DEC_FMT "%u", tenths < 0 ? "-" : "", a / 10u, a % 10u);
}

// Integer degrees from 0.1 degC, rounded half away from zero.
inline int roundDeg(int dC) { return dC >= 0 ? (dC + 5) / 10 : -((-dC + 5) / 10); }

inline const char* errorText(uint8_t code) {
  switch (code) {
    case 1: return UI_TXT("Boardbatt. leer", "Board batt. low");
    case 2: return UI_TXT("Tank leer", "Tank empty");
    case 3: return UI_TXT("Heizg. defekt", "Heater fault");
    case 4: return UI_TXT("Crash", "Crash");
    case 5: return UI_TXT("Stoerung", "Fault");
    case 6: return UI_TXT("Ueberhitzung", "Overheat");
    default: return UI_TXT("Stoerung", "Fault");
  }
}

// Short error name for the Home status line, at most 13 characters (kOledStatusCols).
inline const char* errorStatus(uint8_t code) {
  switch (code) {
    case 1: return UI_TXT("Batterie leer", "Battery low");
    case 2: return UI_TXT("Tank leer", "Tank empty");
    case 3: return UI_TXT("Heizg. defekt", "Heater fault");
    case 4: return UI_TXT("Crash", "Crash");
    case 6: return UI_TXT("Ueberhitzung", "Overheat");
    default: return UI_TXT("Stoerung", "Fault");
  }
}

// Volts with two decimals from mV, for the battery pages.
inline void fmtVolts(char* dst, size_t n, unsigned mV) {
  const unsigned hundredths = (mV + 5u) / 10u;
  snprintf(dst, n, "%u" UI_DEC_FMT "%02u", hundredths / 100u, hundredths % 100u);
}

}  // namespace oled_detail

}  // namespace wh
