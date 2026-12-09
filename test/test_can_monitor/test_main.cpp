#include <unity.h>

#include "can_monitor.h"

using namespace wh;

void setUp() {}
void tearDown() {}

static Frame status(const uint8_t (&b)[8]) {
  Frame f;
  f.id = kIdStatus;
  f.dlc = 8;
  for (int i = 0; i < 8; i++) f.d[i] = b[i];
  return f;
}
static const uint8_t kHeating[8] = {0x00, 0x0A, 0x01, 0x40, 0x44, 0x65, 0x02, 0x00};
static const uint8_t kOff[8] = {0x00, 0x00, 0x00, 0x40, 0x00, 0x4C, 0x00, 0x00};

static Frame simple(uint32_t id, uint8_t d0, uint8_t d1 = 0, uint8_t d2 = 0, uint8_t d3 = 0, uint8_t d5 = 0) {
  Frame f;
  f.id = id;
  f.dlc = 8;
  f.d[0] = d0; f.d[1] = d1; f.d[2] = d2; f.d[3] = d3; f.d[5] = d5;
  return f;
}

static const uint32_t kMin = 60000;

void test_dispatch_status_and_signals() {
  CanMonitor m;
  m.onFrame(status(kHeating), 1000);
  m.tick(1000);
  const HeaterSnapshot& s = m.snapshot();
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, s.phase);
  TEST_ASSERT_FALSE(s.phaseAssumed);
  TEST_ASSERT_TRUE(s.busAwake);
  TEST_ASSERT_EQUAL_INT16(277, s.coolant_dC);
  TEST_ASSERT_EQUAL_UINT8(0x44, s.powerRaw);
  m.onFrame(simple(kIdVoltage, 164), 1000);
  m.onFrame(simple(kIdOdometer, 0, 0x7A, 0x85, 0xF4), 1000);
  m.onFrame(simple(kIdIgnition, 0x87), 1000);
  m.onFrame(simple(kIdEngine, 0, 0, 0, 149), 1000);
  m.onFrame(simple(kIdOutside, 0, 0, 0, 0, 120), 1000);
  TEST_ASSERT_EQUAL_UINT16(13200, s.voltage_mV.v);
  TEST_ASSERT_EQUAL_UINT32(296314, s.odometer_km.v);
  TEST_ASSERT_TRUE(s.ignitionOn.v);
  TEST_ASSERT_FALSE(s.engineRunning.v);
  TEST_ASSERT_EQUAL_INT16(637, s.engineCoolant_dC.v);  // 149 * 0.75 - 48 = 63.75
  TEST_ASSERT_EQUAL_INT16(100, s.outside_dC.v);
  m.onFrame(simple(kIdIgnition, 0x07), 1100);
  TEST_ASSERT_TRUE(s.ignitionOn.v);
  TEST_ASSERT_TRUE(s.engineRunning.v);
  TEST_ASSERT_EQUAL_UINT32(1100, s.ignitionOn.atMs);
  m.onFrame(simple(kIdIgnition, 0x05), 1200);
  TEST_ASSERT_FALSE(s.ignitionOn.v);
  TEST_ASSERT_FALSE(s.engineRunning.v);
  m.onFrame(simple(kIdIgnition, 0x01), 1300);
  TEST_ASSERT_FALSE(s.ignitionOn.v);
  TEST_ASSERT_EQUAL_UINT32(1300, s.engineRunning.atMs);
}

