#include <unity.h>

#include "can_frames.h"

using namespace wh;

void setUp() {}
void tearDown() {}

static Frame f3e5(const uint8_t (&b)[8]) {
  Frame f;
  f.id = kIdStatus;
  f.dlc = 8;
  for (int i = 0; i < 8; i++) f.d[i] = b[i];
  return f;
}

static Status3E5 dec(const uint8_t (&b)[8]) {
  Status3E5 s;
  TEST_ASSERT_TRUE(decodeStatus(f3e5(b), s));
  return s;
}

void test_status_off() {
  const uint8_t b[8] = {0x00, 0x00, 0x00, 0x40, 0x00, 0x4C, 0x00, 0x00};
  Status3E5 s = dec(b);
  TEST_ASSERT_EQUAL_INT16(90, s.coolant_dC);
  TEST_ASSERT_EQUAL(HeaterPhase::Off, derivePhase(s));
  TEST_ASSERT_EQUAL_UINT16(0, s.fuelMl);
  TEST_ASSERT_TRUE(s.parkingHeater);
  TEST_ASSERT_FALSE(s.kl30Lost);
}

void test_status_heating() {
  const uint8_t b[8] = {0x00, 0x0A, 0x01, 0x40, 0x44, 0x65, 0x02, 0x00};
  Status3E5 s = dec(b);
  TEST_ASSERT_EQUAL_INT16(277, s.coolant_dC);
  TEST_ASSERT_EQUAL_UINT16(1, s.fuelMl);
  TEST_ASSERT_EQUAL_UINT8(0x44, s.powerRaw);
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, derivePhase(s));
  TEST_ASSERT_TRUE(s.controlLed);
  TEST_ASSERT_TRUE(s.waterPump);
  TEST_ASSERT_TRUE(s.waterWarmed);
}

void test_status_runon() {
  const uint8_t b[8] = {0x00, 0x08, 0x0A, 0x40, 0x00, 0x7C, 0x02, 0x00};
  Status3E5 s = dec(b);
  TEST_ASSERT_EQUAL_INT16(450, s.coolant_dC);
  TEST_ASSERT_EQUAL_UINT16(10, s.fuelMl);
  TEST_ASSERT_EQUAL(HeaterPhase::RunOn, derivePhase(s));
}

void test_status_vent() {
  const uint8_t b[8] = {0x00, 0x09, 0x08, 0x40, 0x00, 0x70, 0x02, 0x01};
  Status3E5 s = dec(b);
  TEST_ASSERT_EQUAL_INT16(360, s.coolant_dC);
  TEST_ASSERT_TRUE(s.blower);
  TEST_ASSERT_EQUAL(HeaterPhase::Ventilating, derivePhase(s));
}

void test_status_overheat() {
  const uint8_t b[8] = {0x00, 0xE0, 0x00, 0x00, 0x00, 0xFF, 0x00, 0x00};
  Status3E5 s = dec(b);
  TEST_ASSERT_EQUAL_UINT8(6, s.errorCode);
  TEST_ASSERT_TRUE(s.errorStored);
  TEST_ASSERT_EQUAL_INT16(kUnknownDC, s.coolant_dC);
  TEST_ASSERT_EQUAL(HeaterPhase::Error, derivePhase(s));
}

void test_status_rejects_short_or_wrong_id() {
  Status3E5 s;
  Frame f;
  f.id = kIdStatus;
  f.dlc = 7;
  TEST_ASSERT_FALSE(decodeStatus(f, s));
  f.dlc = 8;
  f.id = 0x123;
  TEST_ASSERT_FALSE(decodeStatus(f, s));
}

void test_voltage() {
  Frame f;
  f.id = kIdVoltage;
  f.dlc = 8;
  f.d[0] = 0x00;
  uint16_t mV = 0;
  TEST_ASSERT_TRUE(decodeVoltage(f, mV));
  TEST_ASSERT_EQUAL_UINT16(5000, mV);
  f.d[0] = 164;
  TEST_ASSERT_TRUE(decodeVoltage(f, mV));
  TEST_ASSERT_EQUAL_UINT16(13200, mV);
}

void test_odometer() {
  Frame f;
  f.id = kIdOdometer;
  f.dlc = 8;
  f.d[1] = 0x7A;
  f.d[2] = 0x85;
  f.d[3] = 0xF4;
  uint32_t km = 0;
  TEST_ASSERT_TRUE(decodeOdometer(f, km));
  TEST_ASSERT_EQUAL_UINT32(296314, km);
}

