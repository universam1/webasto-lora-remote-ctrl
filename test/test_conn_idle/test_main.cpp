#include <unity.h>

#include "conn_idle.h"

using ble::ConnIdle;
using ble::ConnMode;
using ble::ConnResult;

static const uint32_t S = 1000UL;

void setUp() {}
void tearDown() {}

// One tick: step, and when it asks for a request, take it like the stack did.
static bool tick(ConnIdle& c, uint32_t now, bool allowed = true, bool bulk = false, bool busy = false) {
  const bool req = c.step(now, allowed, bulk, busy);
  if (req) c.requested();
  return req;
}

void test_sets() {
  TEST_ASSERT_EQUAL(24, ble::kConnNormal.minInterval);
  TEST_ASSERT_EQUAL(40, ble::kConnNormal.maxInterval);
  TEST_ASSERT_EQUAL(0, ble::kConnNormal.latency);
  TEST_ASSERT_EQUAL(400, ble::kConnNormal.timeout);
  TEST_ASSERT_EQUAL(320, ble::kConnIdle.minInterval);
  TEST_ASSERT_EQUAL(400, ble::kConnIdle.maxInterval);
  TEST_ASSERT_EQUAL(0, ble::kConnIdle.latency);
  TEST_ASSERT_EQUAL(600, ble::kConnIdle.timeout);
  TEST_ASSERT_EQUAL(6, ble::kConnBulk.minInterval);
  TEST_ASSERT_EQUAL(12, ble::kConnBulk.maxInterval);
  TEST_ASSERT_EQUAL(500, ble::kConnBulk.timeout);
  TEST_ASSERT_EQUAL(15000, ble::kConnIdleAfterMs);
  // 400 to 500 ms, below the supervision timeout / 2 / (1 + latency) the Core spec asks for
  TEST_ASSERT_TRUE(ble::kConnIdle.maxInterval * 1.25 * 2 < ble::kConnIdle.timeout * 10.0);
  TEST_ASSERT_TRUE(&ble::connParams(ConnMode::Idle) == &ble::kConnIdle);
  TEST_ASSERT_TRUE(&ble::connParams(ConnMode::Normal) == &ble::kConnNormal);
  TEST_ASSERT_TRUE(&ble::connParams(ConnMode::Bulk) == &ble::kConnBulk);
}

void test_idle_after_15_s_without_command() {
  ConnIdle c;
  c.begin(1000);
  TEST_ASSERT_FALSE(tick(c, 1000 + 15 * S - 1));
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  TEST_ASSERT_TRUE(tick(c, 1000 + 15 * S));
  TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
  TEST_ASSERT_FALSE(tick(c, 1000 + 16 * S));  // asked once
  TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
}

void test_not_idle_before_authentication() {
  ConnIdle c;
  c.begin(0);
  for (uint32_t t = 0; t <= 60 * S; t += 100) TEST_ASSERT_FALSE(tick(c, t, false));
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  // authenticated: the 15 s count starts at the last tick before that (60 s)
  TEST_ASSERT_FALSE(tick(c, 60 * S + 100, true));
  TEST_ASSERT_FALSE(tick(c, 60 * S + 15 * S - 1, true));
  TEST_ASSERT_TRUE(tick(c, 60 * S + 15 * S, true));
}

void test_command_restarts_timer_and_steps_back() {
  ConnIdle c;
  c.begin(0);
  c.activity(10 * S);
  TEST_ASSERT_FALSE(tick(c, 24 * S));
  TEST_ASSERT_TRUE(tick(c, 25 * S));
  TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
  c.activity(40 * S);  // a command on the idle link: back to 30 to 50 ms at once
  TEST_ASSERT_TRUE(tick(c, 40 * S));
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  TEST_ASSERT_FALSE(tick(c, 40 * S + 14 * S));
  TEST_ASSERT_TRUE(tick(c, 40 * S + 15 * S));
  TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
}

void test_activity_before_request_was_accepted_cancels_it() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(c.step(15 * S, true, false, false));  // Idle wanted, the stack refuses (update running)
  c.activity(15 * S + 100);
  TEST_ASSERT_FALSE(c.step(15 * S + 100, true, false, false));  // nothing was applied, nothing to undo
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
}

