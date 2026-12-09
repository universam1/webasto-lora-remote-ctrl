#include <unity.h>
#include <string.h>
#include "mqtt_codec.h"

using namespace mqttc;

void setUp() {}
void tearDown() {}

static wh::SystemSnapshot full() {
  wh::SystemSnapshot s;
  s.nowMs = 100000;
  s.heater.phase = wh::HeaterPhase::Heating;
  s.heater.busAwake = true;
  s.heater.statusAtMs = 99000;
  s.heater.powerRaw = 232;
  s.heater.fuelUsedMl = 123;
  s.heater.coolant_dC = 712;
  s.heater.outside_dC.set(85, 99000);
  s.heater.starter_mV.set(12800, 99000);
  s.heater.odometer_km.set(296314, 99000);
  s.heater.ignitionOn.set(false, 99000);
  s.interiorValid = true;
  s.interior_dC = 143;
  s.climateStatus = wh::ClimateStatus::HeaterRunning;
  s.climateActive = true;
  s.climateTargetC = 20;
  s.climateDurationMin = 120;
  s.climateRemainingMin = 97;
  return s;
}

void test_state_json_full() {
  char b[400];
  size_t n = buildStateJson(full(), b, sizeof b);
  TEST_ASSERT_TRUE(n > 0);
  TEST_ASSERT_EQUAL_STRING(
      "{\"phase\":\"heating\",\"power_w\":4802,\"fuel_ml\":123,\"fuel_lph\":0.56,\"coolant\":71.2,"
      "\"aux_heater\":false,\"outside\":8.5,\"interior\":14.3,\"starter_battery\":12.80,\"odometer\":296314,\"error\":\"none\","
      "\"bus_awake\":true,\"ign\":false,\"climate\":\"heater_running\",\"climate_active\":true,"
      "\"target\":20,\"duration\":120,\"remaining\":97,\"assumed\":false}",
      b);
}

void test_state_json_solar() {
  wh::SystemSnapshot s = full();
  wvic::Solar v;
  v.state = 4;
  v.board_mV = 13880;
  v.currentValid = true;
  v.current_dA = -14;
  v.pvValid = true;
  v.pv_W = 19;
  v.yieldValid = true;
  v.yield_Wh = 30;
  s.solar.set(v, s.nowMs - 1000);
  char b[600];
  TEST_ASSERT_TRUE(buildStateJson(s, b, sizeof b) > 0);
  TEST_ASSERT_NOT_NULL(strstr(b, "\"board_battery\":13.88"));  // the voltage is the board battery, not a solar field
  TEST_ASSERT_NULL(strstr(b, "solar_batt"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"solar_current\":-1.4,\"solar_power_w\":19,\"solar_yield\":0.03,"
                                 "\"solar_state\":\"absorption\",\"solar_error\":0,"));
  v.currentValid = v.pvValid = v.yieldValid = false;
  v.state = 99;
  s.solar.set(v, s.nowMs - 1000);
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NOT_NULL(strstr(b, "\"board_battery\":13.88"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"solar_error\":0,"));
  TEST_ASSERT_NULL(strstr(b, "solar_current"));
  TEST_ASSERT_NULL(strstr(b, "solar_state"));
  v.pvValid = true;
  s.solar.set(v, s.nowMs - wh::kSolarMaxAgeMs - 1);  // older than the OLED limit: MQTT keeps the last record
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NOT_NULL(strstr(b, "solar_power_w"));
  TEST_ASSERT_NOT_NULL(strstr(b, "board_battery"));
  s.solar.set(v, s.nowMs - wh::kSolarMqttMaxAgeMs - 1);  // older than expire_after: all solar fields and the board battery omitted
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NULL(strstr(b, "solar_"));
  TEST_ASSERT_NULL(strstr(b, "board_battery"));
  buildStateJson(full(), b, sizeof b);
  TEST_ASSERT_NULL(strstr(b, "solar_"));  // no record at all
}

