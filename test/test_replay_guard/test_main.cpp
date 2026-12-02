#include <unity.h>

#include "replay_guard.h"

using wh::ReplayGuard;

void setUp() {}
void tearDown() {}

void test_rising_counter_fresh_then_repeat() {
  ReplayGuard g;
  g.load(0);
  TEST_ASSERT_TRUE(g.check(0x00010001) == ReplayGuard::Verdict::Fresh);
  g.accept(0x00010001);
  TEST_ASSERT_TRUE(g.check(0x00010001) == ReplayGuard::Verdict::Repeat);  // retry of the same job
  TEST_ASSERT_TRUE(g.check(0x00010002) == ReplayGuard::Verdict::Fresh);
}

void test_older_counter_is_stale() {
  ReplayGuard g;
  g.load(0);
  g.accept(0x00020005);
  TEST_ASSERT_TRUE(g.check(0x00020004) == ReplayGuard::Verdict::Stale);
  TEST_ASSERT_TRUE(g.check(0x0001FFFF) == ReplayGuard::Verdict::Stale);  // older boot, high seq
  TEST_ASSERT_TRUE(g.check(0x00030001) == ReplayGuard::Verdict::Fresh);  // sender rebooted
}

// After a receiver reset the stored mark is not a repeat: the last command cannot be replayed.
void test_stored_mark_is_stale_after_reboot() {
  ReplayGuard g;
  g.load(0x00040007);
  TEST_ASSERT_TRUE(g.check(0x00040007) == ReplayGuard::Verdict::Stale);
  TEST_ASSERT_TRUE(g.check(0x00040008) == ReplayGuard::Verdict::Fresh);
}

void test_accept_never_moves_back() {
  ReplayGuard g;
  g.load(0);
  g.accept(10);
  g.accept(5);
  TEST_ASSERT_EQUAL_UINT32(10, g.highWater());
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_rising_counter_fresh_then_repeat);
  RUN_TEST(test_older_counter_is_stale);
  RUN_TEST(test_stored_mark_is_stale_after_reboot);
  RUN_TEST(test_accept_never_moves_back);
  return UNITY_END();
}
