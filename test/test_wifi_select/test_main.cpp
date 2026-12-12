#include <unity.h>

#include "wifi_select.h"

using wsel::Auth;
using wsel::Known;
using wsel::Seen;

static Known kNets[3] = {{"HomeNet", Auth::Peap}, {"Camper", Auth::Psk}, {"Phone", Auth::Psk}};

void setUp() {}
void tearDown() {}

static void test_strongest_known_wins() {
  Seen seen[] = {{"Other", -30}, {"HomeNet", -80}, {"Phone", -55}, {"Camper", -70}};
  TEST_ASSERT_EQUAL_INT(2, wsel::pickNetwork(kNets, 3, seen, 4));
}

static void test_none_visible() {
  Seen seen[] = {{"Other", -30}, {"Neighbour", -40}};
  TEST_ASSERT_EQUAL_INT(-1, wsel::pickNetwork(kNets, 3, seen, 2));
  TEST_ASSERT_EQUAL_INT(-1, wsel::pickNetwork(kNets, 3, nullptr, 0));
}

static void test_failed_networks_are_skipped() {
  Seen seen[] = {{"HomeNet", -50}, {"Camper", -60}};
  TEST_ASSERT_EQUAL_INT(0, wsel::pickNetwork(kNets, 3, seen, 2, 0));
  TEST_ASSERT_EQUAL_INT(1, wsel::pickNetwork(kNets, 3, seen, 2, 0b001));
  TEST_ASSERT_EQUAL_INT(-1, wsel::pickNetwork(kNets, 3, seen, 2, 0b011));
}

static void test_unused_slots_and_exact_match() {
  Known nets[3] = {{"HomeNet", Auth::Peap}, {"", Auth::Psk}, {nullptr, Auth::Psk}};
  Seen seen[] = {{"", -20}, {"HomeNet-guest", -30}, {"homenet", -35}};
  TEST_ASSERT_EQUAL_INT(-1, wsel::pickNetwork(nets, 3, seen, 3));  // no prefix/case match
  Seen seen2[] = {{"HomeNet", -90}};
  TEST_ASSERT_EQUAL_INT(0, wsel::pickNetwork(nets, 3, seen2, 1));
}

static void test_same_ssid_several_aps_uses_best_rssi() {
  Seen seen[] = {{"HomeNet", -85}, {"Camper", -70}, {"HomeNet", -60}};
  TEST_ASSERT_EQUAL_INT(0, wsel::pickNetwork(kNets, 3, seen, 3));
}

static void test_timeouts() {
  TEST_ASSERT_TRUE(wsel::connectTimeoutMs(Auth::Peap) > wsel::connectTimeoutMs(Auth::Psk));
  TEST_ASSERT_TRUE(wsel::connectTimeoutMs(Auth::Psk) >= 10000u);
}


static void test_backoff_peap_escalates_and_caps() {
  TEST_ASSERT_EQUAL_UINT32(0, wsel::backoffMs(Auth::Peap, 0));
  TEST_ASSERT_EQUAL_UINT32(10000, wsel::backoffMs(Auth::Peap, 1));
  TEST_ASSERT_EQUAL_UINT32(30000, wsel::backoffMs(Auth::Peap, 2));
  TEST_ASSERT_EQUAL_UINT32(60000, wsel::backoffMs(Auth::Peap, 3));
  TEST_ASSERT_EQUAL_UINT32(120000, wsel::backoffMs(Auth::Peap, 4));
  TEST_ASSERT_EQUAL_UINT32(300000, wsel::backoffMs(Auth::Peap, 5));
  TEST_ASSERT_EQUAL_UINT32(300000, wsel::backoffMs(Auth::Peap, 50));
  TEST_ASSERT_EQUAL_UINT32(300000, wsel::backoffMs(Auth::Peap, 255));
  TEST_ASSERT_TRUE(wsel::backoffMs(Auth::Psk, 1) <= wsel::backoffMs(Auth::Peap, 1));
  TEST_ASSERT_EQUAL_UINT32(60000, wsel::backoffMs(Auth::Psk, 200));
}

static void test_empty_scan_wait_escalates_and_caps() {
  TEST_ASSERT_EQUAL_UINT32(15000, wsel::emptyScanWaitMs(0));
  TEST_ASSERT_EQUAL_UINT32(15000, wsel::emptyScanWaitMs(1));
  TEST_ASSERT_EQUAL_UINT32(60000, wsel::emptyScanWaitMs(2));
  TEST_ASSERT_EQUAL_UINT32(300000, wsel::emptyScanWaitMs(3));
  TEST_ASSERT_EQUAL_UINT32(600000, wsel::emptyScanWaitMs(4));
  TEST_ASSERT_EQUAL_UINT32(600000, wsel::emptyScanWaitMs(255));
}

static void test_retry_blocks_until_backoff_ends() {
  wsel::Retry r;
  TEST_ASSERT_EQUAL_UINT8(0, r.blockedMask(1000));
  TEST_ASSERT_EQUAL_UINT32(10000, r.fail(0, Auth::Peap, 1000));
  TEST_ASSERT_EQUAL_UINT8(0b001, r.blockedMask(1000));
  TEST_ASSERT_EQUAL_UINT8(0b001, r.blockedMask(10999));
  TEST_ASSERT_EQUAL_UINT8(0, r.blockedMask(11000));
  TEST_ASSERT_EQUAL_UINT32(30000, r.fail(0, Auth::Peap, 11000));
  TEST_ASSERT_EQUAL_UINT8(2, r.failures[0]);
  // Only network 0 used and blocked: wait until its back-off ends.
  TEST_ASSERT_EQUAL_UINT32(30000, r.waitMs(0b001, 11000));
  // Network 1 never failed: free at once.
  TEST_ASSERT_EQUAL_UINT32(0, r.waitMs(0b011, 11000));
  r.ok(0);
  TEST_ASSERT_EQUAL_UINT8(0, r.blockedMask(11000));
  TEST_ASSERT_EQUAL_UINT32(10000, r.fail(0, Auth::Peap, 50000));
  r.fail(5, Auth::Peap, 0);  // out of range is ignored
}

