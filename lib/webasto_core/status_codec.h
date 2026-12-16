#pragma once
// Pack and unpack the LoRa status v5 and the BLE status v1. Pure C++, no Arduino.
// The same byte layouts are mirrored in android/protocol/src/main/kotlin/webasto/protocol/Status.kt and checked with android/protocol/src/test/resources/vectors.json.
#include <stdint.h>
#include <string.h>

#include "../common/protocol.h"
#include "ble_profile.h"
#include "heater_types.h"
#include "tx_power.h"

namespace wh {

// Error codes in StatusPayload.errClimate b0-3 (0..6 come from the heater, 8..10 from our side).
enum : uint8_t { kErrNotAdopted = 8, kErrUnsupported = 9, kErrNoBus = 10 };

// Values in display units. Unknown values use the sentinels: temperatures kUnknownDC, voltage 0,
// odometer 0xFFFFFFFF.
struct DecodedStatus {
  HeaterPhase phase = HeaterPhase::Unknown;
  bool busAwake = false, climateActive = false, interiorValid = false, transportHealthy = false, ignitionOn = false;
  uint8_t errorCode = 0;
  bool errorStored = false, assumed = false;
  ClimateStatus climateStatus = ClimateStatus::Off;
  int8_t rssi = 0, snr = 0;
  uint16_t lastCmdSeq = 0;
  uint16_t powerW = 0;
  uint16_t fuelUsedMl = 0;
  uint16_t fuelRate_mlph = 0;
  int16_t coolant_dC = kUnknownDC;
  int16_t interior_dC = kUnknownDC;
  int16_t outside_dC = kUnknownDC;
  uint16_t starter_mV = 0;  // starter battery
  uint32_t odometer_km = 0xFFFFFFFFu;
  uint8_t climateTargetC = 0;
  bool auxHeater = false;  // Zuheizer run (LoRa errClimate b6, BLE S_BODY b4)
};

// --- little endian helpers ---
inline void putU16(uint8_t* p, uint16_t v) { p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); }
inline void putU32(uint8_t* p, uint32_t v) { putU16(p, (uint16_t)v); putU16(p + 2, (uint16_t)(v >> 16)); }
inline uint16_t getU16(const uint8_t* p) { return (uint16_t)(p[0] | (p[1] << 8)); }
inline uint32_t getU32(const uint8_t* p) { return (uint32_t)getU16(p) | ((uint32_t)getU16(p + 2) << 16); }

// --- scaling to and from the wire encodings ---
inline uint8_t encCoolant(int16_t dC) {  // 0.75 * x - 48 degC
  if (dC == kUnknownDC) return 0xFF;
  int32_t x = ((int32_t)dC + 480) * 4 / 30;  // (dC/10 + 48) / 0.75
  if (x < 0) x = 0;
  if (x > 254) x = 254;
  return (uint8_t)x;
}
inline int16_t decCoolant(uint8_t raw) { return raw == 0xFF ? kUnknownDC : (int16_t)((raw * 75 - 4800) / 10); }
inline uint8_t encOutside(int16_t dC) {  // x / 2 - 50 degC
  if (dC == kUnknownDC) return 0xFF;
  int32_t x = ((int32_t)dC + 500) / 5;
  if (x < 0) x = 0;
  if (x > 254) x = 254;
  return (uint8_t)x;
}
inline int16_t decOutside(uint8_t raw) { return raw == 0xFF ? kUnknownDC : (int16_t)(raw * 5 - 500); }
inline uint8_t encVoltage(uint16_t mV) {  // x * 0.05 + 5 V
  if (mV == 0) return 0;
  int32_t x = ((int32_t)mV - 5000 + 25) / 50;
  if (x < 1) x = 1;
  if (x > 255) x = 255;
  return (uint8_t)x;
}
inline uint16_t decVoltage(uint8_t raw) { return raw == 0 ? 0 : (uint16_t)(raw * 50 + 5000); }