void test_refused_request_is_asked_again() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(c.step(15 * S, true, false, false));
  TEST_ASSERT_TRUE(c.step(15 * S + 100, true, false, false));  // not accepted yet: again
  TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
  c.requested();
  TEST_ASSERT_FALSE(c.step(15 * S + 200, true, false, false));
}

void test_busy_download_holds_normal() {
  ConnIdle c;
  c.begin(0);
  for (uint32_t t = 0; t <= 120 * S; t += 100) TEST_ASSERT_FALSE(tick(c, t, true, false, true));
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  TEST_ASSERT_FALSE(tick(c, 120 * S + 15 * S - 1));  // the 15 s count starts at the last busy tick
  TEST_ASSERT_TRUE(tick(c, 120 * S + 15 * S));
}

void test_transfer_uses_bulk_set_and_returns_to_normal_not_idle() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(tick(c, 15 * S));  // idle
  TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
  c.activity(30 * S);  // the OtaStart command; the step-back would be asked too ...
  TEST_ASSERT_TRUE(tick(c, 30 * S, true, true));  // ... but the transfer is open in the same tick: Bulk, one request
  TEST_ASSERT_EQUAL(ConnMode::Bulk, c.mode());
  for (uint32_t t = 31 * S; t < 200 * S; t += 100) TEST_ASSERT_FALSE(tick(c, t, true, true));  // no idle during it
  TEST_ASSERT_EQUAL(ConnMode::Bulk, c.mode());
  TEST_ASSERT_TRUE(tick(c, 200 * S, true, false));  // transfer closed
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  TEST_ASSERT_FALSE(tick(c, 200 * S + 15 * S - 1));
  TEST_ASSERT_TRUE(tick(c, 200 * S + 15 * S));
  TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
}

void test_bulk_request_retried_while_idle_update_runs() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(c.step(15 * S, true, false, false));  // Idle accepted
  c.requested();
  TEST_ASSERT_TRUE(c.step(16 * S, true, true, false));  // transfer opens, the stack refuses once
  TEST_ASSERT_TRUE(c.step(16 * S + 10, true, true, false));
  TEST_ASSERT_EQUAL(ConnMode::Bulk, c.mode());
  c.requested();
  TEST_ASSERT_FALSE(c.step(16 * S + 20, true, true, false));
}

void test_lost_authentication_goes_normal() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(tick(c, 15 * S));
  TEST_ASSERT_TRUE(tick(c, 16 * S, false));  // no longer allowed (role without idle, or not authenticated)
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  for (uint32_t t = 17 * S; t < 100 * S; t += 100) TEST_ASSERT_FALSE(tick(c, t, false));
}

void test_role_without_idle_never_steps_down() {
  ConnIdle c;
  c.begin(0);
  for (uint32_t t = 0; t < 10 * 60 * S; t += 500) TEST_ASSERT_FALSE(tick(c, t, false));
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  TEST_ASSERT_TRUE(tick(c, 10 * 60 * S + 100, false, true));  // the transfer still gets its set
  TEST_ASSERT_EQUAL(ConnMode::Bulk, c.mode());
}

void test_now_older_than_activity() {
  ConnIdle c;
  c.begin(1000);
  c.activity(2000);
  TEST_ASSERT_FALSE(tick(c, 1990));  // a `now` read before the command: no idle, no wrap
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
}

void test_millis_wrap() {
  ConnIdle c;
  c.begin(0xFFFFFFF0u);
  TEST_ASSERT_FALSE(tick(c, 0x100u));
  TEST_ASSERT_FALSE(tick(c, 0xFFFFFFF0u + 15 * S - 1));
  TEST_ASSERT_TRUE(tick(c, 0xFFFFFFF0u + 15 * S));
}

void test_begin_resets() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(tick(c, 15 * S));
  c.begin(20 * S);  // new connection in the same slot
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  TEST_ASSERT_FALSE(tick(c, 20 * S + 100));
  TEST_ASSERT_FALSE(tick(c, 20 * S + 15 * S - 1));
  TEST_ASSERT_TRUE(tick(c, 20 * S + 15 * S));
}

