#pragma once
// Run-time LoRa TX power in dBm at the PA_BOOST pin (menu on both devices, BLE op OP_TX_POWER, serial).
// Pure logic, header only. The legal limit of the 433 MHz band is 10 mW ERP, so 10 dBm is the standard
// and everything above is only for antenna tests (20 dBm = 100 mW, SX1276 +20 dBm mode, PaDac 0x87).
#include <stdint.h>
#include <stdio.h>
#include <stddef.h>

namespace wh {

constexpr int kTxDbmMin = 2;
constexpr int kTxDbmMax = 20;
constexpr int kTxDbmDefault = 10;
constexpr int kTxDbmLegal = 10;  // above this the menu text gets a " !"

inline bool validTxDbm(int dbm) { return dbm >= kTxDbmMin && dbm <= kTxDbmMax; }
inline int clampTxDbm(int dbm) { return dbm < kTxDbmMin ? kTxDbmMin : (dbm > kTxDbmMax ? kTxDbmMax : dbm); }

// Level after every reset from the build flag LORA_TX_POWER_DBM (just clamped, not stored in flash).
inline int dbmFromBuildFlag(int flagDbm) { return clampTxDbm(flagDbm); }

// Steps of the menu item.
constexpr uint8_t kTxMenuStepCount = 8;
constexpr uint8_t kTxMenuSteps[kTxMenuStepCount] = {2, 5, 8, 10, 12, 14, 17, 20};

// The next menu step strictly above `current` (works from any value, 13 gives 14), wrapping to the
// lowest step after the highest.
inline int nextMenuDbm(int current) {
  for (uint8_t i = 0; i < kTxMenuStepCount; i++)
    if (kTxMenuSteps[i] > current) return kTxMenuSteps[i];
  return kTxMenuSteps[0];
}

// Menu text "TX: 10 dBm", " !" appended above the legal standard (the OLED has about 21 characters).
inline void txDbmLabel(int dbm, char* buf, size_t n) {
  snprintf(buf, n, "TX: %d dBm%s", dbm, dbm > kTxDbmLegal ? " !" : "");
}

// Menu cycle with Auto in front: setting 0 = Auto, otherwise the fixed dBm. Auto -> 2 -> 5 -> ... -> 20 -> Auto.
inline int nextMenuSetting(int setting) {
  if (setting <= 0) return kTxMenuSteps[0];
  if (setting >= kTxMenuSteps[kTxMenuStepCount - 1]) return 0;
  return nextMenuDbm(setting);
}

// Menu text with the Auto mode: "TX: Auto 10 dBm" (current level), otherwise like txDbmLabel.
inline void txSettingLabel(bool autoMode, int dbm, char* buf, size_t n) {
  if (!autoMode) {
    txDbmLabel(dbm, buf, n);
    return;
  }
  snprintf(buf, n, "TX: Auto %d dBm%s", dbm, dbm > kTxDbmLegal ? " !" : "");
}

// Radiated power in 0.1 mW units, rounded (2 dBm = 16, 10 dBm = 100, 20 dBm = 1000).
inline uint32_t dbmToMilliwattX10(int dbm) {
  // 10^(dbm/10) * 10 by repeated multiplication of the 10^(1/10) steps would drift, use a table.
  static const uint16_t kTable[] = {16, 20, 25, 32, 40, 50, 63, 79, 100, 126, 158, 200, 251, 316, 398, 501, 631, 794, 1000};
  if (dbm < kTxDbmMin) dbm = kTxDbmMin;
  if (dbm > kTxDbmMax) dbm = kTxDbmMax;
  return kTable[dbm - kTxDbmMin];
}

// PaConfig / PaDac register values that arduino-LoRa 0.8 writes for setTxPower(dbm, PA_OUTPUT_PA_BOOST_PIN):
//   2 dBm 0x80/0x84, 10 dBm 0x88/0x84, 17 dBm 0x8F/0x84, 18 dBm 0x8D/0x87, 19 dBm 0x8E/0x87, 20 dBm 0x8F/0x87.
inline uint8_t expectedPaConfig(int dbm) {
  dbm = clampTxDbm(dbm);
  if (dbm > 17) dbm -= 3;
  return (uint8_t)(0x80 | (dbm - 2));
}
inline uint8_t expectedPaDac(int dbm) { return clampTxDbm(dbm) > 17 ? 0x87 : 0x84; }

}  // namespace wh
