#include <unity.h>
#include <string.h>

#include "victron_adv.h"

using namespace wvic;

void setUp() {}
void tearDown() {}

// Vector of keshavdv/victron-ble tests/test_solar_charger.py (test_end_to_end_parse, BlueSolar MPPT 75/15),
// company id 02E1 prepended: expects state 4, 13.88 V, 1.4 A, yield 30 Wh, 19 W, load 0.
static const uint8_t kKey[16] = {0xad, 0xec, 0xcb, 0x94, 0x73, 0x95, 0x80, 0x1a,
                                 0x4d, 0xd4, 0x5a, 0x2e, 0xaa, 0x44, 0xbf, 0x17};
static const uint8_t kAdv[] = {0xe1, 0x02, 0x10, 0x02, 0x42, 0xa0, 0x01, 0x62, 0x07, 0xad, 0xce, 0xb3, 0x7b, 0x60,
                               0x5d, 0x7e, 0x0e, 0xe2, 0x1b, 0x24, 0xdf, 0x5c};
// AES-128-ECB(kKey, 62 07 00 ... 00), computed with openssl. Pins the counter block layout.
static const uint8_t kKeystream[16] = {0xca, 0xb3, 0x17, 0x65, 0x53, 0x7e, 0x0d, 0xe2,
                                       0x08, 0x24, 0xdf, 0xa2, 0x44, 0x9e, 0xc4, 0x6d};

static int g_aesCalls;
static bool fakeAes(const uint8_t key[16], const uint8_t in[16], uint8_t out[16]) {
  g_aesCalls++;
  uint8_t expect[16] = {0x62, 0x07};
  if (memcmp(key, kKey, 16) != 0 || memcmp(in, expect, 16) != 0) return false;
  memcpy(out, kKeystream, 16);
  return true;
}

void test_decodes_published_vector() {
  Solar s;
  g_aesCalls = 0;
  TEST_ASSERT_EQUAL((int)Result::Ok, (int)decodeSolar(kKey, kAdv, sizeof kAdv, fakeAes, s));
  TEST_ASSERT_EQUAL(1, g_aesCalls);
  TEST_ASSERT_EQUAL(4, s.state);
  TEST_ASSERT_EQUAL(0, s.error);
  TEST_ASSERT_EQUAL(13880, s.board_mV);
  TEST_ASSERT_TRUE(s.currentValid);
  TEST_ASSERT_EQUAL(14, s.current_dA);
  TEST_ASSERT_TRUE(s.yieldValid);
  TEST_ASSERT_EQUAL(30, s.yield_Wh);
  TEST_ASSERT_TRUE(s.pvValid);
  TEST_ASSERT_EQUAL(19, s.pv_W);
  TEST_ASSERT_TRUE(s.loadValid);  // bytes 10..11 decrypt to 00 FE: 9 bit load current 0
  TEST_ASSERT_EQUAL(0, s.load_dA);
}

void test_key_byte_mismatch_is_rejected_before_crypto() {
  uint8_t key[16];
  memcpy(key, kKey, 16);
  key[0] ^= 1;
  Solar s;
  g_aesCalls = 0;
  TEST_ASSERT_EQUAL((int)Result::KeyMismatch, (int)decodeSolar(key, kAdv, sizeof kAdv, fakeAes, s));
  TEST_ASSERT_EQUAL(0, g_aesCalls);
}

void test_wrong_key_with_same_first_byte_is_not_plausible_or_fails() {
  // The first byte matches by chance (1 in 256): the decrypted data is noise and the aes stub fails on the key.
  uint8_t key[16];
  memcpy(key, kKey, 16);
  key[5] ^= 0x40;
  Solar s;
  TEST_ASSERT_NOT_EQUAL((int)Result::Ok, (int)decodeSolar(key, kAdv, sizeof kAdv, fakeAes, s));
}

void test_other_records_and_short_data_are_rejected() {
  Solar s;
  uint8_t m[sizeof kAdv];
  memcpy(m, kAdv, sizeof m);
  m[6] = 0x02;  // battery monitor
  TEST_ASSERT_EQUAL((int)Result::WrongRecord, (int)decodeSolar(kKey, m, sizeof m, fakeAes, s));
  memcpy(m, kAdv, sizeof m);
  m[0] = 0x4c;  // other company
  TEST_ASSERT_EQUAL((int)Result::NotVictron, (int)decodeSolar(kKey, m, sizeof m, fakeAes, s));
  memcpy(m, kAdv, sizeof m);
  m[2] = 0x11;
  TEST_ASSERT_EQUAL((int)Result::NotVictron, (int)decodeSolar(kKey, m, sizeof m, fakeAes, s));
  TEST_ASSERT_EQUAL((int)Result::TooShort, (int)decodeSolar(kKey, kAdv, 9, fakeAes, s));
  TEST_ASSERT_EQUAL((int)Result::TooShort, (int)decodeSolar(kKey, kAdv, sizeof kAdv - 1, fakeAes, s));
  TEST_ASSERT_EQUAL((int)Result::TooShort, (int)decodeSolar(nullptr, kAdv, sizeof kAdv, fakeAes, s));
}

static bool failAes(const uint8_t*, const uint8_t*, uint8_t*) { return false; }

void test_crypto_failure_is_reported() {
  Solar s;
  TEST_ASSERT_EQUAL((int)Result::CryptoFail, (int)decodeSolar(kKey, kAdv, sizeof kAdv, failAes, s));
}