void test_drive_signals() {
  CanMonitor m;
  const HeaterSnapshot& s = m.snapshot();
  m.onFrame(simple(kIdEngine, 0, 0x2C, 0x18, 82), 500);  // DLC 8, d4 = 0: clutch pressed
  TEST_ASSERT_EQUAL_UINT16(1547, s.engineRpm.v);
  TEST_ASSERT_TRUE(s.clutchPressed.v);
  TEST_ASSERT_FALSE(s.brakePressed.v);
  TEST_ASSERT_EQUAL_INT16(135, s.engineCoolant_dC.v);
  Frame e = simple(kIdEngine, 0, 0, 0, 82);
  e.d[4] = 0x0B;
  m.onFrame(e, 600);
  TEST_ASSERT_EQUAL_UINT16(0, s.engineRpm.v);
  TEST_ASSERT_FALSE(s.clutchPressed.v);
  TEST_ASSERT_TRUE(s.brakePressed.v);
  e.dlc = 4;  // coolant only
  m.onFrame(e, 700);
  TEST_ASSERT_EQUAL_UINT32(700, s.engineCoolant_dC.atMs);
  TEST_ASSERT_EQUAL_UINT32(600, s.engineRpm.atMs);
  TEST_ASSERT_FALSE(s.speed_dKmh.seen);
  m.onFrame(simple(kIdSpeed, 0, 0xAB, 0xFF), 800);
  TEST_ASSERT_FALSE(s.speed_dKmh.seen);
  m.onFrame(simple(kIdSpeed, 0, 0x62, 0x17), 900);
  TEST_ASSERT_EQUAL_UINT16(315, s.speed_dKmh.v);
  m.onFrame(simple(kIdFuel, 0, 0, 0, 0x21), 1000);
  TEST_ASSERT_EQUAL_UINT8(33, s.fuelLevel_l.v);
}

void test_body_signals_and_gear() {
  CanMonitor m;
  const HeaterSnapshot& s = m.snapshot();
  TEST_ASSERT_FALSE(bodyView(s, 0).bodyKnown);
  TEST_ASSERT_EQUAL_UINT8(kGearUnknown, bodyView(s, 0).gear);
  m.onFrame(simple(kIdBody, 0x40, 0x01, 0x50, 0x50), 1000);
  m.onFrame(simple(kIdBlower, 0x00), 1000);
  TEST_ASSERT_TRUE(s.driverDoorOpen.v);
  TEST_ASSERT_TRUE(s.lowBeam.v);
  TEST_ASSERT_FALSE(s.reverseGear.v);
  TEST_ASSERT_TRUE(s.cabinBlowerOn.v);
  BodyView b = bodyView(s, 1000);
  TEST_ASSERT_TRUE(b.bodyKnown && b.driverDoorOpen && b.lowBeam && !b.reverseGear);
  TEST_ASSERT_FALSE(b.blowerKnown);  // 0x5E1 d0 = 00 also with the key off: needs the ignition
  m.onFrame(simple(kIdIgnition, 0x87), 1000);
  b = bodyView(s, 1000);
  TEST_ASSERT_TRUE(b.blowerKnown && b.cabinBlowerOn);
  m.onFrame(simple(kIdIgnition, 0x01), 1100);  // key off
  TEST_ASSERT_FALSE(bodyView(s, 1100).blowerKnown);
  m.onFrame(simple(kIdIgnition, 0x07), 1200);  // engine running
  // gear: 1800 rpm (0x1C20 / 4), 25.0 km/h (raw 4751), clutch released (d4 bit 3)
  Frame e = simple(kIdEngine, 0, 0x20, 0x1C, 82);
  e.d[4] = 0x08;
  m.onFrame(e, 1200);
  TEST_ASSERT_EQUAL_UINT8(kGearUnknown, bodyView(s, 1200).gear);  // no speed yet
  m.onFrame(simple(kIdSpeed, 0, 0x8F, 0x12), 1200);
  TEST_ASSERT_EQUAL_UINT16(250, s.speed_dKmh.v);
  TEST_ASSERT_EQUAL_UINT8(2, bodyView(s, 1200).gear);
  m.onFrame(simple(kIdBody, 0x60), 1250);  // reverse engaged: no forward gear
  TEST_ASSERT_EQUAL_UINT8(kGearNone, bodyView(s, 1250).gear);
  // all of it goes unknown when the bus sleeps
  b = bodyView(s, 1250 + kDriveMaxAgeMs + 1);
  TEST_ASSERT_FALSE(b.bodyKnown);
  TEST_ASSERT_FALSE(b.blowerKnown);
  TEST_ASSERT_EQUAL_UINT8(kGearUnknown, b.gear);
}

