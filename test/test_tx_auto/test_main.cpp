#include <unity.h>

#include "../../lib/webasto_core/tx_auto.h"

void setUp() {}
void tearDown() {}

void test_ladder_and_clamp() {
  wh::TxAutoSender a(20);
  TEST_ASSERT_EQUAL(5, a.startDbm());
  TEST_ASSERT_EQUAL(5, a.levelForTx(0));
  TEST_ASSERT_EQUAL(10, a.levelForTx(1));
  TEST_ASSERT_EQUAL(15, a.levelForTx(2));
  TEST_ASSERT_EQUAL(20, a.levelForTx(3));
  TEST_ASSERT_EQUAL(20, a.levelForTx(4));
  TEST_ASSERT_EQUAL(20, a.levelForTx(255));
  wh::TxAutoSender b(12);  // ceiling that is not on the ladder: last step is the ceiling
  TEST_ASSERT_EQUAL(10, b.levelForTx(1));
  TEST_ASSERT_EQUAL(12, b.levelForTx(2));
  TEST_ASSERT_EQUAL(12, b.levelForTx(3));
}

void test_ceiling_from_flag() {
  TEST_ASSERT_EQUAL(5, wh::autoCeilingFromFlag(-3));
  TEST_ASSERT_EQUAL(5, wh::autoCeilingFromFlag(2));
  TEST_ASSERT_EQUAL(10, wh::autoCeilingFromFlag(10));
  TEST_ASSERT_EQUAL(20, wh::autoCeilingFromFlag(20));
  TEST_ASSERT_EQUAL(20, wh::autoCeilingFromFlag(99));
  wh::TxAutoSender a(5);  // ceiling 5: never escalates
  TEST_ASSERT_EQUAL(5, a.levelForTx(3));
  wh::TxAutoSender c(10);
  TEST_ASSERT_EQUAL(10, c.levelForTx(3));
  c.onFailed();
  TEST_ASSERT_EQUAL(10, c.startDbm());
}

void test_memory_after_escalation() {
  wh::TxAutoSender a;
  a.onAcked(3);  // third transmission = 15 dBm got through
  TEST_ASSERT_EQUAL(15, a.startDbm());
  TEST_ASSERT_EQUAL(15, a.levelForTx(0));
  TEST_ASSERT_EQUAL(20, a.levelForTx(1));
  a.onAcked(2);  // start 15, second tx = 20
  TEST_ASSERT_EQUAL(20, a.startDbm());
  a.onAcked(4);  // clamped, still 20
  TEST_ASSERT_EQUAL(20, a.startDbm());
}

void test_step_down_after_first_try_streak() {
  wh::TxAutoSender a;
  a.onAcked(4);  // start 20
  for (int i = 0; i < wh::kAutoStepDownAfter - 1; i++) {
    a.onAcked(1);
    TEST_ASSERT_EQUAL(20, a.startDbm());
  }
  a.onAcked(1);  // 5th first-try success
  TEST_ASSERT_EQUAL(15, a.startDbm());
  TEST_ASSERT_EQUAL(0, a.firstTryStreak());
  for (int i = 0; i < wh::kAutoStepDownAfter; i++) a.onAcked(1);
  TEST_ASSERT_EQUAL(10, a.startDbm());
  for (int i = 0; i < wh::kAutoStepDownAfter; i++) a.onAcked(1);
  TEST_ASSERT_EQUAL(5, a.startDbm());
  for (int i = 0; i < 3 * wh::kAutoStepDownAfter; i++) a.onAcked(1);
  TEST_ASSERT_EQUAL(5, a.startDbm());  // never below 5
}

void test_retry_resets_streak() {
  wh::TxAutoSender a;
  a.onAcked(2);  // start 10
  for (int i = 0; i < wh::kAutoStepDownAfter - 1; i++) a.onAcked(1);
  a.onAcked(2);  // a retry in between: start = 15, streak restarts
  TEST_ASSERT_EQUAL(15, a.startDbm());
  for (int i = 0; i < wh::kAutoStepDownAfter - 1; i++) a.onAcked(1);
  TEST_ASSERT_EQUAL(15, a.startDbm());
  a.onAcked(1);
  TEST_ASSERT_EQUAL(10, a.startDbm());
}

void test_failure_sets_ceiling() {
  wh::TxAutoSender a;
  TEST_ASSERT_EQUAL(5, a.startDbm());
  a.onFailed();
  TEST_ASSERT_EQUAL(20, a.startDbm());
  TEST_ASSERT_EQUAL(20, a.levelForTx(0));
  a.onAcked(1);
  TEST_ASSERT_EQUAL(20, a.startDbm());
  a.onAcked(0);  // ignored
  TEST_ASSERT_EQUAL(20, a.startDbm());
}

