#include <unity.h>

#include "prov.h"

using namespace wprov;

void setUp() {}
void tearDown() {}

void test_code_uses_the_readable_alphabet() {
  uint8_t rnd[kCodeLen];
  for (size_t i = 0; i < kCodeLen; ++i) rnd[i] = (uint8_t)(i * 37 + 5);
  char code[kCodeLen + 1];
  makeCode(rnd, code);
  TEST_ASSERT_EQUAL(kCodeLen, strlen(code));
  for (size_t i = 0; i < kCodeLen; ++i) TEST_ASSERT_NULL(strchr("01IO", code[i]));
  for (int b = 0; b < 256; ++b) {  // every byte value maps to an allowed character
    uint8_t r8[kCodeLen];
    memset(r8, b, sizeof r8);
    makeCode(r8, code);
    TEST_ASSERT_NOT_NULL(strchr("ABCDEFGHJKLMNPQRSTUVWXYZ23456789", code[0]));
  }
}

void test_window_opens_and_expires_wrap_safe() {
  Window w;
  TEST_ASSERT_FALSE(w.isOpen(100));
  w.open(0xFFFFFF00u);
  TEST_ASSERT_TRUE(w.isOpen(0xFFFFFF00u + 1000));
  TEST_ASSERT_TRUE(w.isOpen(0xFFFFFF00u + kWindowMs - 1));  // across the 32 bit wrap
  TEST_ASSERT_FALSE(w.isOpen(0xFFFFFF00u + kWindowMs));
  TEST_ASSERT_FALSE(w.isOpen(0xFFFFFF00u + 1000));  // once expired it stays closed
}

void test_window_close_and_remaining() {
  Window w;
  w.open(1000);
  TEST_ASSERT_EQUAL_UINT32(kWindowMs - 500, w.remainingMs(1500));
  w.close();
  TEST_ASSERT_FALSE(w.isOpen(1500));
  TEST_ASSERT_EQUAL_UINT32(0, w.remainingMs(1500));
}

void test_parse_key_checks_length_and_zero() {
  uint8_t k[16], out[16];
  for (int i = 0; i < 16; ++i) k[i] = (uint8_t)(i + 1);
  TEST_ASSERT_TRUE(parseKey(k, 16, 16, out));
  TEST_ASSERT_EQUAL_MEMORY(k, out, 16);
  TEST_ASSERT_FALSE(parseKey(k, 15, 16, out));
  TEST_ASSERT_FALSE(parseKey(k, 16, 32, out));
  uint8_t z[16] = {0};
  TEST_ASSERT_FALSE(parseKey(z, 16, 16, out));
  TEST_ASSERT_FALSE(parseKey(nullptr, 16, 16, out));
}

static size_t putStr(uint8_t* b, size_t i, const char* s) {
  const size_t n = strlen(s);
  b[i++] = (uint8_t)n;
  memcpy(b + i, s, n);
  return i + n;
}

void test_apply_wifi_sets_one_slot_and_keeps_the_rest() {
  wsec::NetRecord r;
  memset(&r, 0, sizeof r);
  wsec::setStr(r.wifi[0].ssid, sizeof r.wifi[0].ssid, "corp");
  wsec::finalizeNetRecord(r);
  uint8_t b[200];
  size_t i = 0;
  b[i++] = 1;  // slot
  i = putStr(b, i, "camper");
  i = putStr(b, i, "");
  i = putStr(b, i, "pw123456");
  i = putStr(b, i, "");
  TEST_ASSERT_TRUE(applyWifi(r, b, i));
  TEST_ASSERT_EQUAL_STRING("camper", r.wifi[1].ssid);
  TEST_ASSERT_EQUAL_STRING("pw123456", r.wifi[1].password);
  TEST_ASSERT_EQUAL_STRING("corp", r.wifi[0].ssid);
  TEST_ASSERT_TRUE(wsec::netRecordValid(r));
}

void test_apply_wifi_rejects_bad_input_and_leaves_the_record() {
  wsec::NetRecord r;
  memset(&r, 0, sizeof r);
  wsec::finalizeNetRecord(r);
  const uint32_t crc = r.crc;
  uint8_t b[200];
  size_t i = 0;
  b[i++] = 3;  // slot out of range
  i = putStr(b, i, "x");
  i = putStr(b, i, "");
  i = putStr(b, i, "");
  i = putStr(b, i, "");
  TEST_ASSERT_FALSE(applyWifi(r, b, i));
  b[0] = 0;
  TEST_ASSERT_FALSE(applyWifi(r, b, i - 1));      // truncated
  TEST_ASSERT_FALSE(applyWifi(r, b, i + 1));      // trailing byte
  b[1] = 60;                                      // ssid longer than the 32 characters of a WiFi name
  TEST_ASSERT_FALSE(applyWifi(r, b, i));
  TEST_ASSERT_EQUAL_UINT32(crc, r.crc);
}

void test_apply_mqtt() {
  wsec::NetRecord r;
  memset(&r, 0, sizeof r);
  uint8_t b[200];
  size_t i = 0;
  b[i++] = 0x5B;  // 1883 = 0x075B
  b[i++] = 0x07;
  i = putStr(b, i, "10.0.0.5");
  i = putStr(b, i, "ha");
  i = putStr(b, i, "geheim");
  TEST_ASSERT_TRUE(applyMqtt(r, b, i));
  TEST_ASSERT_EQUAL_UINT16(1883, r.mqttPort);
  TEST_ASSERT_EQUAL_STRING("10.0.0.5", r.broker);
  TEST_ASSERT_EQUAL_STRING("ha", r.mqttUser);
  TEST_ASSERT_TRUE(wsec::netRecordValid(r));
  b[0] = b[1] = 0;  // port 0
  TEST_ASSERT_FALSE(applyMqtt(r, b, i));
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_code_uses_the_readable_alphabet);
  RUN_TEST(test_window_opens_and_expires_wrap_safe);
  RUN_TEST(test_window_close_and_remaining);
  RUN_TEST(test_parse_key_checks_length_and_zero);
  RUN_TEST(test_apply_wifi_sets_one_slot_and_keeps_the_rest);
  RUN_TEST(test_apply_wifi_rejects_bad_input_and_leaves_the_record);
  RUN_TEST(test_apply_mqtt);
  return UNITY_END();
}
