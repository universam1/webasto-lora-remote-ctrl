#include <unity.h>

#include "update_logic.h"

using namespace wupd;

void setUp() {}
void tearDown() {}

void test_parse_ver() {
  Ver v;
  TEST_ASSERT_TRUE(parseVer("v1.2.3", v));
  TEST_ASSERT_EQUAL(1, v.major);
  TEST_ASSERT_EQUAL(2, v.minor);
  TEST_ASSERT_EQUAL(3, v.patch);
  TEST_ASSERT_TRUE(parseVer("10.0.65535", v));
  TEST_ASSERT_EQUAL(65535, v.patch);
  TEST_ASSERT_TRUE(parseVer("1.2.3-rc1", v));
  TEST_ASSERT_FALSE(parseVer("1.2", v));
  TEST_ASSERT_FALSE(parseVer("1.2.3.4", v));
  TEST_ASSERT_FALSE(parseVer("1.2.x", v));
  TEST_ASSERT_FALSE(parseVer("1.2.65536", v));
  TEST_ASSERT_FALSE(parseVer("", v));
  TEST_ASSERT_FALSE(parseVer(nullptr, v));
  TEST_ASSERT_FALSE(parseVer("phase-d", v));
}

void test_newer_is_strict_and_numeric() {
  TEST_ASSERT_TRUE(newer("v1.3.1", "1.3.0"));
  TEST_ASSERT_TRUE(newer("1.10.0", "1.9.9"));  // not a string compare
  TEST_ASSERT_TRUE(newer("2.0.0", "1.99.99"));
  TEST_ASSERT_FALSE(newer("1.3.0", "1.3.0"));
  TEST_ASSERT_FALSE(newer("1.2.9", "1.3.0"));  // never a downgrade
  TEST_ASSERT_FALSE(newer("garbage", "1.3.0"));
  TEST_ASSERT_FALSE(newer("1.3.1", "garbage"));
}

void test_newer_with_git_describe_current() {
  TEST_ASSERT_FALSE(newer("2.21.1", "2.21.1-2-g63c3546"));  // a build after the tag is not offered its own release
  TEST_ASSERT_FALSE(newer("v2.21.1", "2.21.1-2-g63c3546-dirty"));
  TEST_ASSERT_TRUE(newer("v2.21.2", "2.21.1-2-g63c3546"));
  TEST_ASSERT_TRUE(newer("v2.21.2", "0.0.0-unknown"));  // a build without git takes any release
}

void test_tag_from_location() {
  char t[24];
  TEST_ASSERT_TRUE(tagFromLocation("https://github.com/u/r/releases/tag/v1.3.1", t, sizeof t));
  TEST_ASSERT_EQUAL_STRING("v1.3.1", t);
  TEST_ASSERT_TRUE(tagFromLocation("/u/r/releases/tag/v2.0.0?x=1", t, sizeof t));
  TEST_ASSERT_EQUAL_STRING("v2.0.0", t);
  TEST_ASSERT_FALSE(tagFromLocation("https://github.com/u/r/releases", t, sizeof t));
  TEST_ASSERT_FALSE(tagFromLocation("https://github.com/u/r/releases/tag/", t, sizeof t));
  TEST_ASSERT_FALSE(tagFromLocation("https://github.com/u/r/releases/tag/v1 2", t, sizeof t));
  TEST_ASSERT_FALSE(tagFromLocation("https://github.com/u/r/releases/tag/v1%2e2", t, sizeof t));
  char small[4];
  TEST_ASSERT_FALSE(tagFromLocation("https://github.com/u/r/releases/tag/v1.3.1", small, sizeof small));
  TEST_ASSERT_FALSE(tagFromLocation(nullptr, t, sizeof t));
}

void test_asset_url() {
  char u[128];
  TEST_ASSERT_TRUE(assetUrl("u/r", "v1.3.1", "receiver", u, sizeof u));
  TEST_ASSERT_EQUAL_STRING("https://github.com/u/r/releases/download/v1.3.1/receiver.bin", u);
  char small[20];
  TEST_ASSERT_FALSE(assetUrl("u/r", "v1.3.1", "receiver", small, sizeof small));
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_parse_ver);
  RUN_TEST(test_newer_is_strict_and_numeric);
  RUN_TEST(test_newer_with_git_describe_current);
  RUN_TEST(test_tag_from_location);
  RUN_TEST(test_asset_url);
  return UNITY_END();
}
