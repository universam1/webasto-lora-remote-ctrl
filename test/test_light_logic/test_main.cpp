#include <unity.h>

#include "light_logic.h"

using namespace wh::light;

namespace {

struct Rig {
  Controller c;
  uint32_t now = 1000;
  bool door = false, button = false;
  Rig() { c.begin(now, false); }
  void run(uint32_t ms) {
    for (uint32_t i = 0; i < ms; i += 10) {
      now += 10;
      c.tick(now, door, button);
    }
  }
  void press(uint32_t ms) {
    button = true;
    run(ms);
    button = false;
    run(60);
  }
};

void door_follows() {
  Rig r;
  r.door = true;
  r.run(3000);
  TEST_ASSERT_EQUAL(3000, r.c.level());
  r.door = false;
  r.run(3000);
  TEST_ASSERT_EQUAL(0, r.c.level());
}

void door_timeout_needs_a_new_opening() {
  Rig r;
  r.door = true;
  r.run(10 * 60000 + 3000);
  TEST_ASSERT_EQUAL(0, r.c.level());
  TEST_ASSERT_TRUE(r.c.doorBlocked());
  r.door = false;
  r.run(200);
  r.door = true;
  r.run(3000);
  TEST_ASSERT_EQUAL(3000, r.c.level());
}

void manual_overrides_the_door() {
  Rig r;
  r.press(100);
  r.door = true;
  r.run(500);
  r.door = false;
  r.run(3000);
  TEST_ASSERT_TRUE(r.c.mode() == Mode::Manual);
  r.run(120 * 60000);
  TEST_ASSERT_EQUAL(0, r.c.level());
}

void manual_off_with_open_door_stays_off() {
  Rig r;
  r.door = true;
  r.run(3000);
  r.press(100);
  r.run(3000);
  TEST_ASSERT_EQUAL(0, r.c.level());
  TEST_ASSERT_TRUE(r.c.doorBlocked());
}

void blocked_at_boot() {
  Rig r;
  r.c.begin(r.now, true);
  r.door = true;
  r.run(1000);
  TEST_ASSERT_EQUAL(0, r.c.level());
}

void double_click_is_full() {
  Rig r;
  r.press(100);
  r.press(100);
  r.run(3000);
  TEST_ASSERT_EQUAL(kLevelMax, r.c.level());
}

void slow_second_click_switches_off() {
  Rig r;
  r.press(100);
  r.run(600);
  r.press(100);
  r.run(3000);
  TEST_ASSERT_EQUAL(0, r.c.level());
}

void five_quick_clicks_ask_for_pairing() {
  Rig r;
  for (int i = 0; i < 4; ++i) r.press(100);
  TEST_ASSERT_FALSE(r.c.takePairRequest());
  r.press(100);
  TEST_ASSERT_TRUE(r.c.takePairRequest());
  TEST_ASSERT_TRUE(r.c.busy());
  r.run(2000);
  TEST_ASSERT_EQUAL(0, r.c.level());
  TEST_ASSERT_FALSE(r.c.busy());
}

void a_stuck_button_does_not_keep_the_light_awake_or_override_the_app() {
  Rig r;
  r.button = true;
  r.run(kStuckMs + 1000);
  TEST_ASSERT_FALSE(r.c.pressed());
  bool changed = false;
  const uint8_t off[] = {kSubSet, 0, 0};
  TEST_ASSERT_TRUE(command(r.c, r.now, off, sizeof off, changed));
  r.run(3000);
  TEST_ASSERT_EQUAL(0, r.c.level());
  TEST_ASSERT_FALSE(r.c.busy());
  r.button = false;
  r.run(100);
  r.press(100);
  r.run(3000);
  TEST_ASSERT_EQUAL(3000, r.c.level());
}

void hold_dims_up_then_down_and_stops_at_the_lowest_step() {
  Rig r;
  r.press(1600);
  const uint16_t up = r.c.level();
  TEST_ASSERT_TRUE(up > 1 && up < kDimKnee);
  r.press(60000);
  TEST_ASSERT_EQUAL(1, r.c.level());
  TEST_ASSERT_TRUE(r.c.mode() == Mode::Manual);
}

void the_night_window_has_its_own_levels() {
  Rig r;
  TEST_ASSERT_FALSE(r.c.night());  // clock not set
  r.c.setClock(23 * 60);
  TEST_ASSERT_TRUE(r.c.night());
  r.door = true;
  r.run(3000);
  TEST_ASSERT_EQUAL(1500, r.c.level());
  r.door = false;
  r.run(3000);
  TEST_ASSERT_TRUE(set(r.c.settings, kNightCampLevel, 500));
  r.press(100);
  r.run(3000);
  TEST_ASSERT_EQUAL(500, r.c.level());
  Settings s;
  TEST_ASSERT_TRUE(inNight(s, 22 * 60));
  TEST_ASSERT_TRUE(inNight(s, 0));
  TEST_ASSERT_FALSE(inNight(s, 7 * 60));
  TEST_ASSERT_FALSE(inNight(s, 12 * 60));
  TEST_ASSERT_TRUE(set(s, kNightStartMin, 7 * 60));
  TEST_ASSERT_FALSE(inNight(s, 7 * 60));  // start == end: off
}

void the_clock_command_is_checked() {
  uint32_t t = 0;
  const uint8_t ok[] = {kSubClock, 0x00, 0xF1, 0x53, 0x65};  // 1700000000
  TEST_ASSERT_TRUE(parseClock(ok, sizeof ok, t));
  TEST_ASSERT_EQUAL_UINT32(1700000000u, t);
  TEST_ASSERT_FALSE(parseClock(ok, sizeof ok - 1, t));
  const uint8_t early[] = {kSubClock, 1, 0, 0, 0};
  TEST_ASSERT_FALSE(parseClock(early, sizeof early, t));
}

uint32_t total(const uint32_t* w, size_t n, uint32_t& high) {
  uint32_t sum = 0;
  high = 0;
  for (size_t i = 0; i < n; ++i)
    for (int k = 0; k < 2; ++k) {
      const uint32_t h = (w[i] >> (16 * k)) & 0xFFFF;
      TEST_ASSERT_NOT_EQUAL(0, h & 0x7FFF);
      sum += h & 0x7FFF;
      if (h & 0x8000) high += h & 0x7FFF;
    }
  return sum;
}

void pulse_curve_is_monotonic_and_its_rate_stays_in_range() {
  Settings s;
  const uint32_t base = kTickHz / get(s, kPulseHz);
  double last = 0;
  for (uint32_t l = 1; l <= kLevelMax; ++l) {
    const Pulse p = pulse((uint16_t)l, s);
    const double d = (double)p.high / p.period;
    TEST_ASSERT_TRUE(d >= last * 0.9999);
    TEST_ASSERT_TRUE(p.period <= base + 1 && p.period >= base / 2);
    last = d;
  }
  TEST_ASSERT_TRUE(last == 1.0);
}

void symbols_add_up_to_the_period() {
  Settings s;
  TEST_ASSERT_TRUE(set(s, kPulseHz, 100));
  const uint16_t levels[] = {0, 1, 500, 5000, 9999, 10000};
  for (uint16_t l : levels) {
    const Pulse p = pulse(l, s);
    uint32_t w[kMaxSymbols], high = 0;
    const size_t n = symbols(p, w);
    TEST_ASSERT_EQUAL(p.period, total(w, n, high));
    TEST_ASSERT_EQUAL(p.high, high);
  }
}

void commands_and_settings_are_checked() {
  Rig r;
  bool changed = false;
  const uint8_t bad[] = {kSubConfig, kPulseHz, 50, 0};
  TEST_ASSERT_FALSE(command(r.c, r.now, bad, sizeof bad, changed));
  const uint8_t ok[] = {kSubConfig, kPulseHz, 200, 0};
  TEST_ASSERT_TRUE(command(r.c, r.now, ok, sizeof ok, changed));
  TEST_ASSERT_TRUE(changed);
  TEST_ASSERT_EQUAL(200, get(r.c.settings, kPulseHz));
  const uint8_t level[] = {kSubSet, 0x11, 0x27};  // 10001
  TEST_ASSERT_FALSE(command(r.c, r.now, level, sizeof level, changed));
}

}  // namespace

void setUp() {}
void tearDown() {}

int main() {
  UNITY_BEGIN();
  RUN_TEST(door_follows);
  RUN_TEST(door_timeout_needs_a_new_opening);
  RUN_TEST(manual_overrides_the_door);
  RUN_TEST(manual_off_with_open_door_stays_off);
  RUN_TEST(blocked_at_boot);
  RUN_TEST(double_click_is_full);
  RUN_TEST(a_stuck_button_does_not_keep_the_light_awake_or_override_the_app);
  RUN_TEST(five_quick_clicks_ask_for_pairing);
  RUN_TEST(slow_second_click_switches_off);
  RUN_TEST(hold_dims_up_then_down_and_stops_at_the_lowest_step);
  RUN_TEST(pulse_curve_is_monotonic_and_its_rate_stays_in_range);
  RUN_TEST(symbols_add_up_to_the_period);
  RUN_TEST(commands_and_settings_are_checked);
  RUN_TEST(the_night_window_has_its_own_levels);
  RUN_TEST(the_clock_command_is_checked);
  return UNITY_END();
}