// The stack failed the request (not "update running", not "link gone"): not applied, asked again after 1, 2, 4, 8, 8 s.
void test_failed_request_is_retried_with_backoff() {
  ConnIdle c;
  c.begin(0);
  uint32_t t = 15 * S;
  TEST_ASSERT_TRUE(c.step(t, true, false, false));
  c.result(t, ConnResult::Failed);
  const uint32_t waits[] = {1 * S, 2 * S, 4 * S, 8 * S, 8 * S};
  for (uint32_t w : waits) {
    TEST_ASSERT_FALSE(c.step(t + 1, true, false, false));
    TEST_ASSERT_FALSE(c.step(t + w - 1, true, false, false));
    t += w;
    TEST_ASSERT_TRUE(c.step(t, true, false, false));
    TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
    c.result(t, ConnResult::Failed);
  }
  TEST_ASSERT_TRUE(c.step(t + 8 * S, true, false, false));
  c.result(t + 8 * S, ConnResult::Ok);
  TEST_ASSERT_FALSE(c.step(t + 8 * S + 100, true, false, false));
}

// The review case: Idle was applied, the step back to Normal fails, so the link would stay at 400 to 500 ms.
void test_failed_step_back_to_normal_is_asked_again() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(tick(c, 15 * S));  // Idle applied
  c.activity(20 * S);
  TEST_ASSERT_TRUE(c.step(20 * S, true, false, false));
  c.result(20 * S, ConnResult::Failed);
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  TEST_ASSERT_FALSE(c.step(20 * S + 999, true, false, false));
  TEST_ASSERT_TRUE(c.step(21 * S, true, false, false));
  c.result(21 * S, ConnResult::Ok);
  TEST_ASSERT_FALSE(c.step(21 * S + 100, true, false, false));
}

void test_busy_is_asked_every_tick_without_backoff() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(c.step(15 * S, true, false, false));
  for (uint32_t t = 15 * S; t < 16 * S; t += 100) {
    TEST_ASSERT_TRUE(c.step(t, true, false, false));
    c.result(t, ConnResult::Busy);
  }
  TEST_ASSERT_TRUE(c.step(16 * S, true, false, false));
  c.result(16 * S, ConnResult::Ok);
  TEST_ASSERT_FALSE(c.step(16 * S + 100, true, false, false));
}

void test_gone_link_is_not_asked_again() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(c.step(15 * S, true, false, false));
  c.result(15 * S, ConnResult::Gone);
  for (uint32_t t = 15 * S + 100; t < 60 * S; t += 100) TEST_ASSERT_FALSE(c.step(t, true, false, false));
}

void test_backoff_does_not_hold_back_a_new_mode() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(c.step(15 * S, true, false, false));
  c.result(15 * S, ConnResult::Failed);
  TEST_ASSERT_FALSE(c.step(15 * S + 100, true, false, false));  // Idle waits
  TEST_ASSERT_TRUE(c.step(15 * S + 200, true, true, false));    // a transfer opens: Bulk goes out at once
  TEST_ASSERT_EQUAL(ConnMode::Bulk, c.mode());
  c.result(15 * S + 200, ConnResult::Failed);
  TEST_ASSERT_FALSE(c.step(15 * S + 300, true, true, false));
  TEST_ASSERT_TRUE(c.step(15 * S + 200 + 1 * S, true, true, false));  // back-off of Bulk starts at 1 s again
}

// Idle accepted (rc 0), then a command: Normal accepted by the stack, but the link still reports 400 ms.
void test_update_event_above_normal_range_asks_again() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(tick(c, 15 * S));
  c.updated(16 * S, 320);  // the idle request took: nothing to correct
  TEST_ASSERT_FALSE(tick(c, 16 * S + 100));
  c.activity(30 * S);
  TEST_ASSERT_TRUE(tick(c, 30 * S));  // Normal requested, rc 0
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  c.updated(31 * S, 320);  // the central kept 400 ms
  TEST_ASSERT_FALSE(c.step(31 * S + 100, true, false, false));  // not at once
  TEST_ASSERT_FALSE(c.step(32 * S - 1, true, false, false));
  TEST_ASSERT_TRUE(c.step(32 * S, true, false, false));
  TEST_ASSERT_EQUAL(ConnMode::Normal, c.mode());
  c.result(32 * S, ConnResult::Ok);
  c.updated(33 * S, 40);  // 50 ms: fine
  TEST_ASSERT_FALSE(c.step(40 * S, true, false, false));
}

