#include <unity.h>

#include "../../lib/common/protocol.h"

void setUp() {}
void tearDown() {}

void test_v7_sizes() {
  TEST_ASSERT_EQUAL_HEX8(0x37, proto::kMagicVersion);
  TEST_ASSERT_EQUAL(8, sizeof(proto::PacketHeader));
  TEST_ASSERT_EQUAL(4, proto::kMacLen);
  TEST_ASSERT_EQUAL(5, sizeof(proto::CommandPayload));
  TEST_ASSERT_EQUAL(19, sizeof(proto::StatusPayload));
  TEST_ASSERT_EQUAL(4, sizeof(proto::PongPayload));
  proto::Packet c{};
  c.h.type = proto::MsgType::Command;
  TEST_ASSERT_EQUAL(17, proto::getWirePacketSize(c));  // header 8 + payload 5 + mac 4
  proto::Packet s{};
  s.h.type = proto::MsgType::Status;
  TEST_ASSERT_EQUAL(31, proto::getWirePacketSize(s));
  proto::Packet p{};
  p.h.type = proto::MsgType::Ping;
  TEST_ASSERT_EQUAL(12, proto::getWirePacketSize(p));
  p.h.type = proto::MsgType::Pong;
  TEST_ASSERT_EQUAL(16, proto::getWirePacketSize(p));
  TEST_ASSERT_EQUAL(17, proto::wireSizeFor(sizeof(proto::CommandPayload)));
}

void test_counter_epoch_high() {
  proto::PacketHeader h{};
  h.epoch = 3;
  h.seq = 0xFFFF;
  TEST_ASSERT_EQUAL_HEX32(0x0003FFFF, proto::counterOf(h));
  h.epoch = 4;
  h.seq = 1;
  TEST_ASSERT_TRUE(proto::counterOf(h) > 0x0003FFFFu);  // a new boot beats any seq of the old one
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_v7_sizes);
  RUN_TEST(test_counter_epoch_high);
  return UNITY_END();
}
