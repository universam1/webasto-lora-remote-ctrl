#include <unity.h>
#include <string.h>
#include "bap_demo.h"

using namespace wh;

void setUp() {}
void tearDown() {}

void test_status_page_text() {
  BapDemo d;
  d.v.interior_dC = 215;
  d.v.target_dC = 220;
  d.v.phase = 1;
  d.v.remainingMin = 42;
  BapCell c[BapFsg::kMaxCells];
  TEST_ASSERT_EQUAL_UINT8(4, d.build(c));
  TEST_ASSERT_EQUAL_STRING("Heizt", c[0].text);
  TEST_ASSERT_EQUAL_STRING("21.5 C", c[1].text);
  TEST_ASSERT_EQUAL_STRING("Soll 22.0", c[2].text);
  TEST_ASSERT_EQUAL_STRING("42 min", c[3].text);
  d.v.phase = 0;
  d.build(c);
  TEST_ASSERT_EQUAL_STRING("KW 54.0", c[3].text);
}

void test_negative_temperature() {
  BapDemo d;
  d.v.interior_dC = -35;
  BapCell c[BapFsg::kMaxCells];
  d.build(c);
  TEST_ASSERT_EQUAL_STRING("-3.5 C", c[1].text);
}

void test_pages_wrap() {
  BapDemo d;
  TEST_ASSERT_TRUE(d.onKey(bap::KeyRight));
  TEST_ASSERT_EQUAL_UINT8(1, d.page());
  d.onKey(bap::KeyRight);
  d.onKey(bap::KeyRight);
  TEST_ASSERT_EQUAL_UINT8(0, d.page());
  d.onKey(bap::KeyLeft);
  TEST_ASSERT_EQUAL_UINT8(BapDemo::kPages - 1, d.page());
  d.onKey(bap::KeyBack);
  TEST_ASSERT_EQUAL_UINT8(0, d.page());
}

void test_menu_focus_and_checkbox() {
  BapDemo d;
  d.onKey(bap::KeyRight);  // menu
  BapCell c[BapFsg::kMaxCells];
  d.build(c);
  TEST_ASSERT_TRUE(c[0].attr & bap::kAttrFocused);
  d.onKey(bap::KeyDown);
  d.onKey(bap::KeyDown);
  TEST_ASSERT_EQUAL_UINT8(2, d.focus());
  TEST_ASSERT_TRUE(d.onKey(bap::KeyOk));
  TEST_ASSERT_TRUE(d.climateOn);
  d.build(c);
  TEST_ASSERT_EQUAL_UINT8(bap::kTypeCheckBox, c[2].type);
  TEST_ASSERT_TRUE(c[2].attr & bap::kAttrActivated);
  TEST_ASSERT_TRUE(c[2].attr & bap::kAttrFocused);
  d.onKey(bap::KeyUp);
  d.onKey(bap::KeyUp);
  d.onKey(bap::KeyUp);  // wraps to the last item
  TEST_ASSERT_EQUAL_UINT8(5, d.focus());
}

void test_radio_buttons_exclusive() {
  BapDemo d;
  d.onKey(bap::KeyRight);
  for (int i = 0; i < 4; i++) d.onKey(bap::KeyDown);
  d.onKey(bap::KeyOk);  // "Normal"
  TEST_ASSERT_EQUAL_UINT8(1, d.mode);
  BapCell c[BapFsg::kMaxCells];
  d.build(c);
  TEST_ASSERT_FALSE(c[3].attr & bap::kAttrActivated);
  TEST_ASSERT_TRUE(c[4].attr & bap::kAttrActivated);
}

void test_status_page_ignores_up_down() {
  BapDemo d;
  TEST_ASSERT_FALSE(d.onKey(bap::KeyUp));
  TEST_ASSERT_FALSE(d.onKey(bap::KeyDown));
  TEST_ASSERT_FALSE(d.onKey(bap::KeyOk));
}

// The demo feeds the FSG: cells arrive in the right order after a key press
void test_demo_drives_fsg() {
  BapFsg f;
  BapDemo d;
  f.begin(0);
  BapCell c[BapFsg::kMaxCells];
  f.setCells(c, d.build(c));
  TEST_ASSERT_TRUE(d.onKey(bap::KeyRight));
  f.setCells(c, d.build(c));
  BapCan out;
  uint32_t t = 0;
  uint32_t frames = 0;
  while (f.poll(t, out) || t < 2000) {
    t += 30;
    if (out.dlc) frames++;
    if (t > 5000) break;
  }
  TEST_ASSERT_TRUE(frames > 3);
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_status_page_text);
  RUN_TEST(test_negative_temperature);
  RUN_TEST(test_pages_wrap);
  RUN_TEST(test_menu_focus_and_checkbox);
  RUN_TEST(test_radio_buttons_exclusive);
  RUN_TEST(test_status_page_ignores_up_down);
  RUN_TEST(test_demo_drives_fsg);
  return UNITY_END();
}