void test_ignition() {
  Frame f;
  f.id = kIdIgnition;
  f.dlc = 8;
  struct C { uint8_t d0; bool on, running; };
  // measured 2026-11-29: 01 key off (older captures 00), 87 ignition on, 07 engine running,
  // 05 briefly while the engine is switched off
  const C cases[] = {{0x00, false, false}, {0x01, false, false}, {0x87, true, false},
                     {0x07, true, true}, {0x05, false, false}};
  for (const C& c : cases) {
    f.d[0] = c.d0;
    bool on = !c.on, running = !c.running;
    TEST_ASSERT_TRUE(decodeIgnition(f, on, running));
    TEST_ASSERT_EQUAL_MESSAGE(c.on, on, "on");
    TEST_ASSERT_EQUAL_MESSAGE(c.running, running, "running");
  }
  f.id = kIdEngine;
  bool on = true, running = true;
  TEST_ASSERT_FALSE(decodeIgnition(f, on, running));
  TEST_ASSERT_TRUE(on);  // unchanged
}

void test_engine_coolant() {
  Frame f;
  f.id = kIdEngine;
  f.dlc = 8;
  int16_t t = 0;
  f.d[3] = 82;  // cold equilibrium, matches the heater's 0x3E5 d5
  TEST_ASSERT_TRUE(decodeEngineCoolant(f, t));
  TEST_ASSERT_EQUAL_INT16(135, t);
  f.d[3] = 143;  // 59.25 degC, truncated like 0x3E5
  TEST_ASSERT_TRUE(decodeEngineCoolant(f, t));
  TEST_ASSERT_EQUAL_INT16(592, t);
  f.d[3] = 60;
  TEST_ASSERT_TRUE(decodeEngineCoolant(f, t));
  TEST_ASSERT_EQUAL_INT16(-30, t);
  f.dlc = 3;
  TEST_ASSERT_FALSE(decodeEngineCoolant(f, t));
}

void test_engine_35b() {
  Frame f;
  f.id = kIdEngine;
  f.dlc = 8;
  f.d[1] = 0x2C;  // 6188 * 0.25 = 1547 rpm (user read 1548)
  f.d[2] = 0x18;
  f.d[4] = 0x08;  // clutch released, brake not pressed
  Engine35B e;
  TEST_ASSERT_TRUE(decodeEngine(f, e));
  TEST_ASSERT_EQUAL_UINT16(1547, e.rpm);
  TEST_ASSERT_FALSE(e.clutchPressed);
  TEST_ASSERT_FALSE(e.brakePressed);
  f.d[1] = 0x83;  // 3459 * 0.25 = 864.75 -> 864
  f.d[2] = 0x0D;
  f.d[4] = 0x0B;  // brake pressed (both bits), clutch released
  TEST_ASSERT_TRUE(decodeEngine(f, e));
  TEST_ASSERT_EQUAL_UINT16(864, e.rpm);
  TEST_ASSERT_FALSE(e.clutchPressed);
  TEST_ASSERT_TRUE(e.brakePressed);
  f.d[4] = 0x01;  // clutch pressed, one brake bit
  TEST_ASSERT_TRUE(decodeEngine(f, e));
  TEST_ASSERT_TRUE(e.clutchPressed);
  TEST_ASSERT_TRUE(e.brakePressed);
  f.dlc = 4;
  TEST_ASSERT_FALSE(decodeEngine(f, e));
  f.dlc = 8;
  f.id = kIdSpeed;
  TEST_ASSERT_FALSE(decodeEngine(f, e));
}

void test_speed() {
  Frame f;
  f.id = kIdSpeed;
  f.dlc = 8;
  uint16_t v = 0;
  f.d[1] = 0x62;  // 5986: (5986 - 1) / 190 = 31.5 km/h
  f.d[2] = 0x17;
  TEST_ASSERT_TRUE(decodeSpeed(f, v));
  TEST_ASSERT_EQUAL_UINT16(315, v);
  f.d[1] = 0x01;
  f.d[2] = 0x00;
  TEST_ASSERT_TRUE(decodeSpeed(f, v));
  TEST_ASSERT_EQUAL_UINT16(0, v);
  f.d[1] = 0x00;
  TEST_ASSERT_TRUE(decodeSpeed(f, v));
  TEST_ASSERT_EQUAL_UINT16(0, v);
  v = 123;
  f.d[1] = 0xAB;  // seen at the start of the drive: A8 AB FF
  f.d[2] = 0xFF;
  TEST_ASSERT_FALSE(decodeSpeed(f, v));
  TEST_ASSERT_EQUAL_UINT16(123, v);
}

