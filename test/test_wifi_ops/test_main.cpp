#include <unity.h>

#include "wifi_ops.h"

using namespace wh;

void setUp() {}
void tearDown() {}

void test_ops_that_need_wifi() {
  TEST_ASSERT_TRUE(bleOpNeedsWifi(ble::OP_UPDATE));
  TEST_ASSERT_TRUE(bleOpNeedsWifi(ble::OP_NET_SET));
  TEST_ASSERT_TRUE(bleOpNeedsWifi(ble::OP_NET_COMMIT));
  TEST_ASSERT_EQUAL_HEX8(0x33, ble::OP_UPDATE);
  TEST_ASSERT_EQUAL_HEX8(0x34, ble::OP_NET_SET);
  TEST_ASSERT_EQUAL_HEX8(0x35, ble::OP_NET_COMMIT);
}

void test_other_ops_do_not_need_wifi() {
  for (unsigned op = 0; op < 256; ++op) {
    if (op == 0x33 || op == 0x34 || op == 0x35) continue;
    TEST_ASSERT_FALSE_MESSAGE(bleOpNeedsWifi((uint8_t)op), "only 0x33, 0x34 and 0x35 need WiFi");
  }
  TEST_ASSERT_FALSE(bleOpNeedsWifi(ble::OP_PROV_SET));  // the setup window stays for the keys
  TEST_ASSERT_FALSE(bleOpNeedsWifi(ble::OP_PROV_COMMIT));
  TEST_ASSERT_FALSE(bleOpNeedsWifi(ble::OP_TIME_SET));  // the clock comes from the phone
  TEST_ASSERT_FALSE(bleOpNeedsWifi(ble::OP_VICTRON_SET));
}

void test_build_without_wifi_refuses_those_ops_only() {
  TEST_ASSERT_FALSE(bleOpSupported(ble::OP_UPDATE, false));
  TEST_ASSERT_FALSE(bleOpSupported(ble::OP_NET_SET, false));
  TEST_ASSERT_FALSE(bleOpSupported(ble::OP_NET_COMMIT, false));
  TEST_ASSERT_TRUE(bleOpSupported(ble::OP_PROV_SET, false));
  TEST_ASSERT_TRUE(bleOpSupported(ble::OP_TIME_SET, false));
  TEST_ASSERT_TRUE(bleOpSupported(ble::OP_BULK, false));
}

void test_build_with_wifi_refuses_nothing() {
  for (unsigned op = 0; op < 256; ++op) TEST_ASSERT_TRUE(bleOpSupported((uint8_t)op, true));
  for (unsigned t = 0; t < 256; ++t) TEST_ASSERT_TRUE(provTypeSupported((uint8_t)t, true));
}

void test_prov_types() {
  TEST_ASSERT_TRUE(provTypeNeedsWifi(wprov::TypeWifi));
  TEST_ASSERT_TRUE(provTypeNeedsWifi(wprov::TypeMqtt));
  TEST_ASSERT_FALSE(provTypeNeedsWifi(wprov::TypeLora));
  TEST_ASSERT_FALSE(provTypeNeedsWifi(wprov::TypeBle));
  TEST_ASSERT_FALSE(provTypeSupported(wprov::TypeWifi, false));
  TEST_ASSERT_FALSE(provTypeSupported(wprov::TypeMqtt, false));
  TEST_ASSERT_TRUE(provTypeSupported(wprov::TypeLora, false));
  TEST_ASSERT_TRUE(provTypeSupported(wprov::TypeBle, false));
}

void test_default_follows_the_build_flag() {
#ifdef WEBASTO_NO_WIFI
  TEST_ASSERT_FALSE(kWifiBuild);
#else
  TEST_ASSERT_TRUE(kWifiBuild);
#endif
  TEST_ASSERT_EQUAL(kWifiBuild, bleOpSupported(ble::OP_UPDATE));
  TEST_ASSERT_EQUAL(kWifiBuild, provTypeSupported(wprov::TypeWifi));
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_ops_that_need_wifi);
  RUN_TEST(test_other_ops_do_not_need_wifi);
  RUN_TEST(test_build_without_wifi_refuses_those_ops_only);
  RUN_TEST(test_build_with_wifi_refuses_nothing);
  RUN_TEST(test_prov_types);
  RUN_TEST(test_default_follows_the_build_flag);
  return UNITY_END();
}
