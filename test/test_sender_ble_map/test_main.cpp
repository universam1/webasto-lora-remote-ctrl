#include <unity.h>
#include <string.h>
#include "../../lib/webasto_core/sender_ble_map.h"

void setUp() {}
void tearDown() {}

static rt::Command cmd(rt::CmdType t, uint8_t target = 0, uint16_t min = 0) {
  rt::Command c;
  memset(&c, 0, sizeof(c));
  c.src = rt::Source::Ble;
  c.type = t;
  c.targetC = target;
  c.minutes = min;
  c.tag = 5;
  return c;
}

void test_command_mapping() {
  proto::CommandPayload p;
  TEST_ASSERT_TRUE(wh::bleCommandToPayload(cmd(rt::CmdType::Heat), 45, p));
  TEST_ASSERT_TRUE(p.kind == proto::CommandKind::Start);
  TEST_ASSERT_EQUAL_UINT16(45, p.minutes);
  TEST_ASSERT_TRUE(wh::bleCommandToPayload(cmd(rt::CmdType::Stop), 45, p));
  TEST_ASSERT_TRUE(p.kind == proto::CommandKind::Stop);
  TEST_ASSERT_EQUAL_UINT16(0, p.minutes);
  TEST_ASSERT_TRUE(wh::bleCommandToPayload(cmd(rt::CmdType::Query), 45, p));
  TEST_ASSERT_TRUE(p.kind == proto::CommandKind::QueryStatus);
  TEST_ASSERT_TRUE(wh::bleCommandToPayload(cmd(rt::CmdType::ClimateOff), 45, p));
  TEST_ASSERT_TRUE(p.kind == proto::CommandKind::ClimateOff);
  TEST_ASSERT_TRUE(wh::bleCommandToPayload(cmd(rt::CmdType::ClimateSet, 21, 90), 45, p));
  TEST_ASSERT_TRUE(p.kind == proto::CommandKind::ClimateSet);
  TEST_ASSERT_EQUAL_UINT8(21, p.targetC);
  TEST_ASSERT_EQUAL_UINT16(90, p.minutes);
}

void test_command_rejects() {
  proto::CommandPayload p;
  TEST_ASSERT_FALSE(wh::bleCommandToPayload(cmd(rt::CmdType::ClimateSet, 9, 90), 45, p));
  TEST_ASSERT_FALSE(wh::bleCommandToPayload(cmd(rt::CmdType::ClimateSet, 25, 90), 45, p));
  TEST_ASSERT_FALSE(wh::bleCommandToPayload(cmd(rt::CmdType::ClimateSet, 20, 9), 45, p));
  TEST_ASSERT_FALSE(wh::bleCommandToPayload(cmd(rt::CmdType::ClimateSet, 20, 481), 45, p));
  rt::Command bad = cmd(rt::CmdType::Heat);
  bad.type = (rt::CmdType)99;
  TEST_ASSERT_FALSE(wh::bleCommandToPayload(bad, 45, p));
}

void test_tx_power_not_a_lora_command() {
  const uint8_t b[] = {6, 4, 20};
  rt::Command c;
  proto::CommandPayload p;
  TEST_ASSERT_TRUE(decodeBleCommand(b, sizeof(b), c));
  TEST_ASSERT_TRUE(c.type == rt::CmdType::TxPower);
  TEST_ASSERT_FALSE(wh::bleCommandToPayload(c, 30, p));  // the sender handles it locally
  TEST_ASSERT_TRUE(wh::bleCommandToPayload(cmd(rt::CmdType::Query), 30, p));  // others unchanged
}

void test_status_34_byte_tolerance() {
  uint8_t out[ble::kStatusLen];
  wh::buildSenderBleStatus(true, wh::DecodedStatus(), 0, 30000, 0, 0, 17, false, out);
  wh::DecodedStatus d;
  wh::BleExtra x;
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, 34, d, x));  // old 34-byte layout: unknown
  TEST_ASSERT_EQUAL_UINT8(0, x.txDbm);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, 35, d, x));
  TEST_ASSERT_EQUAL_UINT8(17, x.txDbm);
  TEST_ASSERT_FALSE(wh::unpackBleStatus(out, 33, d, x));
  // round trip of valid values, invalid bytes read back as unknown (0)
  const uint8_t vals[] = {2, 10, 20, 0, 1, 21, 255};
  for (uint8_t v : vals) {
    wh::BleExtra in;
    in.txDbm = v;
    wh::packBleStatus(wh::DecodedStatus(), in, out);
    TEST_ASSERT_EQUAL_UINT8(v, out[34]);
    TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
    TEST_ASSERT_EQUAL_UINT8(wh::validTxDbm(v) ? v : 0, x.txDbm);
  }
}

