#include "can_frames.h"

namespace wh {

Frame make5D3(uint8_t byte0) {
  Frame f;
  f.id = kIdMode;
  f.dlc = 2;
  f.d[0] = byte0;
  f.d[1] = 0;
  return f;
}

bool decodeStatus(const Frame& f, Status3E5& o) {
  if (f.id != kIdStatus || f.dlc < 8) return false;
  o.radioBits = f.d[0];
  o.blower = f.d[1] & 0x01;
  o.controlLed = f.d[1] & 0x02;
  o.combustion = f.d[1] & 0x04;
  o.waterPump = f.d[1] & 0x08;
  o.errorCode = (f.d[1] >> 4) & 0x07;
  o.errorStored = f.d[1] & 0x80;
  uint16_t w = (uint16_t)(f.d[2] | (f.d[3] << 8));
  o.fuelMl = w & 0x3FFF;
  o.parkingHeater = w & 0x4000;
  o.kl30Lost = w & 0x8000;
  o.powerRaw = f.d[4];
  o.coolant_dC = f.d[5] == 0xFF ? kUnknownDC : (int16_t)(((int32_t)f.d[5] * 75 - 4800) / 10);
  o.fuelPump = f.d[6] & 0x01;
  o.waterWarmed = f.d[6] & 0x02;
  o.ventActive = f.d[7] & 0x01;
  return true;
}

HeaterPhase derivePhase(const Status3E5& s) {
  if (s.errorCode >= 3 && s.errorCode <= 6) return HeaterPhase::Error;
  if (s.ventActive) return HeaterPhase::Ventilating;
  if (s.controlLed || s.combustion || s.powerRaw != 0) return HeaterPhase::Heating;
  if (s.waterPump) return HeaterPhase::RunOn;
  return HeaterPhase::Off;
}

bool decodeVoltage(const Frame& f, uint16_t& mV) {
  if (f.id != kIdVoltage || f.dlc < 1) return false;
  mV = (uint16_t)(f.d[0] * 50u + 5000u);
  return true;
}

bool decodeOdometer(const Frame& f, uint32_t& km) {
  if (f.id != kIdOdometer || f.dlc < 4) return false;
  km = ((uint32_t)(f.d[3] & 0x0F) << 16) | ((uint32_t)f.d[2] << 8) | f.d[1];
  return true;
}

// d0 seen: 0x00/0x01 key off, 0x87 ignition on (engine stopped), 0x07 engine running,
// 0x05 briefly while the engine is switched off. Bit 1 is set exactly in the "on" states.
bool decodeIgnition(const Frame& f, bool& on, bool& engineRunning) {
  if (f.id != kIdIgnition || f.dlc < 1) return false;
  on = (f.d[0] & 0x02) != 0;
  engineRunning = on && (f.d[0] & 0x80) == 0;
  return true;
}

bool decodeEngineCoolant(const Frame& f, int16_t& dC) {
  if (f.id != kIdEngine || f.dlc < 4) return false;
  dC = (int16_t)(((int32_t)f.d[3] * 75 - 4800) / 10);  // 0.75 * x - 48 degC, same scale as 0x3E5 d5
  return true;
}

bool decodeOutside(const Frame& f, int16_t& dC) {
  if (f.id != kIdOutside || f.dlc < 6) return false;
  dC = (int16_t)((int)f.d[5] * 5 - 500);
  return true;
}

bool decodeEngine(const Frame& f, Engine35B& o) {
  if (f.id != kIdEngine || f.dlc < 5) return false;
  o.rpm = (uint16_t)((f.d[1] | (f.d[2] << 8)) / 4);
  o.clutchPressed = (f.d[4] & 0x08) == 0;
  o.brakePressed = (f.d[4] & 0x03) != 0;
  return true;
}

// km/h = (raw - 1) / 190, rounded to 0.1 km/h. d2 = 0xFF for about 1 s after the start of a drive.
bool decodeSpeed(const Frame& f, uint16_t& dKmh) {
  if (f.id != kIdSpeed || f.dlc < 3 || f.d[2] == 0xFF) return false;
  const uint32_t raw = (uint32_t)(f.d[1] | (f.d[2] << 8));
  dKmh = raw == 0 ? 0 : (uint16_t)(((raw - 1) * 10 + 95) / 190);
  return true;
}

// Unconfirmed: one reference point so far (d3 = 33 with 33 l on the cluster). A Golf 6 source says
// bit 7 of d3 is the low-fuel flag (below 10 l), so it is masked off here.
bool decodeFuelLevel(const Frame& f, uint8_t& litres) {
  if (f.id != kIdFuel || f.dlc < 4) return false;
  litres = f.d[3] & 0x7F;
  return true;
}

bool decodeBody(const Frame& f, Body470& o) {
  if (f.id != kIdBody || f.dlc < 3) return false;
  o.reverse = (f.d[0] & 0x20) != 0;
  o.driverDoorOpen = (f.d[1] & 0x01) != 0;
  o.lowBeam = f.d[2] != 0;
  return true;
}

bool decodeCabinBlower(const Frame& f, bool& on) {
  if (f.id != kIdBlower || f.dlc < 1) return false;
  on = (f.d[0] & 0x80) == 0;
  return true;
}

bool isAuxHeaterRun(const Status3E5& s, bool panelHeat) {
  return s.combustion && !s.controlLed && s.radioBits == 0 && !panelHeat;
}

uint8_t deriveGear(uint16_t rpm, uint16_t dKmh, bool clutchPressed) {
  if (clutchPressed || dKmh <= 50 || rpm == 0) return kGearNone;
  // ratio * 10 = rpm * 100 / dKmh (dKmh in 0.1 km/h)
  const uint32_t r10 = (uint32_t)rpm * 100u / dKmh;
  static const uint16_t kRatio10[3] = {1380, 720, 427};
  for (uint8_t g = 0; g < 3; g++) {
    const uint32_t lo = kRatio10[g] * 95u / 100u, hi = kRatio10[g] * 105u / 100u;
    if (r10 >= lo && r10 <= hi) return (uint8_t)(g + 1);
  }
  // 15 as the lower bound is an estimate (about 100 km/h at 1500 rpm), no 4th/5th gear data yet.
  if (r10 < kRatio10[2] * 95u / 100u && r10 >= 150 && rpm >= 1100) return kGearHigher;
  return kGearNone;
}

}  // namespace wh