void test_state_json_worst_case_fits_the_net_task_buffer() {
  wh::SystemSnapshot s = full();
  const uint32_t t = s.nowMs - 100;
  s.heater.engineRunning.set(true, t);
  s.heater.engineCoolant_dC.set(-123, t);
  s.heater.engineRpm.set(6543, t);
  s.heater.speed_dKmh.set(1234, t);
  s.heater.clutchPressed.set(true, t);
  s.heater.brakePressed.set(true, t);
  s.heater.fuelLevel_l.set(55, t);
  s.heater.reverseGear.set(true, t);
  s.heater.driverDoorOpen.set(true, t);
  s.heater.lowBeam.set(true, t);
  s.heater.cabinBlowerOn.set(true, t);
  s.heater.errorCode = 6;
  wvic::Solar v;
  v.state = 245;
  v.error = 255;
  v.board_mV = 13880;
  v.currentValid = v.pvValid = v.yieldValid = true;
  v.current_dA = -1234;
  v.pv_W = 65535;
  v.yield_Wh = 655350;
  s.solar.set(v, t);
  char b[1024];
  const size_t n = buildStateJson(s, b, sizeof b);
  TEST_ASSERT_TRUE(n > 0);
  TEST_ASSERT_TRUE_MESSAGE(n < 700, "state JSON must stay well under kStateBuf (768)");
}

void test_state_json_unknowns_omitted() {
  wh::SystemSnapshot s;
  char b[400];
  size_t n = buildStateJson(s, b, sizeof b);
  TEST_ASSERT_TRUE(n > 0);
  TEST_ASSERT_NULL(strstr(b, "phase"));
  TEST_ASSERT_NULL(strstr(b, "power_w"));
  TEST_ASSERT_NULL(strstr(b, "coolant"));
  TEST_ASSERT_NULL(strstr(b, "interior"));
  TEST_ASSERT_NULL(strstr(b, "voltage"));
  TEST_ASSERT_NULL(strstr(b, "odometer"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"bus_awake\":false"));
}

void test_state_json_batteries() {
  wh::SystemSnapshot s = full();
  char b[600];
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NOT_NULL(strstr(b, "\"starter_battery\":12.80"));  // CAN 0x571
  TEST_ASSERT_NULL(strstr(b, "board_battery"));  // no Victron record, no W-BUS value
  TEST_ASSERT_NULL(strstr(b, "\"battery\""));  // the receiver has no cell of its own
  s.heater.board_mV.set(13100, s.nowMs - 100);  // W-BUS build: the heater supply
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NOT_NULL(strstr(b, "\"board_battery\":13.10"));
  wvic::Solar v;
  v.board_mV = 13880;
  s.solar.set(v, s.nowMs - 100);  // the Victron record wins
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NOT_NULL(strstr(b, "\"board_battery\":13.88"));
  TEST_ASSERT_NULL(strstr(b, "solar_batt"));
}

void test_state_json_stale_and_negative() {
  wh::SystemSnapshot s = full();
  s.nowMs = 99000 + kFreshMs + 1;
  s.heater.coolant_dC = -35;
  char b[400];
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NULL(strstr(b, "voltage"));
  TEST_ASSERT_NULL(strstr(b, "outside"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"coolant\":-3.5"));
  TEST_ASSERT_NOT_NULL(strstr(b, "odometer"));
}

void test_state_json_vehicle() {
  wh::SystemSnapshot s = full();
  s.heater.ignitionOn.set(true, 99000);
  s.heater.engineRunning.set(true, 99000);
  s.heater.engineCoolant_dC.set(592, 99000);
  s.heater.engineRpm.set(1547, 99900);
  s.heater.speed_dKmh.set(315, 99900);
  s.heater.clutchPressed.set(false, 99900);
  s.heater.brakePressed.set(true, 99900);
  s.heater.fuelLevel_l.set(33, 99000);
  s.heater.outside_dC.set(-125, 99000);
  s.interior_dC = -105;
  s.heater.coolant_dC = -105;
  s.heater.odometer_km.set(999999, 99000);
  s.climateRemainingMin = 480;
  s.climateDurationMin = 480;
  char b[600];
  size_t n = buildStateJson(s, b, sizeof b);
  TEST_ASSERT_TRUE(n > 0);
  TEST_ASSERT_TRUE_MESSAGE(n < 512, "state JSON must fit kStateBuf (net_task.cpp)");
  TEST_ASSERT_NOT_NULL(strstr(b, "\"ign\":true,\"engine_running\":true,\"engine_coolant\":59.2,\"rpm\":1547,"
                                 "\"speed\":31.5,\"clutch\":false,\"brake\":true,\"fuel_l\":33,"));
  // drive signals go stale after kDriveFreshMs, the rest stays
  s.nowMs = 99900 + kDriveFreshMs + 1;
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NULL(strstr(b, "rpm"));
  TEST_ASSERT_NULL(strstr(b, "speed"));
  TEST_ASSERT_NULL(strstr(b, "clutch"));
  TEST_ASSERT_NULL(strstr(b, "brake"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"engine_running\":true"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"fuel_l\":33"));
  // parked longer than kFreshMs: fuel level stays (like the odometer), engine state goes
  s.nowMs = 99000 + kFreshMs + 1;
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NULL(strstr(b, "engine_running"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"fuel_l\":33"));
}