void test_status_vehicle_block() {
  uint8_t out[ble::kStatusLen];
  wh::DecodedStatus d;
  wh::BleExtra x;
  // sender: no vehicle data over LoRa -> everything unknown, not 0
  wh::buildSenderBleStatus(true, wh::DecodedStatus(), 0, 30000, 0, 0, 17, false, out);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_EQUAL_UINT16(ble::kRpmUnknown, x.rpm);
  TEST_ASSERT_EQUAL_UINT16(ble::kSpeedUnknown, x.speed_dKmh);
  TEST_ASSERT_EQUAL_UINT8(ble::kFuelUnknown, x.fuelLevel_l);
  TEST_ASSERT_FALSE(x.engineRunningKnown);
  TEST_ASSERT_FALSE(x.pedalsKnown);
  TEST_ASSERT_EQUAL_UINT8(0, out[ble::S_VEHICLE]);
  // round trip
  wh::BleExtra in;
  in.txDbm = 14;
  in.rpm = 1547;
  in.speed_dKmh = 315;
  in.fuelLevel_l = 33;
  in.engineRunningKnown = true;
  in.engineRunning = true;
  in.pedalsKnown = true;
  in.clutchPressed = false;
  in.brakePressed = true;
  wh::packBleStatus(wh::DecodedStatus(), in, out);
  TEST_ASSERT_EQUAL_HEX8(0x35, out[ble::S_VEHICLE]);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_EQUAL_UINT16(1547, x.rpm);
  TEST_ASSERT_EQUAL_UINT16(315, x.speed_dKmh);
  TEST_ASSERT_EQUAL_UINT8(33, x.fuelLevel_l);
  TEST_ASSERT_TRUE(x.engineRunningKnown && x.engineRunning);
  TEST_ASSERT_TRUE(x.pedalsKnown && !x.clutchPressed && x.brakePressed);
  // 35-byte status of older firmware: TX power kept, vehicle block unknown
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, ble::kStatusLenTx, d, x));
  TEST_ASSERT_EQUAL_UINT8(14, x.txDbm);
  TEST_ASSERT_EQUAL_UINT16(ble::kRpmUnknown, x.rpm);
  TEST_ASSERT_EQUAL_UINT8(ble::kFuelUnknown, x.fuelLevel_l);
  TEST_ASSERT_FALSE(x.engineRunningKnown);
  TEST_ASSERT_FALSE(x.pedalsKnown);
}

void test_status_body_block() {
  uint8_t out[ble::kStatusLen];
  wh::DecodedStatus d;
  wh::BleExtra x;
  // sender: body block unknown, gear unknown; the Zuheizer bit comes over LoRa (errClimate b6)
  wh::SystemSnapshot snap;
  snap.heater.phase = wh::HeaterPhase::Heating;
  snap.heater.auxHeater = true;
  proto::StatusPayload p;
  wh::packLoraStatus(snap, 1, 0, p);
  TEST_ASSERT_EQUAL_HEX8(0x40, p.errClimate & 0x40);
  const wh::DecodedStatus lora = wh::unpackLoraStatus(p);
  TEST_ASSERT_TRUE(lora.auxHeater);
  wh::buildSenderBleStatus(true, lora, 0, 30000, 0, 0, 10, false, out);
  TEST_ASSERT_EQUAL_HEX8(0x10, out[ble::S_BODY]);
  TEST_ASSERT_EQUAL_HEX8(0xFF, out[ble::S_GEAR]);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_TRUE(d.auxHeater);
  TEST_ASSERT_FALSE(x.bodyKnown);
  TEST_ASSERT_FALSE(x.blowerKnown);
  TEST_ASSERT_EQUAL_UINT8(ble::kGearUnknownByte, x.gear);
  snap.heater.auxHeater = false;
  wh::packLoraStatus(snap, 1, 0, p);
  TEST_ASSERT_FALSE(wh::unpackLoraStatus(p).auxHeater);
  // round trip
  wh::DecodedStatus din;
  din.auxHeater = true;
  wh::BleExtra in;
  in.txDbm = 10;
  in.bodyKnown = true;
  in.driverDoorOpen = true;
  in.lowBeam = false;
  in.reverseGear = true;
  in.blowerKnown = true;
  in.cabinBlowerOn = true;
  in.gear = 3;
  wh::packBleStatus(din, in, out);
  TEST_ASSERT_EQUAL_HEX8(0x7D, out[ble::S_BODY]);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_TRUE(x.bodyKnown && x.driverDoorOpen && !x.lowBeam && x.reverseGear);
  TEST_ASSERT_TRUE(x.blowerKnown && x.cabinBlowerOn);
  TEST_ASSERT_TRUE(d.auxHeater);
  TEST_ASSERT_EQUAL_UINT8(3, x.gear);
  // 41-byte status of the previous firmware: vehicle block kept, body block unknown
  in.rpm = 1281;
  wh::packBleStatus(din, in, out);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, ble::kStatusLenVehicle, d, x));
  TEST_ASSERT_EQUAL_UINT16(1281, x.rpm);
  TEST_ASSERT_FALSE(x.bodyKnown);
  TEST_ASSERT_FALSE(x.blowerKnown);
  TEST_ASSERT_FALSE(d.auxHeater);
  TEST_ASSERT_EQUAL_UINT8(ble::kGearUnknownByte, x.gear);
}