// --- LoRa status v5: snapshot -> wire (receiver) and wire -> display units (sender) ---
inline void packLoraStatus(const SystemSnapshot& s, uint16_t lastCmdSeq, uint8_t errorOverride, proto::StatusPayload& o) {
  const HeaterSnapshot& h = s.heater;
  memset(&o, 0, sizeof(o));
  o.flags = (uint8_t)((uint8_t)h.phase & 0x07) | (h.busAwake ? 0x08 : 0) | (s.climateActive ? 0x10 : 0) |
            (s.interiorValid ? 0x20 : 0) | (h.healthy ? 0x40 : 0) |
            ((h.ignitionOn.seen && h.ignitionOn.v) ? 0x80 : 0);
  uint8_t err = errorOverride ? errorOverride : h.errorCode;
  o.errClimate = (uint8_t)(err & 0x0F) | (h.errorStored ? 0x10 : 0) | (h.phaseAssumed ? 0x20 : 0) |
                 (h.auxHeater ? 0x40 : 0);
  o.climateStatus = (uint8_t)s.climateStatus;
  o.lastCmdSeq = lastCmdSeq;
  o.powerRaw = h.powerRaw;
  o.fuelUsedMl = h.fuelUsedMl;
  o.coolantRaw = encCoolant(h.coolant_dC);
  o.interior_dC = s.interiorValid ? s.interior_dC : kUnknownDC;
  o.outsideRaw = h.outside_dC.seen ? encOutside(h.outside_dC.v) : 0xFF;
  o.starterRaw = h.starter_mV.seen ? encVoltage(h.starter_mV.v) : 0;
  uint32_t km = h.odometer_km.seen ? (h.odometer_km.v & 0xFFFFFFu) : 0xFFFFFFu;
  o.odometer_km[0] = (uint8_t)km;
  o.odometer_km[1] = (uint8_t)(km >> 8);
  o.odometer_km[2] = (uint8_t)(km >> 16);
  o.climateTargetC = s.climateActive ? s.climateTargetC : 0;
}

inline DecodedStatus unpackLoraStatus(const proto::StatusPayload& p) {
  DecodedStatus d;
  d.phase = (HeaterPhase)(p.flags & 0x07);
  d.busAwake = p.flags & 0x08;
  d.climateActive = p.flags & 0x10;
  d.interiorValid = p.flags & 0x20;
  d.transportHealthy = p.flags & 0x40;
  d.ignitionOn = p.flags & 0x80;
  d.errorCode = p.errClimate & 0x0F;
  d.errorStored = p.errClimate & 0x10;
  d.assumed = p.errClimate & 0x20;
  d.auxHeater = p.errClimate & 0x40;
  d.climateStatus = (ClimateStatus)p.climateStatus;
  d.rssi = p.lastRssiDbm;
  d.snr = p.lastSnrDb;
  d.lastCmdSeq = p.lastCmdSeq;
  d.powerW = heatingPowerW(p.powerRaw);
  d.fuelRate_mlph = fuelRate_mlph(p.powerRaw);
  d.fuelUsedMl = p.fuelUsedMl;
  d.coolant_dC = decCoolant(p.coolantRaw);
  d.interior_dC = p.interior_dC;
  d.outside_dC = decOutside(p.outsideRaw);
  d.starter_mV = decVoltage(p.starterRaw);
  uint32_t km = (uint32_t)p.odometer_km[0] | ((uint32_t)p.odometer_km[1] << 8) | ((uint32_t)p.odometer_km[2] << 16);
  d.odometer_km = km == 0xFFFFFFu ? 0xFFFFFFFFu : km;
  d.climateTargetC = p.climateTargetC;
  return d;
}

// --- BLE status v1 (53 bytes) ---
struct BleExtra {            // values that are not part of DecodedStatus
  int16_t engineCoolant_dC = kUnknownDC;
  uint16_t durationMin = 0, remainingMin = 0;
  uint8_t linkAgeS = 0, lastCmdId = 0, lastCmdResult = 0;
  bool kl30Lost = false, stale = false;
  bool txAuto = false;  // TX power Auto is on (S_BODY b7); the level is txDbm
  uint8_t txDbm = 0;  // LoRa TX power of this device in dBm (2..20), 0 = unknown (34-byte status or invalid value)
  // Vehicle block (receiver only; the sender has no source for it over LoRa): unknown by default.
  uint16_t rpm = ble::kRpmUnknown;
  uint16_t speed_dKmh = ble::kSpeedUnknown;
  uint8_t fuelLevel_l = ble::kFuelUnknown;
  bool engineRunningKnown = false, engineRunning = false;
  bool pedalsKnown = false, clutchPressed = false, brakePressed = false;
  // Body block (receiver only): 0x470 and 0x5E1, gear derived from rpm / speed.
  bool bodyKnown = false, driverDoorOpen = false, lowBeam = false, reverseGear = false;
  bool blowerKnown = false, cabinBlowerOn = false;
  uint8_t gear = ble::kGearUnknownByte;
  // Solar block (receiver only, Victron SmartSolar): unknown by default, the sender never fills it.
  uint16_t board_mV = 0;  // board battery (Victron, or the heater supply over W-BUS)
  uint16_t solarPv_W = ble::kSolarPvUnknown;
  uint16_t solarYield_Wh = ble::kSolarYieldUnknown;
  int16_t solarCurrent_dA = ble::kSolarCurrentUnknown;
  uint8_t solarState = ble::kSolarByteUnknown;
  uint8_t solarError = ble::kSolarByteUnknown;
};