void test_aux_heater_flag() {
  static const uint8_t kAux[8] = {0x00, 0x0C, 0x00, 0x40, 0x51, 0x6E, 0x00, 0x00};
  static const uint8_t kAuxRunOn[8] = {0x00, 0x08, 0x01, 0x40, 0x00, 0x7C, 0x00, 0x00};
  CanMonitor m;
  const HeaterSnapshot& s = m.snapshot();
  m.onFrame(simple(kIdMode, 0x80), 0);  // roof unit off
  m.onFrame(status(kAux), 100);
  m.tick(100);
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, s.phase);
  TEST_ASSERT_TRUE(s.auxHeater);
  m.onFrame(status(kAuxRunOn), 200);
  m.tick(200);
  TEST_ASSERT_EQUAL(HeaterPhase::RunOn, s.phase);
  TEST_ASSERT_FALSE(s.auxHeater);
  // panel / remote heating: never a Zuheizer run
  m.onFrame(simple(kIdMode, 0x82), 300);
  m.onFrame(status(kHeating), 400);
  m.tick(400);
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, s.phase);
  TEST_ASSERT_FALSE(s.auxHeater);
  // combustion bit while the roof unit requests heating: not reported as Zuheizer either
  m.onFrame(status(kAux), 500);
  TEST_ASSERT_FALSE(s.auxHeater);
  // status lost for longer than the assumption window: phase unknown, flag cleared
  m.onFrame(simple(kIdMode, 0x80), 600);
  m.onFrame(status(kAux), 700);
  TEST_ASSERT_TRUE(s.auxHeater);
  m.tick(700 + kAssumedMaxMs + 1);
  TEST_ASSERT_FALSE(s.auxHeater);
}

void test_staleness_windows() {
  CanMonitor m;
  m.onFrame(simple(kIdVoltage, 100), 0);
  m.onFrame(simple(kIdOutside, 0, 0, 0, 0, 120), 0);
  m.onFrame(simple(kIdOdometer, 0, 1, 2, 3), 0);
  m.onFrame(simple(kIdEngine, 0, 0, 0, 100), 0);
  m.onFrame(simple(kIdIgnition, 0x87), 0);
  const HeaterSnapshot& s = m.snapshot();
  TEST_ASSERT_TRUE(s.voltage_mV.fresh(kVoltageMaxAgeMs, kVoltageMaxAgeMs));
  TEST_ASSERT_FALSE(s.voltage_mV.fresh(kVoltageMaxAgeMs + 1, kVoltageMaxAgeMs));
  TEST_ASSERT_TRUE(s.outside_dC.fresh(kOutsideMaxAgeMs, kOutsideMaxAgeMs));
  TEST_ASSERT_FALSE(s.outside_dC.fresh(kOutsideMaxAgeMs + 1, kOutsideMaxAgeMs));
  TEST_ASSERT_FALSE(s.odometer_km.fresh(kOdometerMaxAgeMs + 1, kOdometerMaxAgeMs));
  TEST_ASSERT_TRUE(s.engineCoolant_dC.fresh(kEngineMaxAgeMs, kEngineMaxAgeMs));
  TEST_ASSERT_FALSE(s.engineCoolant_dC.fresh(kEngineMaxAgeMs + 1, kEngineMaxAgeMs));
  TEST_ASSERT_FALSE(s.ignitionOn.fresh(kIgnitionMaxAgeMs + 1, kIgnitionMaxAgeMs));
  TEST_ASSERT_EQUAL_UINT32(600000, kVoltageMaxAgeMs);
  TEST_ASSERT_EQUAL_UINT32(1800000, kOutsideMaxAgeMs);
  TEST_ASSERT_EQUAL_UINT32(120000, kEngineMaxAgeMs);
}

void test_bus_awake_and_asleep() {
  CanMonitor m;
  m.onFrame(simple(kIdVoltage, 100), 1000);
  m.tick(2000);
  TEST_ASSERT_TRUE(m.snapshot().busAwake);
  m.tick(2499);
  TEST_ASSERT_TRUE(m.snapshot().busAwake);
  m.tick(2500);
  TEST_ASSERT_FALSE(m.snapshot().busAwake);
}