void test_decode_to_payload_chain() {
  const uint8_t b[] = {3, 7, 20, 120, 0};
  rt::Command c;
  proto::CommandPayload p;
  TEST_ASSERT_TRUE(decodeBleCommand(b, sizeof(b), c));
  TEST_ASSERT_TRUE(wh::bleCommandToPayload(c, 30, p));
  TEST_ASSERT_TRUE(p.kind == proto::CommandKind::ClimateSet);
  TEST_ASSERT_EQUAL_UINT8(7, c.tag);
}

void test_status_solar_block() {
  uint8_t out[ble::kStatusLen];
  wh::DecodedStatus d;
  wh::BleExtra x;
  // sender and receiver without a Victron record: the block is unknown
  wh::buildSenderBleStatus(true, wh::DecodedStatus(), 0, 30000, 0, 0, 10, false, out);
  TEST_ASSERT_EQUAL_UINT(53, sizeof(out));
  TEST_ASSERT_EQUAL_HEX8(0, out[ble::S_SOLAR_BATT_MV]);
  TEST_ASSERT_EQUAL_HEX8(0, out[ble::S_SOLAR_BATT_MV + 1]);
  TEST_ASSERT_EQUAL_HEX8(0xFF, out[ble::S_SOLAR_PV_W]);
  TEST_ASSERT_EQUAL_HEX8(0xFF, out[ble::S_SOLAR_PV_W + 1]);
  TEST_ASSERT_EQUAL_HEX8(0xFF, out[ble::S_SOLAR_YIELD_WH]);
  TEST_ASSERT_EQUAL_HEX8(0xFF, out[ble::S_SOLAR_YIELD_WH + 1]);
  TEST_ASSERT_EQUAL_HEX8(0x00, out[ble::S_SOLAR_CURRENT_DA]);
  TEST_ASSERT_EQUAL_HEX8(0x80, out[ble::S_SOLAR_CURRENT_DA + 1]);  // INT16_MIN
  TEST_ASSERT_EQUAL_HEX8(0xFF, out[ble::S_SOLAR_STATE]);
  TEST_ASSERT_EQUAL_HEX8(0xFF, out[ble::S_SOLAR_ERROR]);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_EQUAL_UINT16(0, x.solarBatt_mV);
  TEST_ASSERT_EQUAL_UINT16(ble::kSolarPvUnknown, x.solarPv_W);
  // receiver with a record
  wh::BleExtra in;
  in.solarBatt_mV = 13520;
  in.solarPv_W = 87;
  in.solarYield_Wh = 412;
  in.solarCurrent_dA = -35;
  in.solarState = 5;
  in.solarError = 0;
  wh::packBleStatus(wh::DecodedStatus(), in, out);
  TEST_ASSERT_EQUAL_HEX8(0xD0, out[ble::S_SOLAR_BATT_MV]);  // 13520 = 0x34D0
  TEST_ASSERT_EQUAL_HEX8(0x34, out[ble::S_SOLAR_BATT_MV + 1]);
  TEST_ASSERT_EQUAL_HEX8(0xDD, out[ble::S_SOLAR_CURRENT_DA]);  // -35 = 0xFFDD
  TEST_ASSERT_EQUAL_HEX8(0xFF, out[ble::S_SOLAR_CURRENT_DA + 1]);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_EQUAL_UINT16(13520, x.solarBatt_mV);
  TEST_ASSERT_EQUAL_UINT16(87, x.solarPv_W);
  TEST_ASSERT_EQUAL_UINT16(412, x.solarYield_Wh);
  TEST_ASSERT_EQUAL_INT16(-35, x.solarCurrent_dA);
  TEST_ASSERT_EQUAL_UINT8(5, x.solarState);
  TEST_ASSERT_EQUAL_UINT8(0, x.solarError);
  // 43 byte status of older firmware: solar block unknown, body block still read
  wh::BleExtra body;
  body.bodyKnown = true;
  body.lowBeam = true;
  body.gear = 2;
  wh::packBleStatus(wh::DecodedStatus(), body, out);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, ble::kStatusLenBody, d, x));
  TEST_ASSERT_TRUE(x.bodyKnown && x.lowBeam);
  TEST_ASSERT_EQUAL_UINT8(2, x.gear);
  TEST_ASSERT_EQUAL_UINT16(0, x.solarBatt_mV);
  TEST_ASSERT_EQUAL_UINT16(ble::kSolarPvUnknown, x.solarPv_W);
  TEST_ASSERT_EQUAL_INT16(ble::kSolarCurrentUnknown, x.solarCurrent_dA);
  // 41 byte status: no body block
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, ble::kStatusLenVehicle, d, x));
  TEST_ASSERT_FALSE(x.bodyKnown);
}