void test_fuel_level() {
  Frame f;
  f.id = kIdFuel;
  f.dlc = 8;
  f.d[3] = 0x21;
  uint8_t l = 0;
  TEST_ASSERT_TRUE(decodeFuelLevel(f, l));
  TEST_ASSERT_EQUAL_UINT8(33, l);
  f.d[3] = 0x80 | 0x08;  // low-fuel flag set (Golf 6 layout): 8 l
  TEST_ASSERT_TRUE(decodeFuelLevel(f, l));
  TEST_ASSERT_EQUAL_UINT8(8, l);
  f.dlc = 3;
  TEST_ASSERT_FALSE(decodeFuelLevel(f, l));
}

void test_body_470() {
  // payloads from session_2026-11-29_baseline
  Frame f;
  f.id = kIdBody;
  f.dlc = 8;
  const uint8_t idle[8] = {0x40, 0x00, 0x00, 0x46, 0x00, 0x00, 0x00, 0x1F};
  for (int i = 0; i < 8; i++) f.d[i] = idle[i];
  Body470 b;
  TEST_ASSERT_TRUE(decodeBody(f, b));
  TEST_ASSERT_FALSE(b.reverse);
  TEST_ASSERT_FALSE(b.driverDoorOpen);
  TEST_ASSERT_FALSE(b.lowBeam);
  f.d[1] = 0x01;  // 40 01 00 46: driver door open
  TEST_ASSERT_TRUE(decodeBody(f, b));
  TEST_ASSERT_TRUE(b.driverDoorOpen);
  f.d[1] = 0x00;
  f.d[0] = 0x60;  // 60 00 00 46: reverse
  TEST_ASSERT_TRUE(decodeBody(f, b));
  TEST_ASSERT_TRUE(b.reverse);
  TEST_ASSERT_FALSE(b.driverDoorOpen);
  f.d[0] = 0x40;
  f.d[2] = 0x50;  // 40 00 50 50 00 09: low beam
  f.d[3] = 0x50;
  TEST_ASSERT_TRUE(decodeBody(f, b));
  TEST_ASSERT_TRUE(b.lowBeam);
  TEST_ASSERT_FALSE(b.reverse);
  f.dlc = 2;
  TEST_ASSERT_FALSE(decodeBody(f, b));
  f.dlc = 8;
  f.id = kIdBlower;
  TEST_ASSERT_FALSE(decodeBody(f, b));
}

void test_cabin_blower() {
  Frame f;
  f.id = kIdBlower;
  f.dlc = 7;
  f.d[0] = 0x80;
  bool on = true;
  TEST_ASSERT_TRUE(decodeCabinBlower(f, on));
  TEST_ASSERT_FALSE(on);
  f.d[0] = 0x00;
  TEST_ASSERT_TRUE(decodeCabinBlower(f, on));
  TEST_ASSERT_TRUE(on);
  f.dlc = 0;
  TEST_ASSERT_FALSE(decodeCabinBlower(f, on));
}

void test_aux_heater_run() {
  // Zuheizer with the engine running (2026-11-29): byte 1 04 / 0C, byte 0 00, 0x5D3 80
  const uint8_t aux[8] = {0x00, 0x0C, 0x00, 0x40, 0x51, 0x6E, 0x00, 0x00};
  const uint8_t auxStart[8] = {0x00, 0x04, 0x00, 0x40, 0x00, 0x6E, 0x00, 0x00};
  Status3E5 s = dec(aux);
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, derivePhase(s));
  TEST_ASSERT_TRUE(isAuxHeaterRun(s, false));
  TEST_ASSERT_FALSE(isAuxHeaterRun(s, true));  // roof unit requests heating: not a Zuheizer run
  TEST_ASSERT_TRUE(isAuxHeaterRun(dec(auxStart), false));
  // panel / remote runs: control LED set, combustion bit never seen
  const uint8_t remote[][8] = {
      {0x00, 0x02, 0x00, 0x40, 0x00, 0x4C, 0x01, 0x00},  // priming
      {0x00, 0x0A, 0x0B, 0x40, 0xF1, 0x65, 0x02, 0x00},  // full load
      {0x00, 0x0B, 0x0A, 0x40, 0x44, 0x7C, 0x02, 0x00},
      {0x00, 0x0E, 0x0B, 0x40, 0xF1, 0x65, 0x02, 0x00},  // hypothetical: LED and combustion
  };
  for (const auto& r : remote) TEST_ASSERT_FALSE(isAuxHeaterRun(dec(r), false));
  // radio bits in byte 0 (Telestart layout): not a Zuheizer run
  const uint8_t radio[8] = {0x89, 0x0C, 0x00, 0x40, 0x51, 0x6E, 0x00, 0x00};
  TEST_ASSERT_FALSE(isAuxHeaterRun(dec(radio), false));
  // run-on and off: no combustion
  const uint8_t runOn[8] = {0x00, 0x08, 0x01, 0x40, 0x00, 0x7C, 0x00, 0x00};
  TEST_ASSERT_FALSE(isAuxHeaterRun(dec(runOn), false));
}