void test_phase_assumed_and_35min_cutoff() {
  CanMonitor m;
  m.onFrame(status(kHeating), 1000);
  m.tick(5000);  // status older than 3 s, bus asleep
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, m.snapshot().phase);
  TEST_ASSERT_TRUE(m.snapshot().phaseAssumed);
  m.tick(1000 + 35 * kMin);
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, m.snapshot().phase);
  m.tick(1000 + 35 * kMin + 1);
  TEST_ASSERT_EQUAL(HeaterPhase::Unknown, m.snapshot().phase);
  // a new status heals it
  m.onFrame(status(kHeating), 1000 + 36 * kMin);
  m.tick(1000 + 36 * kMin);
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, m.snapshot().phase);
  TEST_ASSERT_FALSE(m.snapshot().phaseAssumed);
}

void test_off_phase_is_kept_without_cutoff() {
  CanMonitor m;
  m.onFrame(status(kOff), 0);
  m.tick(10 * 60 * kMin);
  TEST_ASSERT_EQUAL(HeaterPhase::Off, m.snapshot().phase);
  TEST_ASSERT_TRUE(m.snapshot().phaseAssumed);
}

// In the car: stop, 0x3E5 reports run-on, then the bus sleeps. Nobody polls an idle heater, so the last RunOn
// frame must not be reported as "Nachlauf" for 35 minutes.
void test_run_on_ends_when_the_bus_sleeps() {
  static const uint8_t kRunOn[8] = {0x00, 0x08, 0x0A, 0x40, 0x00, 0x7C, 0x02, 0x00};
  CanMonitor m;
  m.onFrame(simple(kIdMode, 0x00), 0);
  m.onFrame(status(kRunOn), 1000);
  m.tick(1000);
  TEST_ASSERT_EQUAL(HeaterPhase::RunOn, m.snapshot().phase);
  TEST_ASSERT_FALSE(m.snapshot().phaseAssumed);
  m.tick(1000 + kStatusValidMs);  // bus just went quiet: still run-on, assumed
  TEST_ASSERT_EQUAL(HeaterPhase::RunOn, m.snapshot().phase);
  m.tick(1000 + kRunOnAssumedMs);
  TEST_ASSERT_EQUAL(HeaterPhase::RunOn, m.snapshot().phase);
  m.tick(1000 + kRunOnAssumedMs + 1);
  TEST_ASSERT_EQUAL(HeaterPhase::Off, m.snapshot().phase);
  TEST_ASSERT_TRUE(m.snapshot().phaseAssumed);
  // a new status heals it
  m.onFrame(status(kRunOn), 1000 + 10 * kMin);
  m.tick(1000 + 10 * kMin);
  TEST_ASSERT_EQUAL(HeaterPhase::RunOn, m.snapshot().phase);
}

void test_heat_command_sets_start_time() {
  CanMonitor m;
  m.noteCommandResult(CmdKind::Heat, CmdResult::OkUnconfirmed, 500);
  m.onFrame(status(kHeating), 0);  // frame older than start by design; start = command time
  m.tick(5000);
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, m.snapshot().phase);
  m.tick(500 + 35 * kMin + 1);
  TEST_ASSERT_EQUAL(HeaterPhase::Unknown, m.snapshot().phase);
  // failed command does not count
  CanMonitor m2;
  m2.noteCommandResult(CmdKind::Heat, CmdResult::NotAdopted, 100);
  m2.noteCommandResult(CmdKind::Stop, CmdResult::Ok, 100);
  m2.onFrame(status(kHeating), 0);
  m2.tick(1000);
  TEST_ASSERT_EQUAL(HeaterPhase::Heating, m2.snapshot().phase);
}

// Heating, bus silent since t=1000, panel byte 0x82 seen at t=1000.
static void armed(CanMonitor& m) {
  m.onFrame(simple(kIdMode, 0x82), 1000);
  m.onFrame(status(kHeating), 1000);
}

void test_wake_all_conditions_true() {
  CanMonitor m;
  armed(m);
  TEST_ASSERT_FALSE(m.wantWake(2500));  // bus quiet for only 1.5 s
  TEST_ASSERT_FALSE(m.wantWake(3000));  // exactly 2 s: not yet
  TEST_ASSERT_TRUE(m.wantWake(3001));
}