void test_result_mapping() {
  TEST_ASSERT_TRUE(wh::cmdResultFromStatusError(0) == wh::CmdResult::Ok);
  TEST_ASSERT_TRUE(wh::cmdResultFromStatusError(3) == wh::CmdResult::Ok);  // heater error code, command still ok
  TEST_ASSERT_TRUE(wh::cmdResultFromStatusError(wh::kErrNotAdopted) == wh::CmdResult::NotAdopted);
  TEST_ASSERT_TRUE(wh::cmdResultFromStatusError(wh::kErrUnsupported) == wh::CmdResult::Unsupported);
  TEST_ASSERT_TRUE(wh::cmdResultFromStatusError(wh::kErrNoBus) == wh::CmdResult::NoBus);
  TEST_ASSERT_TRUE(wh::cmdResultIsOk(wh::CmdResult::OkUnconfirmed));
  TEST_ASSERT_FALSE(wh::cmdResultIsOk(wh::CmdResult::Busy));

  rt::CmdEvent ev = wh::makeBleJobEvent(9, ble::STAGE_FAILED, (uint8_t)wh::CmdResult::Busy);
  uint8_t out[4];
  TEST_ASSERT_EQUAL(4, encodeBleResult(ev, out));
  TEST_ASSERT_EQUAL_UINT8(9, out[0]);
  TEST_ASSERT_EQUAL_UINT8(4, out[1]);
  TEST_ASSERT_EQUAL_UINT8(5, out[2]);
}

// TX power Auto travels in S_BODY b7 (body block); the level stays in S_TX_DBM. Other body bits are untouched.
void test_status_tx_auto_bit() {
  uint8_t out[ble::kStatusLen];
  wh::buildSenderBleStatus(true, wh::DecodedStatus(), 0, 30000, 0, 0, 15, true, out);
  TEST_ASSERT_EQUAL_UINT8(0x80, out[ble::S_BODY]);
  TEST_ASSERT_EQUAL_UINT8(15, out[ble::S_TX_DBM]);
  wh::DecodedStatus d;
  wh::BleExtra x;
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_TRUE(x.txAuto);
  TEST_ASSERT_EQUAL_UINT8(15, x.txDbm);
  TEST_ASSERT_FALSE(x.bodyKnown);  // b7 does not imply the other body flags
  wh::buildSenderBleStatus(true, wh::DecodedStatus(), 0, 30000, 0, 0, 15, false, out);
  TEST_ASSERT_EQUAL_UINT8(0, out[ble::S_BODY]);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_FALSE(x.txAuto);
  // shorter (41-byte) status of older firmware: no body block, Auto unknown = off
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, ble::kStatusLenVehicle, d, x));
  TEST_ASSERT_FALSE(x.txAuto);
}

