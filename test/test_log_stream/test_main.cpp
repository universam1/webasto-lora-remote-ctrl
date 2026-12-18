#include <unity.h>

#include <string>

#include "log_stream.h"

using namespace wh::logstream;

void setUp() {}
void tearDown() {}

static std::string drain(Ring<256>& r, size_t max) {
  std::string all;
  uint8_t b[64];
  for (int guard = 0; guard < 100; ++guard) {
    const size_t n = r.popChunk(b, max);
    if (n == 0) break;
    all.append((const char*)b, n);
  }
  return all;
}

void test_lines_come_out_whole_with_newline() {
  Ring<256> r;
  r.push("[can] a", 7);
  r.push("[ctrl] b\n", 9);
  TEST_ASSERT_EQUAL_STRING("[can] a\n[ctrl] b\n", drain(r, 64).c_str());
  TEST_ASSERT_EQUAL(0, r.used());
}

void test_chunk_never_splits_a_short_line() {
  Ring<256> r;
  r.push("1234567890", 10);
  r.push("abcdefghij", 10);
  uint8_t b[16];
  TEST_ASSERT_EQUAL(11, r.popChunk(b, 16));  // second line (11 bytes) does not fit the rest
  TEST_ASSERT_EQUAL(11, r.popChunk(b, 16));
  TEST_ASSERT_EQUAL(0, r.popChunk(b, 16));
}

void test_long_line_is_split_and_loses_nothing() {
  Ring<256> r;
  std::string l(100, 'x');
  r.push(l.c_str(), l.size());
  const std::string out = drain(r, 30);
  TEST_ASSERT_EQUAL_STRING((l + "\n").c_str(), out.c_str());
}

void test_overflow_drops_and_reports() {
  Ring<32> r;
  TEST_ASSERT_TRUE(r.push("0123456789012345678", 19));
  TEST_ASSERT_FALSE(r.push("0123456789012345678", 19));
  TEST_ASSERT_EQUAL(1, r.dropped());
  uint8_t b[64];
  const size_t n = r.popChunk(b, 64);
  const std::string s((const char*)b, n);
  TEST_ASSERT_EQUAL_STRING("[log] dropped 1\n0123456789012345678\n", s.c_str());
  TEST_ASSERT_EQUAL(0, r.dropped());
}

void test_ring_wraps() {
  Ring<32> r;
  uint8_t b[64];
  for (int i = 0; i < 20; ++i) {
    TEST_ASSERT_TRUE(r.push("[can] 0123456", 13));
    TEST_ASSERT_EQUAL(14, r.popChunk(b, 64));
    TEST_ASSERT_EQUAL(0, memcmp(b, "[can] 0123456\n", 14));
  }
}

void test_overlong_line_is_cut() {
  Ring<512> r;
  std::string l(400, 'y');
  r.push(l.c_str(), l.size());
  uint8_t b[256];
  TEST_ASSERT_EQUAL(kMaxLine + 1, r.popChunk(b, 256));
}

void test_tag_allow_list() {
  TEST_ASSERT_TRUE(tagAllowed("[can] x", 7));
  TEST_ASSERT_TRUE(tagAllowed("[climate] x", 11));
  TEST_ASSERT_FALSE(tagAllowed("[secrets] key", 13));
  TEST_ASSERT_FALSE(tagAllowed("[prov] x", 8));
  TEST_ASSERT_FALSE(tagAllowed("[fwu] x", 7));
  TEST_ASSERT_FALSE(tagAllowed("[victron] x", 11));
  TEST_ASSERT_FALSE(tagAllowed("[ca", 3));
}

static bool ok(const char* in, const char* want) {
  char out[kConsoleMax];
  const bool r = parseConsole((const uint8_t*)in, strlen(in), out, sizeof out);
  if (!want) return !r;
  return r && strcmp(out, want) == 0;
}

void test_console_accepts_the_serial_commands() {
  TEST_ASSERT_TRUE(ok("status", "status"));
  TEST_ASSERT_TRUE(ok("  STATUS\n", "status"));
  TEST_ASSERT_TRUE(ok("can", "can"));
  TEST_ASSERT_TRUE(ok("can   wake", "can wake"));
  TEST_ASSERT_FALSE(ok("update", "update"));
  TEST_ASSERT_TRUE(ok("txpower 20", "txpower 20"));
  TEST_ASSERT_TRUE(ok("TxPower AUTO", "txpower auto"));
  TEST_ASSERT_TRUE(ok("txpower min", "txpower min"));
}

void test_console_rejects_everything_else() {
  TEST_ASSERT_TRUE(ok("sleep", nullptr));  // a connected phone keeps the receiver awake
  TEST_ASSERT_TRUE(ok("prov", nullptr));   // the setup code goes to the serial port only, never through BLE
  TEST_ASSERT_TRUE(ok("", nullptr));
  TEST_ASSERT_TRUE(ok("can wake now", nullptr));
  TEST_ASSERT_TRUE(ok("status x", nullptr));
  TEST_ASSERT_TRUE(ok("txpower", nullptr));
  TEST_ASSERT_TRUE(ok("txpower 2 3", nullptr));
  TEST_ASSERT_TRUE(ok("txpower -5", nullptr));
  TEST_ASSERT_TRUE(ok("txpower 1x", nullptr));
  TEST_ASSERT_TRUE(ok("status;reboot", nullptr));
  TEST_ASSERT_TRUE(ok("statusstatusstatusstatusstatus", nullptr));
}

void test_console_output_buffer_too_small() {
  char out[8];
  TEST_ASSERT_FALSE(parseConsole((const uint8_t*)"status", 6, out, sizeof out));
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_lines_come_out_whole_with_newline);
  RUN_TEST(test_chunk_never_splits_a_short_line);
  RUN_TEST(test_long_line_is_split_and_loses_nothing);
  RUN_TEST(test_overflow_drops_and_reports);
  RUN_TEST(test_ring_wraps);
  RUN_TEST(test_overlong_line_is_cut);
  RUN_TEST(test_tag_allow_list);
  RUN_TEST(test_console_accepts_the_serial_commands);
  RUN_TEST(test_console_rejects_everything_else);
  RUN_TEST(test_console_output_buffer_too_small);
  return UNITY_END();
}