// Keystream that turns the ciphertext into a chosen plaintext: lets the test set every field.
static uint8_t g_plain[12];
static bool plainAes(const uint8_t*, const uint8_t*, uint8_t out[16]) {
  for (int i = 0; i < 16; ++i) out[i] = i < 12 ? (uint8_t)(g_plain[i] ^ kAdv[10 + i]) : 0;
  return true;
}

void test_not_available_values_and_implausible_voltage() {
  Solar s;
  const uint8_t na[12] = {5, 0, 0x6c, 0x05, 0xff, 0x7f, 0xff, 0xff, 0xff, 0xff, 0xff, 0x01};
  memcpy(g_plain, na, 12);
  TEST_ASSERT_EQUAL((int)Result::Ok, (int)decodeSolar(kKey, kAdv, sizeof kAdv, plainAes, s));
  TEST_ASSERT_FALSE(s.currentValid);
  TEST_ASSERT_FALSE(s.yieldValid);
  TEST_ASSERT_FALSE(s.pvValid);
  TEST_ASSERT_EQUAL(13880, s.board_mV);

  const uint8_t vna[12] = {5, 0, 0xff, 0x7f, 0, 0, 0, 0, 0, 0, 0, 0};  // voltage not available
  memcpy(g_plain, vna, 12);
  TEST_ASSERT_EQUAL((int)Result::Implausible, (int)decodeSolar(kKey, kAdv, sizeof kAdv, plainAes, s));
  const uint8_t v0[12] = {5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
  memcpy(g_plain, v0, 12);
  TEST_ASSERT_EQUAL((int)Result::Implausible, (int)decodeSolar(kKey, kAdv, sizeof kAdv, plainAes, s));
}

void test_negative_current_and_large_values() {
  Solar s;
  const uint8_t d[12] = {3, 2, 0xb0, 0x04, 0xf2, 0xff, 0xe8, 0x03, 0x2c, 0x01, 0, 0};  // 12.00 V, -1.4 A, 100 kWh?
  memcpy(g_plain, d, 12);
  TEST_ASSERT_EQUAL((int)Result::Ok, (int)decodeSolar(kKey, kAdv, sizeof kAdv, plainAes, s));
  TEST_ASSERT_EQUAL(3, s.state);
  TEST_ASSERT_EQUAL(2, s.error);
  TEST_ASSERT_EQUAL(12000, s.board_mV);
  TEST_ASSERT_EQUAL(-14, s.current_dA);
  TEST_ASSERT_EQUAL(10000, s.yield_Wh);  // raw 1000 * 10 Wh
  TEST_ASSERT_EQUAL(300, s.pv_W);
}

void test_candidate_filter() {
  TEST_ASSERT_TRUE(candidate(kAdv, sizeof kAdv, 0xad));
  TEST_ASSERT_FALSE(candidate(kAdv, sizeof kAdv, 0xae));
  TEST_ASSERT_FALSE(candidate(kAdv, 10, 0xad));
  TEST_ASSERT_FALSE(candidate(nullptr, 0, 0xad));
  uint8_t big[40];
  memset(big, 0, sizeof big);
  memcpy(big, kAdv, sizeof kAdv);
  TEST_ASSERT_FALSE(candidate(big, sizeof big, 0xad));  // longer than a single block record
}

void test_find_mfg_in_raw_advertisement() {
  // flags, then manufacturer data (length 23 = type + 22), then a name that must not matter
  uint8_t adv[3 + 1 + 1 + sizeof kAdv + 4];
  size_t n = 0;
  adv[n++] = 2;
  adv[n++] = 0x01;
  adv[n++] = 0x06;
  adv[n++] = (uint8_t)(1 + sizeof kAdv);
  adv[n++] = 0xFF;
  memcpy(adv + n, kAdv, sizeof kAdv);
  n += sizeof kAdv;
  adv[n++] = 3;
  adv[n++] = 0x09;
  adv[n++] = 'a';
  adv[n++] = 'b';
  const uint8_t* m = nullptr;
  size_t ml = 0;
  TEST_ASSERT_TRUE(findMfg(adv, n, m, ml));
  TEST_ASSERT_EQUAL(sizeof kAdv, ml);
  TEST_ASSERT_EQUAL_MEMORY(kAdv, m, sizeof kAdv);

  adv[3] = 200;  // length beyond the buffer: no read past the end
  TEST_ASSERT_FALSE(findMfg(adv, n, m, ml));
  const uint8_t none[] = {2, 0x01, 0x06};
  TEST_ASSERT_FALSE(findMfg(none, sizeof none, m, ml));
  const uint8_t zero[] = {0, 0, 0};
  TEST_ASSERT_FALSE(findMfg(zero, sizeof zero, m, ml));
  TEST_ASSERT_FALSE(findMfg(nullptr, 0, m, ml));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_decodes_published_vector);
  RUN_TEST(test_key_byte_mismatch_is_rejected_before_crypto);
  RUN_TEST(test_wrong_key_with_same_first_byte_is_not_plausible_or_fails);
  RUN_TEST(test_other_records_and_short_data_are_rejected);
  RUN_TEST(test_crypto_failure_is_reported);
  RUN_TEST(test_not_available_values_and_implausible_voltage);
  RUN_TEST(test_negative_current_and_large_values);
  RUN_TEST(test_candidate_filter);
  RUN_TEST(test_find_mfg_in_raw_advertisement);
  return UNITY_END();
}