void test_receiver_follow() {
  TEST_ASSERT_EQUAL(15, wh::receiverFollowDbm(true, 15, 10));
  TEST_ASSERT_EQUAL(5, wh::receiverFollowDbm(true, 5, 10));
  TEST_ASSERT_EQUAL(5, wh::receiverFollowDbm(true, 2, 10));   // never below 5
  TEST_ASSERT_EQUAL(5, wh::receiverFollowDbm(true, 3, 10));
  TEST_ASSERT_EQUAL(20, wh::receiverFollowDbm(true, 20, 10));
  TEST_ASSERT_EQUAL(10, wh::receiverFollowDbm(true, 0, 10));  // unknown level: base
  TEST_ASSERT_EQUAL(10, wh::receiverFollowDbm(true, 99, 10)); // invalid: base
  TEST_ASSERT_EQUAL(10, wh::receiverFollowDbm(false, 20, 10)); // window expired / no command since boot
  TEST_ASSERT_EQUAL(20, wh::receiverFollowDbm(false, 5, 25));  // base is clamped too
}

void test_menu_cycle_and_label() {
  TEST_ASSERT_EQUAL(2, wh::nextMenuSetting(0));
  TEST_ASSERT_EQUAL(5, wh::nextMenuSetting(2));
  TEST_ASSERT_EQUAL(20, wh::nextMenuSetting(13));
  TEST_ASSERT_EQUAL(0, wh::nextMenuSetting(20));
  int s = 0, steps = 0;
  do { s = wh::nextMenuSetting(s); steps++; } while (s != 0 && steps < 20);
  TEST_ASSERT_EQUAL(wh::kTxMenuStepCount + 1, steps);
  char b[24];
  wh::txSettingLabel(true, 10, b, sizeof(b));
  TEST_ASSERT_EQUAL_STRING("TX: Auto 10 dBm", b);
  wh::txSettingLabel(true, 20, b, sizeof(b));
  TEST_ASSERT_EQUAL_STRING("TX: Auto 20 dBm !", b);
  wh::txSettingLabel(false, 14, b, sizeof(b));
  TEST_ASSERT_EQUAL_STRING("TX: 14 dBm !", b);
}

// Whole ladder walk: the sender needs 4 transmissions to reach 20 dBm.
void test_job_simulation() {
  wh::TxAutoSender a;
  int levels[4];
  for (uint8_t i = 0; i < 4; i++) levels[i] = a.levelForTx(i);
  TEST_ASSERT_EQUAL(5, levels[0]);
  TEST_ASSERT_EQUAL(20, levels[3]);
  a.onFailed();
  TEST_ASSERT_EQUAL(20, a.levelForTx(0));
}

void test_next_step_only_on_silence() {
  TEST_ASSERT_EQUAL(1, wh::TxAutoSender::nextStep(0, false));
  TEST_ASSERT_EQUAL(0, wh::TxAutoSender::nextStep(0, true));
  TEST_ASSERT_EQUAL(2, wh::TxAutoSender::nextStep(1, false));
  TEST_ASSERT_EQUAL(1, wh::TxAutoSender::nextStep(1, true));
  TEST_ASSERT_EQUAL(255, wh::TxAutoSender::nextStep(255, false));
  // heard, silent, heard, silent: levels 5,5,10,10,15
  wh::TxAutoSender a;
  uint8_t st = 0;
  const bool heard[] = {true, false, true, false};
  const int want[] = {5, 10, 10, 15};
  TEST_ASSERT_EQUAL(5, a.levelForTx(st));
  for (int i = 0; i < 4; i++) {
    if (i == 0) { st = wh::TxAutoSender::nextStep(st, true); TEST_ASSERT_EQUAL(5, a.levelForTx(st)); continue; }
    st = wh::TxAutoSender::nextStep(st, heard[i]);
    TEST_ASSERT_EQUAL(want[i], a.levelForTx(st));
  }
  // ceiling
  wh::TxAutoSender c(10);
  st = 0;
  for (int i = 0; i < 6; i++) st = wh::TxAutoSender::nextStep(st, false);
  TEST_ASSERT_EQUAL(10, c.levelForTx(st));
}

void test_acked_at_step() {
  wh::TxAutoSender a;
  a.onAckedAtStep(3, 0);  // three tx, always heard: link fine, start stays 5
  TEST_ASSERT_EQUAL(5, a.startDbm());
  TEST_ASSERT_EQUAL(0, a.firstTryStreak());
  a.onAckedAtStep(3, 2);
  TEST_ASSERT_EQUAL(15, a.startDbm());
  a.onAckedAtStep(2, 1);
  TEST_ASSERT_EQUAL(20, a.startDbm());
  wh::TxAutoSender b;
  b.onAckedAtStep(1, 0);
  TEST_ASSERT_EQUAL(1, b.firstTryStreak());
  b.onAckedAtStep(0, 0);
  TEST_ASSERT_EQUAL(1, b.firstTryStreak());
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_ladder_and_clamp);
  RUN_TEST(test_ceiling_from_flag);
  RUN_TEST(test_memory_after_escalation);
  RUN_TEST(test_step_down_after_first_try_streak);
  RUN_TEST(test_retry_resets_streak);
  RUN_TEST(test_failure_sets_ceiling);
  RUN_TEST(test_next_step_only_on_silence);
  RUN_TEST(test_acked_at_step);
  RUN_TEST(test_receiver_follow);
  RUN_TEST(test_menu_cycle_and_label);
  RUN_TEST(test_job_simulation);
  return UNITY_END();
}