void test_status_none_received() {
  uint8_t out[ble::kStatusLen];
  wh::buildSenderBleStatus(false, wh::DecodedStatus(), 0, 30000, 0, 0, 10, false, out);
  wh::DecodedStatus d;
  wh::BleExtra x;
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_TRUE(x.stale);
  TEST_ASSERT_EQUAL_UINT8(10, x.txDbm);
  TEST_ASSERT_EQUAL_UINT8(255, x.linkAgeS);
  TEST_ASSERT_TRUE(d.phase == wh::HeaterPhase::Unknown);
  TEST_ASSERT_EQUAL_INT16(wh::kUnknownDC, d.interior_dC);
  TEST_ASSERT_EQUAL_INT16(wh::kUnknownDC, d.outside_dC);
  TEST_ASSERT_EQUAL_INT16(wh::kUnknownDC, d.coolant_dC);
  TEST_ASSERT_EQUAL_INT16(wh::kUnknownDC, x.engineCoolant_dC);
  TEST_ASSERT_EQUAL_UINT16(0, d.voltage_mV);
  TEST_ASSERT_EQUAL_UINT32(0xFFFFFFFFu, d.odometer_km);
}

void test_status_fresh_and_stale() {
  wh::DecodedStatus s;
  s.phase = wh::HeaterPhase::Heating;
  s.busAwake = true;
  s.transportHealthy = true;
  s.powerW = 1800;
  s.interior_dC = 215;
  s.rssi = -90;
  s.snr = 7;
  s.climateActive = true;
  s.climateTargetC = 21;
  uint8_t out[ble::kStatusLen];
  wh::DecodedStatus d;
  wh::BleExtra x;

  wh::buildSenderBleStatus(true, s, 12500, 30000, 3, 1, 2, false, out);
  TEST_ASSERT_TRUE(wh::unpackBleStatus(out, sizeof(out), d, x));
  TEST_ASSERT_FALSE(x.stale);
  TEST_ASSERT_EQUAL_UINT8(12, x.linkAgeS);
  TEST_ASSERT_TRUE(d.phase == wh::HeaterPhase::Heating);
  TEST_ASSERT_EQUAL_UINT16(1800, d.powerW);
  TEST_ASSERT_EQUAL_INT16(215, d.interior_dC);
  TEST_ASSERT_EQUAL_INT8(-90, d.rssi);
  TEST_ASSERT_EQUAL_INT8(7, d.snr);
  TEST_ASSERT_EQUAL_UINT8(21, d.climateTargetC);
  TEST_ASSERT_EQUAL_UINT8(3, x.lastCmdId);
  TEST_ASSERT_EQUAL_UINT8(1, x.lastCmdResult);
  TEST_ASSERT_EQUAL_UINT8(2, x.txDbm);
  TEST_ASSERT_EQUAL_UINT(53, sizeof(out));
  TEST_ASSERT_EQUAL_UINT8(2, out[ble::S_TX_DBM]);

  wh::buildSenderBleStatus(true, s, 30000, 30000, 0, 0, 0, false, out);  // exactly at the limit: still fresh
  wh::unpackBleStatus(out, sizeof(out), d, x);
  TEST_ASSERT_FALSE(x.stale);
  wh::buildSenderBleStatus(true, s, 30001, 30000, 0, 0, 0, false, out);
  wh::unpackBleStatus(out, sizeof(out), d, x);
  TEST_ASSERT_TRUE(x.stale);
  TEST_ASSERT_TRUE(d.phase == wh::HeaterPhase::Heating);  // values are kept
  TEST_ASSERT_EQUAL_UINT8(0x80, out[ble::S_ERR] & 0x80);

  wh::buildSenderBleStatus(true, s, 4000000, 30000, 0, 0, 0, false, out);  // saturates
  wh::unpackBleStatus(out, sizeof(out), d, x);
  TEST_ASSERT_EQUAL_UINT8(255, x.linkAgeS);
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_command_mapping);
  RUN_TEST(test_command_rejects);
  RUN_TEST(test_decode_to_payload_chain);
  RUN_TEST(test_tx_power_not_a_lora_command);
  RUN_TEST(test_status_tx_auto_bit);
  RUN_TEST(test_status_34_byte_tolerance);
  RUN_TEST(test_status_vehicle_block);
  RUN_TEST(test_status_body_block);
  RUN_TEST(test_status_solar_block);
  RUN_TEST(test_result_mapping);
  RUN_TEST(test_status_none_received);
  RUN_TEST(test_status_fresh_and_stale);
  return UNITY_END();
}