void test_state_json_body_gear_aux() {
  wh::SystemSnapshot s = full();
  s.heater.auxHeater = true;
  s.heater.ignitionOn.set(true, 99900);
  s.heater.engineRunning.set(true, 99900);
  s.heater.engineCoolant_dC.set(592, 99900);
  s.heater.engineRpm.set(1800, 99900);
  s.heater.speed_dKmh.set(250, 99900);
  s.heater.clutchPressed.set(false, 99900);
  s.heater.brakePressed.set(true, 99900);
  s.heater.fuelLevel_l.set(33, 99000);
  s.heater.driverDoorOpen.set(true, 99900);
  s.heater.lowBeam.set(true, 99900);
  s.heater.reverseGear.set(false, 99900);
  s.heater.cabinBlowerOn.set(true, 99900);
  s.heater.outside_dC.set(-125, 99000);
  s.interior_dC = -105;
  s.heater.coolant_dC = -105;
  s.heater.odometer_km.set(999999, 99000);
  s.heater.phaseAssumed = true;
  s.climateRemainingMin = 480;
  s.climateDurationMin = 480;
  s.climateStatus = wh::ClimateStatus::SensorFault;
  char b[700];
  size_t n = buildStateJson(s, b, sizeof b);
  TEST_ASSERT_TRUE(n > 0);
  TEST_ASSERT_TRUE_MESSAGE(n < 512, "state JSON must fit kStateBuf (net_task.cpp)");
  TEST_ASSERT_NOT_NULL(strstr(b, "\"phase\":\"heating\""));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"aux_heater\":true"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"door_driver\":true,\"low_beam\":true,\"reverse\":false,\"blower\":true,\"gear\":\"2\""));
  // key off: the blower bit means nothing, the rest stays
  s.heater.ignitionOn.set(false, 99900);
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NULL(strstr(b, "blower"));
  TEST_ASSERT_NOT_NULL(strstr(b, "\"door_driver\":true"));
  // bus asleep: door, lights, reverse and gear go unknown
  s.nowMs = 99900 + kDriveFreshMs + 1;
  buildStateJson(s, b, sizeof b);
  TEST_ASSERT_NULL(strstr(b, "door_driver"));
  TEST_ASSERT_NULL(strstr(b, "low_beam"));
  TEST_ASSERT_NULL(strstr(b, "reverse"));
  TEST_ASSERT_NULL(strstr(b, "gear"));
}

void test_gear_name() {
  TEST_ASSERT_EQUAL_STRING("none", gearName(wh::kGearNone));
  TEST_ASSERT_EQUAL_STRING("1", gearName(1));
  TEST_ASSERT_EQUAL_STRING("3", gearName(3));
  TEST_ASSERT_EQUAL_STRING("higher", gearName(wh::kGearHigher));
  TEST_ASSERT_NULL(gearName(wh::kGearUnknown));
}

void test_state_json_overflow() {
  char b[40];
  TEST_ASSERT_EQUAL(0, buildStateJson(full(), b, sizeof b));
}

void test_current_temp() {
  wh::SystemSnapshot s = full();
  TEST_ASSERT_EQUAL(143, currentTempDC(s));
  s.interiorValid = false;
  TEST_ASSERT_EQUAL(712, currentTempDC(s));
  s.heater.coolant_dC = wh::kUnknownDC;
  TEST_ASSERT_EQUAL(wh::kUnknownDC, currentTempDC(s));
}

void test_last_cmd_json() {
  char b[80];
  buildLastCmdJson(rt::Source::Mqtt, (uint8_t)wh::CmdResult::NotAdopted, 7, b, sizeof b);
  TEST_ASSERT_EQUAL_STRING("{\"src\":\"mqtt\",\"result\":\"not_adopted\",\"tag\":7}", b);
}

static CommandMapper::Defaults defs(bool active = false) {
  CommandMapper::Defaults d;
  d.targetC = 18;
  d.durationMin = 90;
  d.climateActive = active;
  return d;
}

