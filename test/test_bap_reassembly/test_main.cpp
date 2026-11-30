#include <unity.h>
#include <initializer_list>
#include <string.h>
#include "bap_reassembly.h"

using namespace wh;

void setUp() {}
void tearDown() {}

static bool feed(BapReassembler& r, uint32_t id, std::initializer_list<uint8_t> b, uint32_t t, BapMessage& m) {
  uint8_t d[8] = {0};
  uint8_t n = 0;
  for (uint8_t x : b) d[n++] = x;
  return r.feed(id, d, n, t, m);
}

// Real RDK start-up StatusAll, 39 bytes, from docs/protocol/frames.md of the BAP_RE project.
void test_rdk_status_all_39_bytes() {
  BapReassembler r;
  BapMessage m;
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0x80, 0x27, 0x41, 0xC1, 0x03, 0x00, 0x07, 0x00}, 0, m));
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC0, 0x04, 0x00, 0x08, 0x00, 0x38, 0x07, 0xD9}, 50, m));
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC1, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A, 0x10}, 100, m));
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC2, 0x06, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00}, 150, m));
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC3, 0x50, 0x00, 0x00, 0x1B, 0x1B, 0x1B, 0x1B}, 200, m));
  TEST_ASSERT_TRUE(feed(r, 0x6DD, {0xC4, 0xFF, 0x00, 0x1C, 0x1C, 0x1C, 0x1C, 0x1C}, 250, m));
  TEST_ASSERT_EQUAL_UINT16(39, m.len);
  TEST_ASSERT_EQUAL_UINT8(4, m.opcode);   // Status
  TEST_ASSERT_EQUAL_UINT8(0x07, m.lsg);   // RDK
  TEST_ASSERT_EQUAL_UINT8(0x01, m.fct);   // StatusAll
  TEST_ASSERT_EQUAL_HEX8(0x03, m.data[0]);
  TEST_ASSERT_EQUAL_HEX8(0x07, m.data[2]);
  TEST_ASSERT_EQUAL_HEX8(0x1C, m.data[38]);
}

// 41 D4: opcode 4, LSG 0x07, FCT 0x14, as a single frame with data
void test_single_frame_header() {
  BapReassembler r;
  BapMessage m;
  TEST_ASSERT_TRUE(feed(r, 0x6DD, {0x41, 0xD4, 0x44, 0x03}, 0, m));
  TEST_ASSERT_EQUAL_UINT8(4, m.opcode);
  TEST_ASSERT_EQUAL_UINT8(0x07, m.lsg);
  TEST_ASSERT_EQUAL_UINT8(0x14, m.fct);
  TEST_ASSERT_EQUAL_UINT16(2, m.len);
  TEST_ASSERT_EQUAL_HEX8(0x44, m.data[0]);
}

// 3-byte payload in a start frame: `80 03 41 D4 44 03 00` is complete at once
void test_short_start_frame_is_complete() {
  BapReassembler r;
  BapMessage m;
  TEST_ASSERT_TRUE(feed(r, 0x6DD, {0x80, 0x03, 0x41, 0xD4, 0x44, 0x03, 0x00}, 0, m));
  TEST_ASSERT_EQUAL_UINT16(3, m.len);
  TEST_ASSERT_EQUAL_UINT8(0x14, m.fct);
  TEST_ASSERT_EQUAL_HEX8(0x00, m.data[2]);
}

void test_wrong_sequence_abandons() {
  BapReassembler r;
  BapMessage m;
  feed(r, 0x6DD, {0x80, 0x0B, 0x41, 0xC1, 1, 2, 3, 4}, 0, m);
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC1, 5, 6, 7, 8, 9, 10, 11}, 10, m));  // seq 1 instead of 0
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC0, 5, 6, 7, 8, 9, 10, 11}, 20, m));  // gone: no resync
}

void test_timeout_between_segments() {
  BapReassembler r;
  BapMessage m;
  feed(r, 0x6DD, {0x80, 0x0B, 0x41, 0xC1, 1, 2, 3, 4}, 0, m);
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC0, 5, 6, 7, 8, 9, 10, 11}, 600, m));
}

void test_continuation_without_start_ignored() {
  BapReassembler r;
  BapMessage m;
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC0, 1, 2, 3, 4, 5, 6, 7}, 0, m));
}

// Channels and CAN IDs have their own reassembly buffers
void test_two_channels_complete_independently() {
  BapReassembler r;
  BapMessage a, b;
  feed(r, 0x6DF, {0x80, 0x08, 0x41, 0xC1, 0xA1, 0xA2, 0xA3, 0xA4}, 0, a);
  feed(r, 0x6DF, {0x90, 0x08, 0x42, 0xC2, 0xB1, 0xB2, 0xB3, 0xB4}, 5, b);
  TEST_ASSERT_TRUE(feed(r, 0x6DF, {0xD0, 0xB5, 0xB6, 0xB7, 0xB8}, 10, b));
  TEST_ASSERT_EQUAL_UINT8(1, b.channel);
  TEST_ASSERT_EQUAL_UINT8(0x0B, b.lsg);  // header 42 C2: LSG (0x2<<2)|3 = 0x0B
  TEST_ASSERT_EQUAL_HEX8(0xB8, b.data[7]);
  TEST_ASSERT_TRUE(feed(r, 0x6DF, {0xC0, 0xA5, 0xA6, 0xA7, 0xA8}, 15, a));
  TEST_ASSERT_EQUAL_UINT8(0, a.channel);
  TEST_ASSERT_EQUAL_HEX8(0xA8, a.data[7]);
}

void test_too_long_dropped() {
  BapReassembler r;
  BapMessage m;
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0x8F, 0xFF, 0x41, 0xC1, 1, 2, 3, 4}, 0, m));  // 4095 bytes
  TEST_ASSERT_FALSE(feed(r, 0x6DD, {0xC0, 5, 6, 7, 8, 9, 10, 11}, 10, m));
}

void test_sequence_wraps() {
  BapReassembler r;
  BapMessage m;
  // 4 + 17 * 7 = 123 bytes is above the limit; use 4 + 9*7 = 67 > 64 too: test wrap with 4 + 8*7 = 60
  feed(r, 0x6DD, {0x80, 60, 0x41, 0xC1, 0, 0, 0, 0}, 0, m);
  for (uint8_t i = 0; i < 7; i++)
    TEST_ASSERT_FALSE(feed(r, 0x6DD, {(uint8_t)(0xC0 | i), 1, 2, 3, 4, 5, 6, 7}, (uint32_t)(10 + i), m));
  TEST_ASSERT_TRUE(feed(r, 0x6DD, {0xC7, 1, 2, 3, 4, 5, 6, 7}, 20, m));
  TEST_ASSERT_EQUAL_UINT16(60, m.len);
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_rdk_status_all_39_bytes);
  RUN_TEST(test_single_frame_header);
  RUN_TEST(test_short_start_frame_is_complete);
  RUN_TEST(test_wrong_sequence_abandons);
  RUN_TEST(test_timeout_between_segments);
  RUN_TEST(test_continuation_without_start_ignored);
  RUN_TEST(test_two_channels_complete_independently);
  RUN_TEST(test_too_long_dropped);
  RUN_TEST(test_sequence_wraps);
  return UNITY_END();
}