inline void packBleStatus(const DecodedStatus& d, const BleExtra& x, uint8_t out[ble::kStatusLen]) {
  memset(out, 0, ble::kStatusLen);
  out[ble::S_VER] = ble::kStatusVersion;
  out[ble::S_FLAGS] = (uint8_t)((uint8_t)d.phase & 0x07) | (d.busAwake ? 0x08 : 0) | (d.climateActive ? 0x10 : 0) |
                      (d.interiorValid ? 0x20 : 0) | (d.transportHealthy ? 0x40 : 0) | (d.ignitionOn ? 0x80 : 0);
  out[ble::S_ERR] = (uint8_t)(d.errorCode & 0x0F) | (d.errorStored ? 0x10 : 0) | (x.kl30Lost ? 0x20 : 0) |
                    (d.assumed ? 0x40 : 0) | (x.stale ? 0x80 : 0);
  out[ble::S_CLIMATE] = (uint8_t)d.climateStatus;
  putU16(out + ble::S_POWER_W, d.powerW);
  putU16(out + ble::S_FUEL_ML, d.fuelUsedMl);
  putU16(out + ble::S_FUEL_RATE_MLPH, d.fuelRate_mlph);
  putU16(out + ble::S_INTERIOR_DC, (uint16_t)d.interior_dC);
  putU16(out + ble::S_OUTSIDE_DC, (uint16_t)d.outside_dC);
  putU16(out + ble::S_COOLANT_DC, (uint16_t)d.coolant_dC);
  putU16(out + ble::S_ENGINE_DC, (uint16_t)x.engineCoolant_dC);
  putU16(out + ble::S_STARTER_MV, d.starter_mV);
  putU32(out + ble::S_ODOMETER_KM, d.odometer_km);
  out[ble::S_TARGET_C] = d.climateTargetC;
  putU16(out + ble::S_DURATION_MIN, x.durationMin);
  putU16(out + ble::S_REMAINING_MIN, x.remainingMin);
  out[ble::S_RSSI] = (uint8_t)d.rssi;
  out[ble::S_SNR] = (uint8_t)d.snr;
  out[ble::S_LINK_AGE_S] = x.linkAgeS;
  out[ble::S_LAST_CMD_ID] = x.lastCmdId;
  out[ble::S_LAST_CMD_RESULT] = x.lastCmdResult;
  out[ble::S_TX_DBM] = x.txDbm;
  putU16(out + ble::S_RPM, x.rpm);
  putU16(out + ble::S_SPEED_DKMH, x.speed_dKmh);
  out[ble::S_FUEL_L] = x.fuelLevel_l;
  out[ble::S_VEHICLE] = (x.engineRunningKnown ? (uint8_t)(0x10 | (x.engineRunning ? 0x01 : 0)) : 0) |
                        (x.pedalsKnown ? (uint8_t)(0x20 | (x.clutchPressed ? 0x02 : 0) | (x.brakePressed ? 0x04 : 0)) : 0);
  out[ble::S_BODY] = (x.bodyKnown ? (uint8_t)(0x20 | (x.driverDoorOpen ? 0x01 : 0) | (x.lowBeam ? 0x02 : 0) |
                                              (x.reverseGear ? 0x04 : 0))
                                  : 0) |
                     (x.blowerKnown ? (uint8_t)(0x40 | (x.cabinBlowerOn ? 0x08 : 0)) : 0) | (d.auxHeater ? 0x10 : 0) | (x.txAuto ? 0x80 : 0);
  out[ble::S_GEAR] = x.gear;
  putU16(out + ble::S_BOARD_MV, x.board_mV);
  putU16(out + ble::S_SOLAR_PV_W, x.solarPv_W);
  putU16(out + ble::S_SOLAR_YIELD_WH, x.solarYield_Wh);
  putU16(out + ble::S_SOLAR_CURRENT_DA, (uint16_t)x.solarCurrent_dA);
  out[ble::S_SOLAR_STATE] = x.solarState;
  out[ble::S_SOLAR_ERROR] = x.solarError;
}