void test_derive_gear() {
  // ratios from fahrt_2026-11-29: ~138 1st, ~72 2nd, ~42.7 3rd
  TEST_ASSERT_EQUAL_UINT8(1, deriveGear(1380, 100, false));
  TEST_ASSERT_EQUAL_UINT8(1, deriveGear(1440, 100, false));   // +4 %
  TEST_ASSERT_EQUAL_UINT8(2, deriveGear(1800, 250, false));   // 72
  TEST_ASSERT_EQUAL_UINT8(2, deriveGear(1370, 200, false));   // 68.5, -4.9 %
  TEST_ASSERT_EQUAL_UINT8(3, deriveGear(1281, 300, false));   // 42.7
  TEST_ASSERT_EQUAL_UINT8(kGearNone, deriveGear(1547, 315, false));  // 49: between 2nd and 3rd
  TEST_ASSERT_EQUAL_UINT8(kGearNone, deriveGear(1600, 100, false));  // 160: above 1st
  TEST_ASSERT_EQUAL_UINT8(kGearHigher, deriveGear(1500, 500, false));  // 30
  TEST_ASSERT_EQUAL_UINT8(kGearNone, deriveGear(900, 300, false));     // 30 at idle: maybe neutral
  TEST_ASSERT_EQUAL_UINT8(kGearNone, deriveGear(1500, 1100, false));   // 13.6: below any gear
  TEST_ASSERT_EQUAL_UINT8(kGearNone, deriveGear(1800, 250, true));     // clutch pressed
  TEST_ASSERT_EQUAL_UINT8(kGearNone, deriveGear(700, 50, false));      // 5 km/h: too slow
  TEST_ASSERT_EQUAL_UINT8(1, deriveGear(760, 55, false));              // 5.5 km/h
  TEST_ASSERT_EQUAL_UINT8(kGearNone, deriveGear(0, 300, false));       // engine off
}

void test_outside() {
  Frame f;
  f.id = kIdOutside;
  f.dlc = 8;
  f.d[5] = 120;  // 120/2 - 50 = 10 degC
  int16_t t = 0;
  TEST_ASSERT_TRUE(decodeOutside(f, t));
  TEST_ASSERT_EQUAL_INT16(100, t);
  f.d[5] = 91;  // -4.5 degC
  TEST_ASSERT_TRUE(decodeOutside(f, t));
  TEST_ASSERT_EQUAL_INT16(-45, t);
}

void test_make5D3() {
  Frame f = make5D3(0x82);
  TEST_ASSERT_EQUAL_UINT32(0x5D3, f.id);
  TEST_ASSERT_EQUAL_UINT8(2, f.dlc);
  TEST_ASSERT_EQUAL_UINT8(0x82, f.d[0]);
  TEST_ASSERT_EQUAL_UINT8(0, f.d[1]);
}

void test_derive_phase_priorities() {
  Status3E5 s;
  TEST_ASSERT_EQUAL(HeaterPhase::Off, derivePhase(s));
  s.waterPump = true;
  TEST_ASSERT_EQUAL(HeaterPhase::RunOn, derivePhase(s));
  s.powerRaw = 5;
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, derivePhase(s));
  s.ventActive = true;
  TEST_ASSERT_EQUAL(HeaterPhase::Ventilating, derivePhase(s));
  s.errorCode = 1;  // battery low: reported separately, phase kept
  TEST_ASSERT_EQUAL(HeaterPhase::Ventilating, derivePhase(s));
}

void test_power_helpers() {
  TEST_ASSERT_EQUAL_UINT16(4989, heatingPowerW(241));
  TEST_ASSERT_EQUAL_UINT16(581, fuelRate_mlph(241));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_status_off);
  RUN_TEST(test_status_heating);
  RUN_TEST(test_status_runon);
  RUN_TEST(test_status_vent);
  RUN_TEST(test_status_overheat);
  RUN_TEST(test_status_rejects_short_or_wrong_id);
  RUN_TEST(test_voltage);
  RUN_TEST(test_odometer);
  RUN_TEST(test_ignition);
  RUN_TEST(test_engine_coolant);
  RUN_TEST(test_outside);
  RUN_TEST(test_engine_35b);
  RUN_TEST(test_speed);
  RUN_TEST(test_fuel_level);
  RUN_TEST(test_body_470);
  RUN_TEST(test_cabin_blower);
  RUN_TEST(test_aux_heater_run);
  RUN_TEST(test_derive_gear);
  RUN_TEST(test_make5D3);
  RUN_TEST(test_derive_phase_priorities);
  RUN_TEST(test_power_helpers);
  return UNITY_END();
}
