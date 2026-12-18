#include <unity.h>

#include "modem_sleep.h"

using ble::kModemSleepHoldMs;
using ble::modemSleepAllowed;

void setUp() {}
void tearDown() {}

void test_hold_after_link_change() {
  TEST_ASSERT_FALSE(modemSleepAllowed(1000 + kModemSleepHoldMs - 1, false, false, 1000));
  TEST_ASSERT_TRUE(modemSleepAllowed(1000 + kModemSleepHoldMs, false, false, 1000));
}

void test_burst_and_bulk_block() {
  TEST_ASSERT_FALSE(modemSleepAllowed(100000, true, false, 0));
  TEST_ASSERT_FALSE(modemSleepAllowed(100000, false, true, 0));
}

void test_millis_wrap() {
  const uint32_t change = 0xFFFFF000u;
  TEST_ASSERT_FALSE(modemSleepAllowed(change + 1000, false, false, change));
  TEST_ASSERT_TRUE(modemSleepAllowed(change + kModemSleepHoldMs, false, false, change));
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_hold_after_link_change);
  RUN_TEST(test_burst_and_bulk_block);
  RUN_TEST(test_millis_wrap);
  return UNITY_END();
}