inline bool unpackBleStatus(const uint8_t* in, size_t len, DecodedStatus& d, BleExtra& x) {
  if (len < ble::kStatusLenMin || in[ble::S_VER] != ble::kStatusVersion) return false;
  uint8_t f = in[ble::S_FLAGS], e = in[ble::S_ERR];
  d = DecodedStatus();
  x = BleExtra();
  d.phase = (HeaterPhase)(f & 0x07);
  d.busAwake = f & 0x08;
  d.climateActive = f & 0x10;
  d.interiorValid = f & 0x20;
  d.transportHealthy = f & 0x40;
  d.ignitionOn = f & 0x80;
  d.errorCode = e & 0x0F;
  d.errorStored = e & 0x10;
  x.kl30Lost = e & 0x20;
  d.assumed = e & 0x40;
  x.stale = e & 0x80;
  d.climateStatus = (ClimateStatus)in[ble::S_CLIMATE];
  d.powerW = getU16(in + ble::S_POWER_W);
  d.fuelUsedMl = getU16(in + ble::S_FUEL_ML);
  d.fuelRate_mlph = getU16(in + ble::S_FUEL_RATE_MLPH);
  d.interior_dC = (int16_t)getU16(in + ble::S_INTERIOR_DC);
  d.outside_dC = (int16_t)getU16(in + ble::S_OUTSIDE_DC);
  d.coolant_dC = (int16_t)getU16(in + ble::S_COOLANT_DC);
  x.engineCoolant_dC = (int16_t)getU16(in + ble::S_ENGINE_DC);
  d.starter_mV = getU16(in + ble::S_STARTER_MV);
  d.odometer_km = getU32(in + ble::S_ODOMETER_KM);
  d.climateTargetC = in[ble::S_TARGET_C];
  x.durationMin = getU16(in + ble::S_DURATION_MIN);
  x.remainingMin = getU16(in + ble::S_REMAINING_MIN);
  d.rssi = (int8_t)in[ble::S_RSSI];
  d.snr = (int8_t)in[ble::S_SNR];
  x.linkAgeS = in[ble::S_LINK_AGE_S];
  x.lastCmdId = in[ble::S_LAST_CMD_ID];
  x.lastCmdResult = in[ble::S_LAST_CMD_RESULT];
  x.txDbm = (len > ble::S_TX_DBM && validTxDbm(in[ble::S_TX_DBM])) ? in[ble::S_TX_DBM] : 0;
  if (len >= ble::kStatusLenVehicle) {
    x.rpm = getU16(in + ble::S_RPM);
    x.speed_dKmh = getU16(in + ble::S_SPEED_DKMH);
    x.fuelLevel_l = in[ble::S_FUEL_L];
    const uint8_t v = in[ble::S_VEHICLE];
    x.engineRunningKnown = v & 0x10;
    x.engineRunning = x.engineRunningKnown && (v & 0x01);
    x.pedalsKnown = v & 0x20;
    x.clutchPressed = x.pedalsKnown && (v & 0x02);
    x.brakePressed = x.pedalsKnown && (v & 0x04);
  }
  if (len >= ble::kStatusLenBody) {
    const uint8_t b = in[ble::S_BODY];
    x.bodyKnown = b & 0x20;
    x.driverDoorOpen = x.bodyKnown && (b & 0x01);
    x.lowBeam = x.bodyKnown && (b & 0x02);
    x.reverseGear = x.bodyKnown && (b & 0x04);
    x.blowerKnown = b & 0x40;
    x.cabinBlowerOn = x.blowerKnown && (b & 0x08);
    d.auxHeater = b & 0x10;
    x.txAuto = b & 0x80;
    x.gear = in[ble::S_GEAR];
  }
  if (len >= ble::kStatusLen) {
    x.board_mV = getU16(in + ble::S_BOARD_MV);
    x.solarPv_W = getU16(in + ble::S_SOLAR_PV_W);
    x.solarYield_Wh = getU16(in + ble::S_SOLAR_YIELD_WH);
    x.solarCurrent_dA = (int16_t)getU16(in + ble::S_SOLAR_CURRENT_DA);
    x.solarState = in[ble::S_SOLAR_STATE];
    x.solarError = in[ble::S_SOLAR_ERROR];
  }
  return true;
}

}  // namespace wh
