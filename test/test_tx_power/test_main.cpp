#include <unity.h>
#include <string.h>
#include "../../lib/webasto_core/tx_power.h"

void setUp() {}
void tearDown() {}

void test_range_and_clamp() {
  TEST_ASSERT_EQUAL(2, wh::kTxDbmMin);
  TEST_ASSERT_EQUAL(20, wh::kTxDbmMax);
  TEST_ASSERT_EQUAL(10, wh::kTxDbmDefault);
  TEST_ASSERT_TRUE(wh::validTxDbm(2));
  TEST_ASSERT_TRUE(wh::validTxDbm(10));
  TEST_ASSERT_TRUE(wh::validTxDbm(20));
  TEST_ASSERT_FALSE(wh::validTxDbm(1));
  TEST_ASSERT_FALSE(wh::validTxDbm(0));
  TEST_ASSERT_FALSE(wh::validTxDbm(21));
  TEST_ASSERT_FALSE(wh::validTxDbm(-3));
  TEST_ASSERT_EQUAL(2, wh::clampTxDbm(-5));
  TEST_ASSERT_EQUAL(2, wh::clampTxDbm(1));
  TEST_ASSERT_EQUAL(13, wh::clampTxDbm(13));
  TEST_ASSERT_EQUAL(20, wh::clampTxDbm(23));
  TEST_ASSERT_EQUAL(10, wh::dbmFromBuildFlag(10));
  TEST_ASSERT_EQUAL(20, wh::dbmFromBuildFlag(30));
  TEST_ASSERT_EQUAL(2, wh::dbmFromBuildFlag(0));
}

void test_next_menu_step() {
  TEST_ASSERT_EQUAL(5, wh::nextMenuDbm(2));
  TEST_ASSERT_EQUAL(8, wh::nextMenuDbm(5));
  TEST_ASSERT_EQUAL(10, wh::nextMenuDbm(8));
  TEST_ASSERT_EQUAL(12, wh::nextMenuDbm(10));
  TEST_ASSERT_EQUAL(14, wh::nextMenuDbm(12));
  TEST_ASSERT_EQUAL(17, wh::nextMenuDbm(14));
  TEST_ASSERT_EQUAL(20, wh::nextMenuDbm(17));
  TEST_ASSERT_EQUAL(2, wh::nextMenuDbm(20));  // wraps
  // from values between the steps
  TEST_ASSERT_EQUAL(14, wh::nextMenuDbm(13));
  TEST_ASSERT_EQUAL(5, wh::nextMenuDbm(3));
  TEST_ASSERT_EQUAL(20, wh::nextMenuDbm(18));
  TEST_ASSERT_EQUAL(2, wh::nextMenuDbm(25));
  TEST_ASSERT_EQUAL(2, wh::nextMenuDbm(21));
  TEST_ASSERT_EQUAL(2, wh::nextMenuDbm(0));  // from below the range: first step
  // every step is valid and the sequence is strictly increasing
  for (uint8_t i = 0; i < wh::kTxMenuStepCount; i++) TEST_ASSERT_TRUE(wh::validTxDbm(wh::kTxMenuSteps[i]));
  for (uint8_t i = 1; i < wh::kTxMenuStepCount; i++) TEST_ASSERT_TRUE(wh::kTxMenuSteps[i] > wh::kTxMenuSteps[i - 1]);
}

void test_label() {
  char b[24];
  wh::txDbmLabel(10, b, sizeof(b));
  TEST_ASSERT_EQUAL_STRING("TX: 10 dBm", b);
  wh::txDbmLabel(2, b, sizeof(b));
  TEST_ASSERT_EQUAL_STRING("TX: 2 dBm", b);
  wh::txDbmLabel(11, b, sizeof(b));
  TEST_ASSERT_EQUAL_STRING("TX: 11 dBm !", b);
  wh::txDbmLabel(20, b, sizeof(b));
  TEST_ASSERT_EQUAL_STRING("TX: 20 dBm !", b);
  TEST_ASSERT_TRUE(strlen(b) + 2 <= 21);
}

void test_milliwatt() {
  TEST_ASSERT_EQUAL_UINT32(16, wh::dbmToMilliwattX10(2));
  TEST_ASSERT_EQUAL_UINT32(100, wh::dbmToMilliwattX10(10));
  TEST_ASSERT_EQUAL_UINT32(1000, wh::dbmToMilliwattX10(20));
  TEST_ASSERT_EQUAL_UINT32(501, wh::dbmToMilliwattX10(17));
  TEST_ASSERT_EQUAL_UINT32(16, wh::dbmToMilliwattX10(-4));  // clamped
  TEST_ASSERT_EQUAL_UINT32(1000, wh::dbmToMilliwattX10(99));
}

void test_pa_registers() {
  struct R { int dbm; uint8_t cfg, dac; };
  const R r[] = {{2, 0x80, 0x84}, {10, 0x88, 0x84}, {17, 0x8F, 0x84}, {18, 0x8D, 0x87}, {19, 0x8E, 0x87}, {20, 0x8F, 0x87}};
  for (const R& x : r) {
    TEST_ASSERT_EQUAL_HEX8(x.cfg, wh::expectedPaConfig(x.dbm));
    TEST_ASSERT_EQUAL_HEX8(x.dac, wh::expectedPaDac(x.dbm));
  }
  TEST_ASSERT_EQUAL_HEX8(0x80, wh::expectedPaConfig(0));   // clamped
  TEST_ASSERT_EQUAL_HEX8(0x8F, wh::expectedPaConfig(30));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_range_and_clamp);
  RUN_TEST(test_next_menu_step);
  RUN_TEST(test_label);
  RUN_TEST(test_milliwatt);
  RUN_TEST(test_pa_registers);
  return UNITY_END();
}