static void test_retry_wait_picks_earliest_and_wraps() {
  wsel::Retry r;
  const uint32_t t = 0xFFFFF000u;  // millis() wrap
  r.fail(0, Auth::Peap, t);        // until t + 10 s (wrapped)
  r.fail(1, Auth::Psk, t);         // until t + 5 s
  TEST_ASSERT_EQUAL_UINT8(0b011, r.blockedMask(t + 1000));
  TEST_ASSERT_EQUAL_UINT32(5000, r.waitMs(0b011, t));
  TEST_ASSERT_EQUAL_UINT8(0b001, r.blockedMask(t + 6000));
  TEST_ASSERT_EQUAL_UINT8(0, r.blockedMask(t + 10000));
  TEST_ASSERT_TRUE(wsel::reached(5, 0xFFFFFFF0u));
  TEST_ASSERT_FALSE(wsel::reached(0xFFFFFFF0u, 5));
}

static const uint8_t kBssid[6] = {0x24, 0x6f, 0x28, 0x01, 0x02, 0x03};

static void test_ap_cache_roundtrip_and_validation() {
  wsel::ApCache c = wsel::makeApCache(0, "HomeNet", kBssid, 6);
  TEST_ASSERT_TRUE(wsel::apCacheValid(c, kNets, 3));
  wsel::ApCache bad = c;
  bad.channel = 7;  // CRC mismatch
  TEST_ASSERT_FALSE(wsel::apCacheValid(bad, kNets, 3));
  bad = c;
  bad.magic ^= 1;
  TEST_ASSERT_FALSE(wsel::apCacheValid(bad, kNets, 3));
  bad = c;
  bad.version = 2;
  bad.crc = wsel::apCacheCrc(bad);
  TEST_ASSERT_FALSE(wsel::apCacheValid(bad, kNets, 3));
  // SSID of slot 0 changed in the configuration.
  Known other[3] = {{"HomeNet2", Auth::Peap}, {"Camper", Auth::Psk}, {"Phone", Auth::Psk}};
  TEST_ASSERT_FALSE(wsel::apCacheValid(c, other, 3));
  // Index beyond the configured networks.
  wsel::ApCache c2 = wsel::makeApCache(2, "Phone", kBssid, 1);
  TEST_ASSERT_TRUE(wsel::apCacheValid(c2, kNets, 3));
  TEST_ASSERT_FALSE(wsel::apCacheValid(c2, kNets, 2));
  TEST_ASSERT_FALSE(wsel::apCacheValid(wsel::emptyApCache(), kNets, 3));
}

static void test_ap_cache_rejects_bad_fields() {
  const uint8_t zero[6] = {0};
  const uint8_t mcast[6] = {0x01, 0, 0x5e, 0, 0, 1};
  TEST_ASSERT_FALSE(wsel::apCacheValid(wsel::makeApCache(0, "HomeNet", zero, 6), kNets, 3));
  TEST_ASSERT_FALSE(wsel::apCacheValid(wsel::makeApCache(0, "HomeNet", mcast, 6), kNets, 3));
  TEST_ASSERT_FALSE(wsel::apCacheValid(wsel::makeApCache(0, "HomeNet", kBssid, 0), kNets, 3));
  TEST_ASSERT_FALSE(wsel::apCacheValid(wsel::makeApCache(0, "HomeNet", kBssid, 15), kNets, 3));
  // Random garbage (as RTC_NOINIT memory after power-on).
  wsel::ApCache g;
  memset(&g, 0xA5, sizeof g);
  TEST_ASSERT_FALSE(wsel::apCacheValid(g, kNets, 3));
}

static void test_ap_cache_same_ap_and_crc() {
  wsel::ApCache a = wsel::makeApCache(0, "HomeNet", kBssid, 6);
  wsel::ApCache b = wsel::makeApCache(0, "HomeNet", kBssid, 6);
  TEST_ASSERT_TRUE(wsel::sameAp(a, b));
  b = wsel::makeApCache(0, "HomeNet", kBssid, 11);
  TEST_ASSERT_FALSE(wsel::sameAp(a, b));
  // CRC-32 check value of "123456789".
  TEST_ASSERT_EQUAL_HEX32(0xCBF43926u, wsel::crc32("123456789", 9));
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_strongest_known_wins);
  RUN_TEST(test_none_visible);
  RUN_TEST(test_failed_networks_are_skipped);
  RUN_TEST(test_unused_slots_and_exact_match);
  RUN_TEST(test_same_ssid_several_aps_uses_best_rssi);
  RUN_TEST(test_timeouts);
  RUN_TEST(test_backoff_peap_escalates_and_caps);
  RUN_TEST(test_empty_scan_wait_escalates_and_caps);
  RUN_TEST(test_retry_blocks_until_backoff_ends);
  RUN_TEST(test_retry_wait_picks_earliest_and_wraps);
  RUN_TEST(test_ap_cache_roundtrip_and_validation);
  RUN_TEST(test_ap_cache_rejects_bad_fields);
  RUN_TEST(test_ap_cache_same_ap_and_crc);
  return UNITY_END();
}