void test_update_event_inside_normal_range_changes_nothing() {
  ConnIdle c;
  c.begin(0);
  const uint16_t ok[] = {6, 24, 33, 40};  // the central may pick any interval of the range, or a faster one
  for (uint16_t itvl : ok) {
    c.updated(1 * S, itvl);
    TEST_ASSERT_FALSE(c.step(1 * S + 100, true, false, false));
  }
  c.updated(2 * S, 0);  // no report
  TEST_ASSERT_FALSE(c.step(2 * S + 100, true, false, false));
}

void test_update_event_ignored_when_normal_not_wanted() {
  ConnIdle c;
  c.begin(0);
  TEST_ASSERT_TRUE(tick(c, 15 * S));  // Idle wanted and requested
  c.updated(16 * S, 100);  // the central chose its own: no wish for a faster link in Idle
  c.updated(16 * S, 320);
  TEST_ASSERT_FALSE(c.step(30 * S, true, false, false));
  TEST_ASSERT_EQUAL(ConnMode::Idle, c.mode());
  c.activity(40 * S);
  TEST_ASSERT_TRUE(tick(c, 40 * S, true, true));  // Bulk wanted and requested
  c.updated(41 * S, 320);  // Bulk is not corrected either
  TEST_ASSERT_FALSE(c.step(60 * S, true, true, false));
}

void test_update_event_backoff_grows_and_a_good_event_resets_it() {
  ConnIdle c;
  c.begin(0);
  uint32_t t = 10 * S;
  c.updated(t, 320);  // wrong interval while Normal is applied: wait 1 s
  TEST_ASSERT_FALSE(c.step(t + 1 * S - 1, true, false, false));
  TEST_ASSERT_TRUE(c.step(t + 1 * S, true, false, false));
  t += 1 * S;
  c.result(t, ConnResult::Ok);
  c.updated(t + 100, 320);  // still wrong: 2 s
  TEST_ASSERT_FALSE(c.step(t + 100 + 2 * S - 1, true, false, false));
  TEST_ASSERT_TRUE(c.step(t + 100 + 2 * S, true, false, false));
  t += 100 + 2 * S;
  c.result(t, ConnResult::Ok);
  c.updated(t + 100, 32);  // it took: the next miss starts at 1 s again
  c.updated(t + 200, 320);
  TEST_ASSERT_FALSE(c.step(t + 200 + 1 * S - 1, true, false, false));
  TEST_ASSERT_TRUE(c.step(t + 200 + 1 * S, true, false, false));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_sets);
  RUN_TEST(test_idle_after_15_s_without_command);
  RUN_TEST(test_not_idle_before_authentication);
  RUN_TEST(test_command_restarts_timer_and_steps_back);
  RUN_TEST(test_activity_before_request_was_accepted_cancels_it);
  RUN_TEST(test_refused_request_is_asked_again);
  RUN_TEST(test_busy_download_holds_normal);
  RUN_TEST(test_transfer_uses_bulk_set_and_returns_to_normal_not_idle);
  RUN_TEST(test_bulk_request_retried_while_idle_update_runs);
  RUN_TEST(test_lost_authentication_goes_normal);
  RUN_TEST(test_role_without_idle_never_steps_down);
  RUN_TEST(test_now_older_than_activity);
  RUN_TEST(test_millis_wrap);
  RUN_TEST(test_begin_resets);
  RUN_TEST(test_failed_request_is_retried_with_backoff);
  RUN_TEST(test_failed_step_back_to_normal_is_asked_again);
  RUN_TEST(test_busy_is_asked_every_tick_without_backoff);
  RUN_TEST(test_gone_link_is_not_asked_again);
  RUN_TEST(test_backoff_does_not_hold_back_a_new_mode);
  RUN_TEST(test_update_event_above_normal_range_asks_again);
  RUN_TEST(test_update_event_inside_normal_range_changes_nothing);
  RUN_TEST(test_update_event_ignored_when_normal_not_wanted);
  RUN_TEST(test_update_event_backoff_grows_and_a_good_event_resets_it);
  return UNITY_END();
}
