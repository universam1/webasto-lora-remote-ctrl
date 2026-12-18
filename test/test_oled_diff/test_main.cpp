#include <unity.h>

#include "oled_diff.h"

void setUp() {}
void tearDown() {}

static uint8_t frame[8 * 128];
static uint8_t shadow[8 * 128];

void test_unchanged_frame_sends_nothing() {
  memset(frame, 0x5A, sizeof frame);
  memcpy(shadow, frame, sizeof frame);
  uint8_t first = 99, last = 99;
  TEST_ASSERT_FALSE(wh::frameChangedRows(frame, shadow, 8, 128, first, last));
  TEST_ASSERT_EQUAL_UINT8(99, first);
}

void test_changed_rows_span_and_shadow_updated() {
  memset(frame, 0, sizeof frame);
  memset(shadow, 0, sizeof shadow);
  frame[2 * 128 + 5] = 1;
  frame[5 * 128 + 127] = 1;
  uint8_t first = 0, last = 0;
  TEST_ASSERT_TRUE(wh::frameChangedRows(frame, shadow, 8, 128, first, last));
  TEST_ASSERT_EQUAL_UINT8(2, first);
  TEST_ASSERT_EQUAL_UINT8(5, last);
  TEST_ASSERT_EQUAL_MEMORY(frame, shadow, sizeof frame);
  TEST_ASSERT_FALSE(wh::frameChangedRows(frame, shadow, 8, 128, first, last));  // second send: nothing new
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_unchanged_frame_sends_nothing);
  RUN_TEST(test_changed_rows_span_and_shadow_updated);
  return UNITY_END();
}
