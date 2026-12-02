#include <unity.h>

#include "secrets_codec.h"

using namespace wsec;

void setUp() {}
void tearDown() {}

static void fill(uint8_t* k, size_t n) {
  for (size_t i = 0; i < n; ++i) k[i] = (uint8_t)(i + 1);
}

void test_key_roundtrip_both_lengths() {
  uint8_t lora[16], ble[32];
  fill(lora, sizeof lora);
  fill(ble, sizeof ble);
  const KeyRecord a = makeKeyRecord(lora, 16);
  const KeyRecord b = makeKeyRecord(ble, 32);
  TEST_ASSERT_TRUE(keyRecordValid(a, 16));
  TEST_ASSERT_TRUE(keyRecordValid(b, 32));
  TEST_ASSERT_EQUAL_MEMORY(lora, a.key, 16);
  TEST_ASSERT_EQUAL_MEMORY(ble, b.key, 32);
}

void test_key_record_for_the_wrong_length_is_refused() {
  uint8_t k[32];
  fill(k, sizeof k);
  TEST_ASSERT_FALSE(keyRecordValid(makeKeyRecord(k, 16), 32));
  TEST_ASSERT_FALSE(keyRecordValid(makeKeyRecord(k, 32), 16));
  TEST_ASSERT_FALSE(keyRecordValid(makeKeyRecord(k, 7), 16));  // bad length gives an empty record
  TEST_ASSERT_FALSE(keyRecordValid(makeKeyRecord(nullptr, 16), 16));
}

void test_key_record_detects_corruption() {
  uint8_t k[16];
  fill(k, sizeof k);
  KeyRecord r = makeKeyRecord(k, 16);
  r.key[3] ^= 1;
  TEST_ASSERT_FALSE(keyRecordValid(r, 16));
  r = makeKeyRecord(k, 16);
  r.version++;
  TEST_ASSERT_FALSE(keyRecordValid(r, 16));
  r = makeKeyRecord(k, 16);
  r.magic ^= 1;
  TEST_ASSERT_FALSE(keyRecordValid(r, 16));
}

void test_all_zero_and_erased_flash_are_refused() {
  uint8_t zero[16] = {0};
  TEST_ASSERT_FALSE(keyRecordValid(makeKeyRecord(zero, 16), 16));
  KeyRecord erased;
  memset(&erased, 0xFF, sizeof erased);
  TEST_ASSERT_FALSE(keyRecordValid(erased, 16));
  TEST_ASSERT_FALSE(keyRecordValid(erased, 32));
}

static NetRecord sampleNet() {
  NetRecord r;
  memset(&r, 0, sizeof r);
  TEST_ASSERT_TRUE(setStr(r.wifi[0].ssid, sizeof r.wifi[0].ssid, "corp"));
  TEST_ASSERT_TRUE(setStr(r.wifi[0].user, sizeof r.wifi[0].user, "alice"));
  TEST_ASSERT_TRUE(setStr(r.wifi[1].ssid, sizeof r.wifi[1].ssid, "camper"));
  TEST_ASSERT_TRUE(setStr(r.wifi[1].password, sizeof r.wifi[1].password, "secret"));
  TEST_ASSERT_TRUE(setStr(r.broker, sizeof r.broker, "10.0.0.5"));
  r.mqttPort = 1883;
  finalizeNetRecord(r);
  return r;
}

void test_net_record_roundtrip_and_corruption() {
  NetRecord r = sampleNet();
  TEST_ASSERT_TRUE(netRecordValid(r));
  TEST_ASSERT_EQUAL_STRING("camper", r.wifi[1].ssid);
  r.wifi[1].password[0] ^= 1;
  TEST_ASSERT_FALSE(netRecordValid(r));
}

void test_net_record_needs_terminated_strings() {
  NetRecord r = sampleNet();
  memset(r.broker, 'a', sizeof r.broker);  // no NUL inside the array
  r.crc = netRecordCrc(r);                 // checksum is right, the content is not
  TEST_ASSERT_FALSE(netRecordValid(r));
}

void test_erased_flash_is_no_net_record() {
  NetRecord r;
  memset(&r, 0xFF, sizeof r);
  TEST_ASSERT_FALSE(netRecordValid(r));
  memset(&r, 0, sizeof r);
  TEST_ASSERT_FALSE(netRecordValid(r));
}

void test_set_str_reports_truncation() {
  char d[5];
  TEST_ASSERT_TRUE(setStr(d, sizeof d, "abcd"));
  TEST_ASSERT_EQUAL_STRING("abcd", d);
  TEST_ASSERT_FALSE(setStr(d, sizeof d, "abcde"));
  TEST_ASSERT_EQUAL_STRING("abcd", d);
  TEST_ASSERT_TRUE(setStr(d, sizeof d, nullptr));
  TEST_ASSERT_EQUAL_STRING("", d);
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_key_roundtrip_both_lengths);
  RUN_TEST(test_key_record_for_the_wrong_length_is_refused);
  RUN_TEST(test_key_record_detects_corruption);
  RUN_TEST(test_all_zero_and_erased_flash_are_refused);
  RUN_TEST(test_net_record_roundtrip_and_corruption);
  RUN_TEST(test_net_record_needs_terminated_strings);
  RUN_TEST(test_erased_flash_is_no_net_record);
  RUN_TEST(test_set_str_reports_truncation);
  return UNITY_END();
}