void test_mode_and_query() {
  CommandMapper m;
  rt::Command c;
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Command, (int)m.map(CmdTopic::Mode, "off", defs(), 1, c));
  TEST_ASSERT_EQUAL((int)rt::CmdType::Stop, (int)c.type);
  TEST_ASSERT_EQUAL((int)rt::Source::Mqtt, (int)c.src);
  TEST_ASSERT_EQUAL(1, c.tag);
  m.map(CmdTopic::Mode, "HEAT", defs(), 2, c);
  TEST_ASSERT_EQUAL((int)rt::CmdType::Heat, (int)c.type);
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Ignored, (int)m.map(CmdTopic::Mode, "cool", defs(), 3, c));
  m.map(CmdTopic::Query, "PRESS", defs(), 4, c);
  TEST_ASSERT_EQUAL((int)rt::CmdType::Query, (int)c.type);
}

void test_minutes() {
  CommandMapper m;
  rt::Command c;
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Command, (int)m.map(CmdTopic::Minutes, "120", defs(), 1, c));
  TEST_ASSERT_EQUAL((int)rt::CmdType::Heat, (int)c.type);
  TEST_ASSERT_EQUAL(120, c.minutes);
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Ignored, (int)m.map(CmdTopic::Minutes, "5", defs(), 1, c));
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Ignored, (int)m.map(CmdTopic::Minutes, "abc", defs(), 1, c));
}

void test_target_rounds_and_uses_default_duration() {
  CommandMapper m;
  rt::Command c;
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Command, (int)m.map(CmdTopic::ClimateTarget, "19.6", defs(), 5, c));
  TEST_ASSERT_EQUAL((int)rt::CmdType::ClimateSet, (int)c.type);
  TEST_ASSERT_EQUAL(20, c.targetC);
  TEST_ASSERT_EQUAL(90, c.minutes);
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Ignored, (int)m.map(CmdTopic::ClimateTarget, "25", defs(), 5, c));
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Ignored, (int)m.map(CmdTopic::ClimateTarget, "9.4", defs(), 5, c));
}

void test_duration_inactive_is_remembered() {
  CommandMapper m;
  rt::Command c;
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Remembered, (int)m.map(CmdTopic::ClimateDuration, "60.0", defs(false), 1, c));
  TEST_ASSERT_EQUAL(60, m.effectiveDuration(defs()));
  m.map(CmdTopic::ClimateTarget, "21", defs(), 2, c);
  TEST_ASSERT_EQUAL(60, c.minutes);
  TEST_ASSERT_EQUAL(21, c.targetC);
}

void test_duration_active_sends_climate_set() {
  CommandMapper m;
  rt::Command c;
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Command, (int)m.map(CmdTopic::ClimateDuration, "240", defs(true), 1, c));
  TEST_ASSERT_EQUAL((int)rt::CmdType::ClimateSet, (int)c.type);
  TEST_ASSERT_EQUAL(240, c.minutes);
  TEST_ASSERT_EQUAL(18, c.targetC);
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Ignored, (int)m.map(CmdTopic::ClimateDuration, "500", defs(true), 1, c));
}

void test_enable() {
  CommandMapper m;
  rt::Command c;
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Command, (int)m.map(CmdTopic::ClimateEnable, "ON", defs(), 1, c));
  TEST_ASSERT_EQUAL((int)rt::CmdType::ClimateSet, (int)c.type);
  TEST_ASSERT_EQUAL(18, c.targetC);
  TEST_ASSERT_EQUAL(90, c.minutes);
  m.map(CmdTopic::ClimateEnable, "OFF", defs(), 2, c);
  TEST_ASSERT_EQUAL((int)rt::CmdType::ClimateOff, (int)c.type);
  TEST_ASSERT_EQUAL((int)CommandMapper::Out::Ignored, (int)m.map(CmdTopic::ClimateEnable, "maybe", defs(), 3, c));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_state_json_full);
  RUN_TEST(test_state_json_solar);
  RUN_TEST(test_state_json_worst_case_fits_the_net_task_buffer);
  RUN_TEST(test_state_json_unknowns_omitted);
  RUN_TEST(test_state_json_stale_and_negative);
  RUN_TEST(test_state_json_batteries);
  RUN_TEST(test_state_json_vehicle);
  RUN_TEST(test_state_json_body_gear_aux);
  RUN_TEST(test_gear_name);
  RUN_TEST(test_state_json_overflow);
  RUN_TEST(test_current_temp);
  RUN_TEST(test_last_cmd_json);
  RUN_TEST(test_mode_and_query);
  RUN_TEST(test_minutes);
  RUN_TEST(test_target_rounds_and_uses_default_duration);
  RUN_TEST(test_duration_inactive_is_remembered);
  RUN_TEST(test_duration_active_sends_climate_set);
  RUN_TEST(test_enable);
  return UNITY_END();
}
