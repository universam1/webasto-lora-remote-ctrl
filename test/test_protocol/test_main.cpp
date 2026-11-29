#include <initializer_list>
#include <unity.h>

#include "../../lib/common/protocol.h"
#include "../../lib/common/protocol.cpp"

void setUp() {}
void tearDown() {}

static proto::Packet makeCmd(uint8_t txDbm) {
  proto::Packet pkt{};
  pkt.h.magic_version = proto::kMagicVersion;
  pkt.h.type = proto::MsgType::Command;
  pkt.h.src = 1;
  pkt.h.dst = 2;
  pkt.h.seq = 77;
  pkt.p.cmd.kind = proto::CommandKind::ClimateSet;
  pkt.p.cmd.targetC = 21;
  pkt.p.cmd.minutes = 120;
  pkt.p.cmd.txDbm = txDbm;
  pkt.crc = proto::calcCrc(pkt);
  return pkt;
}

void test_v6_sizes() {
  TEST_ASSERT_EQUAL_HEX8(0x36, proto::kMagicVersion);
  TEST_ASSERT_EQUAL(6, sizeof(proto::PacketHeader));
  TEST_ASSERT_EQUAL(5, sizeof(proto::CommandPayload));
  TEST_ASSERT_EQUAL(19, sizeof(proto::StatusPayload));
  TEST_ASSERT_EQUAL(4, sizeof(proto::PongPayload));
  proto::Packet c = makeCmd(10);
  TEST_ASSERT_EQUAL(5, proto::getPayloadSize(c));
  TEST_ASSERT_EQUAL(13, proto::getWirePacketSize(c));  // header 6 + payload 5 + crc 2
  proto::Packet s{};
  s.h.type = proto::MsgType::Status;
  TEST_ASSERT_EQUAL(27, proto::getWirePacketSize(s));
}

void test_v6_round_trip() {
  for (uint8_t d : {0, 5, 10, 15, 20}) {
    proto::Packet a = makeCmd(d);
    TEST_ASSERT_TRUE(proto::validate(a));
    // wire copy: header + payload, then crc
    uint8_t wire[32];
    const size_t n = sizeof(proto::PacketHeader) + proto::getPayloadSize(a);
    memcpy(wire, &a, n);
    memcpy(wire + n, &a.crc, 2);
    proto::Packet b{};
    memcpy(&b, wire, n);
    memcpy(&b.crc, wire + n, 2);
    TEST_ASSERT_TRUE(proto::validate(b));
    TEST_ASSERT_EQUAL_UINT8(d, b.p.cmd.txDbm);
    TEST_ASSERT_EQUAL_UINT8(21, b.p.cmd.targetC);
    TEST_ASSERT_EQUAL_UINT16(120, b.p.cmd.minutes);
    TEST_ASSERT_EQUAL_UINT16(77, b.h.seq);
  }
}

void test_crc_covers_txdbm() {
  proto::Packet a = makeCmd(10);
  a.p.cmd.txDbm = 20;  // changed after the CRC was computed
  TEST_ASSERT_FALSE(proto::validate(a));
}

void test_magic_mismatch_rejected() {
  proto::Packet a = makeCmd(10);
  a.h.magic_version = 0x35;  // protocol v5
  a.crc = proto::calcCrc(a);
  TEST_ASSERT_FALSE(proto::validate(a));  // even with a valid CRC
  a.h.magic_version = 0x37;
  a.crc = proto::calcCrc(a);
  TEST_ASSERT_FALSE(proto::validate(a));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_v6_sizes);
  RUN_TEST(test_v6_round_trip);
  RUN_TEST(test_crc_covers_txdbm);
  RUN_TEST(test_magic_mismatch_rejected);
  return UNITY_END();
}