void test_wake_needs_running_phase() {
  CanMonitor m;
  m.onFrame(simple(kIdMode, 0x82), 1000);
  m.onFrame(status(kOff), 1000);
  TEST_ASSERT_FALSE(m.wantWake(10000));
  CanMonitor m2;
  m2.onFrame(simple(kIdMode, 0x82), 1000);
  TEST_ASSERT_FALSE(m2.wantWake(10000));  // phase unknown
  CanMonitor m3;
  armed(m3);
  TEST_ASSERT_TRUE(m3.wantWake(10000));
  m3.tick(1000 + 35 * kMin + 5);  // cut-off passed, phase unknown
  TEST_ASSERT_FALSE(m3.wantWake(1000 + 35 * kMin + 5));
}

void test_wake_needs_bus_asleep() {
  CanMonitor m;
  armed(m);
  m.onFrame(simple(kIdVoltage, 100), 9500);
  TEST_ASSERT_FALSE(m.wantWake(10000));
  TEST_ASSERT_TRUE(m.wantWake(11600));
}

void test_wake_interval() {
  CanMonitor m;
  armed(m);
  TEST_ASSERT_TRUE(m.wantWake(10000));
  m.noteWake(10000);
  TEST_ASSERT_FALSE(m.wantWake(10000 + 59999));
  TEST_ASSERT_TRUE(m.wantWake(10000 + 60000));
  TEST_ASSERT_EQUAL_INT(60000, CAN_WAKE_INTERVAL_MS);
}

void test_wake_needs_fresh_panel_byte() {
  CanMonitor m;
  m.onFrame(status(kHeating), 1000);  // never saw the panel
  TEST_ASSERT_FALSE(m.wantWake(10000));
  CanMonitor m2;
  armed(m2);
  m2.noteCommandResult(CmdKind::Heat, CmdResult::Ok, 1000 + 38 * kMin);  // keeps the assumed phase alive
  TEST_ASSERT_TRUE(m2.wantWake(1000 + 40 * kMin));
  TEST_ASSERT_FALSE(m2.wantWake(1000 + 40 * kMin + 1));
}

void test_wake_needs_panel_not_off() {
  CanMonitor m;
  m.onFrame(simple(kIdMode, 0x80), 1000);  // bit 7 only, mode off
  m.onFrame(status(kHeating), 1000);
  TEST_ASSERT_FALSE(m.wantWake(10000));
  m.onFrame(simple(kIdMode, 0x00), 1000);
  TEST_ASSERT_FALSE(m.wantWake(10000));
  m.onFrame(simple(kIdMode, 0x02), 1000);
  m.onFrame(status(kHeating), 1000);
  TEST_ASSERT_TRUE(m.wantWake(10000));
}

void test_wake_poll_switch() {
  CanMonitor m;
  armed(m);
  m.enableWakePoll = false;
  TEST_ASSERT_FALSE(m.wantWake(10000));
  m.enableWakePoll = true;
  TEST_ASSERT_TRUE(m.wantWake(10000));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_dispatch_status_and_signals);
  RUN_TEST(test_drive_signals);
  RUN_TEST(test_body_signals_and_gear);
  RUN_TEST(test_aux_heater_flag);
  RUN_TEST(test_staleness_windows);
  RUN_TEST(test_bus_awake_and_asleep);
  RUN_TEST(test_phase_assumed_and_35min_cutoff);
  RUN_TEST(test_off_phase_is_kept_without_cutoff);
  RUN_TEST(test_run_on_ends_when_the_bus_sleeps);
  RUN_TEST(test_heat_command_sets_start_time);
  RUN_TEST(test_wake_all_conditions_true);
  RUN_TEST(test_wake_needs_running_phase);
  RUN_TEST(test_wake_needs_bus_asleep);
  RUN_TEST(test_wake_interval);
  RUN_TEST(test_wake_needs_fresh_panel_byte);
  RUN_TEST(test_wake_needs_panel_not_off);
  RUN_TEST(test_wake_poll_switch);
  return UNITY_END();
}
