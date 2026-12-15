#include <unity.h>

#include "adv_burst.h"

using ble::AdvBurst;

void setUp() {}
void tearDown() {}

void test_idle_until_begin() {
  AdvBurst b;
  TEST_ASSERT_FALSE(b.fast());
  TEST_ASSERT_FALSE(b.tick(100000, false));
}

void test_fast_until_timeout_then_slow_once() {
  AdvBurst b;
  b.begin(1000);
  TEST_ASSERT_TRUE(b.fast());
  TEST_ASSERT_FALSE(b.tick(1000 + ble::kAdvBurstMs - 1, false));
  TEST_ASSERT_TRUE(b.fast());
  TEST_ASSERT_TRUE(b.tick(1000 + ble::kAdvBurstMs, false));
  TEST_ASSERT_FALSE(b.fast());
  TEST_ASSERT_FALSE(b.tick(1000 + ble::kAdvBurstMs + 100, false));  // reported once
}

void test_first_connection_ends_burst() {
  AdvBurst b;
  b.begin(5000);
  TEST_ASSERT_FALSE(b.tick(5100, false));
  TEST_ASSERT_TRUE(b.tick(5200, true));
  TEST_ASSERT_FALSE(b.fast());
  TEST_ASSERT_FALSE(b.tick(5300, false));  // a later disconnect does not restart it
}

void test_begin_restarts_burst() {
  AdvBurst b;
  b.begin(0);
  TEST_ASSERT_TRUE(b.tick(ble::kAdvBurstMs, false));
  b.begin(200000);  // next Active period
  TEST_ASSERT_TRUE(b.fast());
  TEST_ASSERT_FALSE(b.tick(200100, false));
}

void test_millis_wrap() {
  AdvBurst b;
  b.begin(0xFFFFFFF0u);
  TEST_ASSERT_FALSE(b.tick(0x100u, false));  // 272 ms later
  TEST_ASSERT_TRUE(b.tick(0xFFFFFFF0u + ble::kAdvBurstMs, false));
}

// ble_task reads millis() before start(); service() then gets a `now` slightly older than begin().
void test_now_older_than_begin() {
  AdvBurst b;
  b.begin(1000);
  TEST_ASSERT_FALSE(b.tick(990, false));
  TEST_ASSERT_TRUE(b.fast());
  TEST_ASSERT_TRUE(b.tick(990, true));  // a connection still ends it
}

void test_intervals() {
  TEST_ASSERT_TRUE(ble::kAdvFastMax * 0.625 <= 110.0);
  TEST_ASSERT_TRUE(ble::kAdvFastMin * 0.625 >= 100.0);
  TEST_ASSERT_TRUE(ble::kAdvSlowMin * 0.625 >= 1000.0);
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_idle_until_begin);
  RUN_TEST(test_fast_until_timeout_then_slow_once);
  RUN_TEST(test_first_connection_ends_burst);
  RUN_TEST(test_begin_restarts_burst);
  RUN_TEST(test_millis_wrap);
  RUN_TEST(test_now_older_than_begin);
  RUN_TEST(test_intervals);
  return UNITY_END();
}
