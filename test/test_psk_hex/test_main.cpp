#include <unity.h>
#include <string.h>
#include "psk_hex.h"

using namespace wh;

void setUp() {}
void tearDown() {}

void test_parses_lower_and_upper_case() {
  uint8_t k[16];
  TEST_ASSERT_TRUE(parsePskHex("00112233445566778899aAbBcCdDeEfF", k));
  const uint8_t want[16] = {0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
                            0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff};
  TEST_ASSERT_EQUAL_UINT8_ARRAY(want, k, 16);
}

void test_rejects_bad_input_and_leaves_out_untouched() {
  uint8_t k[16];
  memset(k, 0x5a, sizeof k);
  TEST_ASSERT_FALSE(parsePskHex("", k));
  TEST_ASSERT_FALSE(parsePskHex("00112233445566778899aabbccddeef", k));    // 31
  TEST_ASSERT_FALSE(parsePskHex("00112233445566778899aabbccddeeff0", k));  // 33
  TEST_ASSERT_FALSE(parsePskHex("00112233445566778899aabbccddeegg", k));    // not hex
  TEST_ASSERT_FALSE(parsePskHex(nullptr, k));
  for (int i = 0; i < 16; i++) TEST_ASSERT_EQUAL_UINT8(0x5a, k[i]);
}

void test_compile_time_check() {
  static_assert(validPskHex("00112233445566778899aabbccddeeff", 32), "valid");
  static_assert(!validPskHex("0011", 4), "too short");
  static_assert(!validPskHex("zz112233445566778899aabbccddeeff", 32), "not hex");
  TEST_PASS();
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_parses_lower_and_upper_case);
  RUN_TEST(test_rejects_bad_input_and_leaves_out_untouched);
  RUN_TEST(test_compile_time_check);
  return UNITY_END();
}
