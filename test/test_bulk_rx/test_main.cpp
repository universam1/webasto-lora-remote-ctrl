#include <unity.h>
#include <stdio.h>
#include <string.h>
#include <vector>
#include "../../lib/webasto_core/bulk_rx.h"

using namespace wh::bulk;

void setUp() {}
void tearDown() {}

static std::vector<uint8_t> frame(uint32_t off, const uint8_t* p, size_t n) {
  std::vector<uint8_t> f(4 + n);
  wr32(f.data(), off);
  if (n) memcpy(f.data() + 4, p, n);
  return f;
}

// Deterministic content, like the app's generator in spirit (the exact bytes do not matter here).
static std::vector<uint8_t> content(size_t n) {
  std::vector<uint8_t> v(n);
  uint32_t x = 12345;
  for (size_t i = 0; i < n; ++i) {
    x = x * 1664525u + 1013904223u;
    v[i] = (uint8_t)(x >> 24);
  }
  return v;
}

static Rx::Frame feed(Rx& rx, const std::vector<uint8_t>& data, uint32_t off, size_t n, uint32_t now) {
  auto f = frame(off, data.data() + off, n);
  const uint8_t* p;
  size_t pn;
  return rx.onFrame(f.data(), f.size(), now, p, pn);
}

void test_crc_known_vector() {
  TEST_ASSERT_EQUAL_HEX32(0xCBF43926u, crc32Update(0, (const uint8_t*)"123456789", 9));
  TEST_ASSERT_EQUAL_HEX32(0u, crc32Update(0, nullptr, 0));
  // Running CRC equals the one-shot CRC for any split.
  const auto d = content(1000);
  const uint32_t whole = crc32Update(0, d.data(), d.size());
  uint32_t part = crc32Update(0, d.data(), 333);
  part = crc32Update(part, d.data() + 333, 667);
  TEST_ASSERT_EQUAL_HEX32(whole, part);
  TEST_ASSERT_EQUAL_HEX32(0x2144DF1Cu, crc32Update(0, (const uint8_t*)"\x00\x00\x00\x00", 4));
}

void test_in_order_acceptance() {
  const auto d = content(1000);
  Rx rx;
  rx.begin(1000, 400, 0);
  TEST_ASSERT_TRUE(rx.state() == Rx::State::Open);
  TEST_ASSERT_TRUE(feed(rx, d, 0, 100, 10) == Rx::Frame::Accepted);
  TEST_ASSERT_EQUAL_UINT32(100, rx.expected());
  TEST_ASSERT_TRUE(feed(rx, d, 100, 200, 20) == Rx::Frame::Accepted);
  TEST_ASSERT_EQUAL_UINT32(300, rx.expected());
  TEST_ASSERT_EQUAL_HEX32(crc32Update(0, d.data(), 300), rx.crc());
  // payload pointer and length of an accepted frame
  auto f = frame(300, d.data() + 300, 50);
  const uint8_t* p;
  size_t n;
  TEST_ASSERT_TRUE(rx.onFrame(f.data(), f.size(), 30, p, n) == Rx::Frame::Accepted);
  TEST_ASSERT_EQUAL_size_t(50, n);
  TEST_ASSERT_TRUE(p == f.data() + 4);
}

void test_gap_and_duplicate_nak() {
  const auto d = content(1000);
  Rx rx;
  rx.begin(1000, 400, 0);
  uint8_t out[kNotifMax];
  feed(rx, d, 0, 100, 5);
  // gap: offset 200 while 100 is expected
  TEST_ASSERT_TRUE(feed(rx, d, 200, 100, 6) == Rx::Frame::Gap);
  TEST_ASSERT_EQUAL_UINT32(100, rx.expected());
  TEST_ASSERT_EQUAL_HEX32(crc32Update(0, d.data(), 100), rx.crc());  // nothing absorbed
  TEST_ASSERT_EQUAL_size_t(5, rx.nextNotification(out, 6));
  TEST_ASSERT_EQUAL_UINT8(ble::BULK_NAK, out[0]);
  TEST_ASSERT_EQUAL_UINT32(100, rd32(out + 1));
  // duplicate: offset 0 again
  TEST_ASSERT_TRUE(feed(rx, d, 0, 100, 7) == Rx::Frame::Duplicate);
  TEST_ASSERT_EQUAL_UINT32(100, rx.expected());
  // partially overlapping counts as duplicate too: only an exact offset is accepted
  TEST_ASSERT_TRUE(feed(rx, d, 50, 100, 8) == Rx::Frame::Duplicate);
  // resume from expected works
  TEST_ASSERT_TRUE(feed(rx, d, 100, 100, 9) == Rx::Frame::Accepted);
  TEST_ASSERT_EQUAL_UINT32(200, rx.expected());
}

void test_nak_rate_limit() {
  const auto d = content(1000);
  Rx rx;
  rx.begin(1000, 400, 0);
  uint8_t out[kNotifMax];
  feed(rx, d, 300, 50, 1000);  // gap
  TEST_ASSERT_EQUAL_size_t(5, rx.nextNotification(out, 1000));
  // a burst of bad frames inside 100 ms: one NAK pending, but not before the interval has passed
  feed(rx, d, 300, 50, 1010);
  feed(rx, d, 350, 50, 1020);
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 1030));
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 1099));
  TEST_ASSERT_EQUAL_size_t(5, rx.nextNotification(out, 1100));
  TEST_ASSERT_EQUAL_UINT8(ble::BULK_NAK, out[0]);
  // one NAK per burst, nothing more until the next bad frame
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 1500));
  feed(rx, d, 300, 50, 1600);
  TEST_ASSERT_EQUAL_size_t(5, rx.nextNotification(out, 1600));
}

void test_ack_cadence() {
  const auto d = content(4000);
  Rx rx;
  rx.begin(4000, 1000, 0);  // ACK after 500 bytes
  uint8_t out[kNotifMax];
  feed(rx, d, 0, 200, 1);
  feed(rx, d, 200, 200, 2);
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 3));  // 400 < 500
  feed(rx, d, 400, 200, 4);                                  // 600 >= 500
  TEST_ASSERT_EQUAL_size_t(9, rx.nextNotification(out, 5));
  TEST_ASSERT_EQUAL_UINT8(ble::BULK_ACK, out[0]);
  TEST_ASSERT_EQUAL_UINT32(600, rd32(out + 1));
  TEST_ASSERT_EQUAL_HEX32(crc32Update(0, d.data(), 600), rd32(out + 5));
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 6));  // nothing new since
  feed(rx, d, 600, 499, 7);
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 8));  // 499 < 500
  feed(rx, d, 1099, 1, 9);
  TEST_ASSERT_EQUAL_size_t(9, rx.nextNotification(out, 10));
  TEST_ASSERT_EQUAL_UINT32(1100, rd32(out + 1));
}

void test_ack_threshold_edge_cases() {
  const auto d = content(100);
  uint8_t out[kNotifMax];
  Rx a;
  a.begin(100, 1, 0);  // window / 2 = 0: every frame is acknowledged
  feed(a, d, 0, 10, 1);
  TEST_ASSERT_EQUAL_size_t(9, a.nextNotification(out, 1));
  Rx b;
  b.begin(100, 65535, 0);  // largest window: no ACK until the end
  feed(b, d, 0, 99, 1);
  TEST_ASSERT_EQUAL_size_t(0, b.nextNotification(out, 1));
}

void test_completion_ack_then_done() {
  const auto d = content(700);
  Rx rx;
  rx.begin(700, 2000, 100);  // window / 2 = 1000: only the end triggers an ACK
  uint8_t out[kNotifMax];
  feed(rx, d, 0, 300, 110);
  feed(rx, d, 300, 300, 120);
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 121));
  TEST_ASSERT_TRUE(feed(rx, d, 600, 100, 130) == Rx::Frame::Accepted);
  TEST_ASSERT_TRUE(rx.complete());
  // final ACK first
  TEST_ASSERT_EQUAL_size_t(9, rx.nextNotification(out, 131));
  TEST_ASSERT_EQUAL_UINT8(ble::BULK_ACK, out[0]);
  TEST_ASSERT_EQUAL_UINT32(700, rd32(out + 1));
  TEST_ASSERT_EQUAL_HEX32(crc32Update(0, d.data(), 700), rd32(out + 5));
  // DONE waits for finalize (the flash flush of mode 1)
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 132));
  rx.finalize(42);
  TEST_ASSERT_EQUAL_size_t(13, rx.nextNotification(out, 140));
  TEST_ASSERT_EQUAL_UINT8(ble::BULK_DONE, out[0]);
  TEST_ASSERT_EQUAL_UINT32(700, rd32(out + 1));
  TEST_ASSERT_EQUAL_UINT32(20, rd32(out + 5));  // first frame at 110, last at 130
  TEST_ASSERT_EQUAL_UINT32(42, rd32(out + 9));
  TEST_ASSERT_TRUE(rx.doneSent());
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 150));
  // frames after the end are ignored
  TEST_ASSERT_TRUE(feed(rx, d, 0, 10, 160) == Rx::Frame::Rejected);
}

void test_last_frame_is_cut_at_total() {
  const auto d = content(300);
  Rx rx;
  rx.begin(250, 100, 0);
  feed(rx, d, 0, 200, 1);
  auto f = frame(200, d.data() + 200, 100);  // 100 bytes where 50 are left
  const uint8_t* p;
  size_t n;
  TEST_ASSERT_TRUE(rx.onFrame(f.data(), f.size(), 2, p, n) == Rx::Frame::Accepted);
  TEST_ASSERT_EQUAL_size_t(50, n);
  TEST_ASSERT_TRUE(rx.complete());
  TEST_ASSERT_EQUAL_UINT32(250, rx.expected());
  TEST_ASSERT_EQUAL_HEX32(crc32Update(0, d.data(), 250), rx.crc());
}

void test_malformed_frames() {
  Rx rx;
  rx.begin(100, 100, 0);
  const uint8_t* p;
  size_t n;
  uint8_t tiny[3] = {0, 0, 0};
  TEST_ASSERT_TRUE(rx.onFrame(tiny, 3, 1, p, n) == Rx::Frame::Rejected);
  uint8_t empty[4] = {0, 0, 0, 0};  // offset only, no payload
  TEST_ASSERT_TRUE(rx.onFrame(empty, 4, 1, p, n) == Rx::Frame::Rejected);
  Rx idle;  // never begun
  uint8_t f[8] = {0, 0, 0, 0, 1, 2, 3, 4};
  TEST_ASSERT_TRUE(idle.onFrame(f, 8, 1, p, n) == Rx::Frame::Rejected);
  uint8_t out[kNotifMax];
  TEST_ASSERT_EQUAL_size_t(0, idle.nextNotification(out, 1));
}

void test_timeout() {
  const auto d = content(100);
  Rx rx;
  rx.begin(100, 100, 1000);
  TEST_ASSERT_FALSE(rx.timedOut(1000));
  TEST_ASSERT_FALSE(rx.timedOut(10999));
  TEST_ASSERT_TRUE(rx.timedOut(11000));  // 10 s without a first frame
  feed(rx, d, 0, 10, 5000);
  TEST_ASSERT_FALSE(rx.timedOut(14999));
  TEST_ASSERT_TRUE(rx.timedOut(15000));
  // an accepted in-order frame restarts the clock
  feed(rx, d, 10, 10, 14000);
  TEST_ASSERT_FALSE(rx.timedOut(23999));
  TEST_ASSERT_TRUE(rx.timedOut(24000));
  // a failed transfer does not time out
  rx.fail();
  TEST_ASSERT_FALSE(rx.timedOut(100000));
  uint8_t out[kNotifMax];
  TEST_ASSERT_EQUAL_size_t(0, rx.nextNotification(out, 100000));
  // millis wrap
  Rx w;
  w.begin(100, 100, 0xFFFFF000u);
  TEST_ASSERT_FALSE(w.timedOut(0xFFFFF000u + 9999));
  TEST_ASSERT_TRUE(w.timedOut(0xFFFFF000u + 10000));
}

void test_duplicates_and_gaps_do_not_reset_timer() {
  const auto d = content(100);
  Rx rx;
  rx.begin(100, 100, 0);
  feed(rx, d, 0, 10, 1000);
  TEST_ASSERT_TRUE(feed(rx, d, 0, 10, 5000) == Rx::Frame::Duplicate);
  TEST_ASSERT_TRUE(feed(rx, d, 50, 10, 9000) == Rx::Frame::Gap);
  TEST_ASSERT_FALSE(rx.timedOut(10999));
  TEST_ASSERT_TRUE(rx.timedOut(11000));  // counted from the last accepted frame at 1000
  // a malformed frame does not count either
  uint8_t tiny[4] = {0, 0, 0, 0};
  const uint8_t* p;
  size_t n;
  TEST_ASSERT_TRUE(rx.onFrame(tiny, 4, 10500, p, n) == Rx::Frame::Rejected);
  TEST_ASSERT_TRUE(rx.timedOut(11000));
}

void test_complete_timeout() {
  const auto d = content(100);
  Rx rx;
  rx.begin(100, 100, 0);
  feed(rx, d, 0, 100, 3000);
  TEST_ASSERT_TRUE(rx.complete());
  // the 10 s frame timeout is over, the 5 s DONE timeout runs from completion
  TEST_ASSERT_FALSE(rx.timedOut(3000));
  TEST_ASSERT_FALSE(rx.timedOut(7999));
  TEST_ASSERT_TRUE(rx.timedOut(8000));
  // frames after completion do not move it
  TEST_ASSERT_TRUE(feed(rx, d, 0, 10, 7000) == Rx::Frame::Rejected);
  TEST_ASSERT_TRUE(rx.timedOut(8000));
  // delivered DONE ends the wait
  Rx ok;
  ok.begin(100, 100, 0);
  feed(ok, d, 0, 100, 3000);
  ok.finalize(0);
  uint8_t out[kNotifMax];
  while (ok.nextNotification(out, 3001)) {}
  TEST_ASSERT_TRUE(ok.doneSent());
  TEST_ASSERT_TRUE(ok.timedOut(8000));  // queued but not yet delivered
  ok.markDelivered();
  TEST_ASSERT_TRUE(ok.delivered());
  TEST_ASSERT_FALSE(ok.timedOut(100000));
  // millis wrap
  Rx w;
  w.begin(100, 100, 0xFFFFF000u);
  feed(w, d, 0, 100, 0xFFFFF000u + 100);
  TEST_ASSERT_FALSE(w.timedOut(0xFFFFF000u + 100 + 4999));
  TEST_ASSERT_TRUE(w.timedOut(0xFFFFF000u + 100 + 5000));
}

void test_full_transfer_with_loss() {
  // 5000 bytes in 240 byte frames, window 1000, frame 3 lost once: gap, NAK, restart from expected.
  const size_t total = 5000, fs = 240;
  const auto d = content(total);
  Rx rx;
  rx.begin(total, 1000, 0);
  uint32_t now = 0, sent = 0, acked = 0;
  int naks = 0;
  bool lost = false;
  uint8_t out[kNotifMax];
  for (int step = 0; step < 1000 && !rx.complete(); ++step) {
    now += 5;
    if (sent < total && sent - acked < 1000) {
      const size_t n = total - sent < fs ? total - sent : fs;
      if (sent == 3 * fs && !lost) lost = true;  // dropped on the way
      else feed(rx, d, sent, n, now);
      sent += (uint32_t)n;
    }
    now += 1;
    for (size_t m; (m = rx.nextNotification(out, now)) != 0;) {
      if (out[0] == ble::BULK_ACK) acked = rd32(out + 1);
      if (out[0] == ble::BULK_NAK) {
        ++naks;
        sent = rd32(out + 1);
        acked = sent;
      }
    }
    now += 100;  // NAK interval
  }
  TEST_ASSERT_TRUE(rx.complete());
  TEST_ASSERT_TRUE(naks >= 1);
  TEST_ASSERT_EQUAL_HEX32(crc32Update(0, d.data(), total), rx.crc());
}

void test_ring_basics_and_wrap() {
  uint8_t store[64];
  Ring r;
  r.init(store, sizeof store);
  uint8_t out[32];
  size_t n = 0;
  TEST_ASSERT_FALSE(r.pop(out, sizeof out, n));
  // pushes and pops of 20 byte records over several laps of the 64 byte buffer
  for (int lap = 0; lap < 40; ++lap) {
    uint8_t rec[20];
    for (int i = 0; i < 20; ++i) rec[i] = (uint8_t)(lap * 7 + i);
    TEST_ASSERT_TRUE(r.push(rec, sizeof rec));
    TEST_ASSERT_TRUE(r.pop(out, sizeof out, n));
    TEST_ASSERT_EQUAL_size_t(20, n);
    TEST_ASSERT_EQUAL_UINT8_ARRAY(rec, out, 20);
  }
  TEST_ASSERT_EQUAL_UINT32(0, r.used());
  TEST_ASSERT_EQUAL_UINT32(0, r.dropped());
}

void test_ring_full_drops() {
  uint8_t store[64];
  Ring r;
  r.init(store, sizeof store);
  uint8_t rec[20] = {1};
  TEST_ASSERT_TRUE(r.push(rec, 20));   // 22 bytes
  TEST_ASSERT_TRUE(r.push(rec, 20));   // 44
  TEST_ASSERT_FALSE(r.push(rec, 20));  // 66 > 64
  TEST_ASSERT_EQUAL_UINT32(1, r.dropped());
  TEST_ASSERT_TRUE(r.push(rec, 18));   // 44 + 20 = 64 exactly
  TEST_ASSERT_FALSE(r.push(rec, 1));
  uint8_t out[32];
  size_t n;
  TEST_ASSERT_TRUE(r.pop(out, sizeof out, n));
  TEST_ASSERT_TRUE(r.push(rec, 20));  // space again
  TEST_ASSERT_FALSE(r.push(rec, 0));  // empty record refused
  // a record larger than the caller's buffer is discarded, not truncated
  uint8_t small[8];
  TEST_ASSERT_TRUE(r.pop(small, sizeof small, n));
  TEST_ASSERT_EQUAL_size_t(0, n);
}

void test_ring_sizing_holds_a_window() {
  // ringBytes(window) takes a full window of 244 byte frames (240 payload) plus one more frame
  const uint16_t window = 16384;
  std::vector<uint8_t> store(ringBytes(window));
  Ring r;
  r.init(store.data(), store.size());
  uint8_t fr[244] = {0};
  uint32_t sum = 0;
  int frames = 0;
  while (sum < window) {
    TEST_ASSERT_TRUE(r.push(fr, sizeof fr));
    sum += 240;
    ++frames;
  }
  TEST_ASSERT_TRUE(r.push(fr, sizeof fr));
  TEST_ASSERT_EQUAL_UINT32(0, r.dropped());
  TEST_ASSERT_TRUE(frames > 60);
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_crc_known_vector);
  RUN_TEST(test_in_order_acceptance);
  RUN_TEST(test_gap_and_duplicate_nak);
  RUN_TEST(test_nak_rate_limit);
  RUN_TEST(test_ack_cadence);
  RUN_TEST(test_ack_threshold_edge_cases);
  RUN_TEST(test_completion_ack_then_done);
  RUN_TEST(test_last_frame_is_cut_at_total);
  RUN_TEST(test_malformed_frames);
  RUN_TEST(test_timeout);
  RUN_TEST(test_duplicates_and_gaps_do_not_reset_timer);
  RUN_TEST(test_complete_timeout);
  RUN_TEST(test_full_transfer_with_loss);
  RUN_TEST(test_ring_basics_and_wrap);
  RUN_TEST(test_ring_full_drops);
  RUN_TEST(test_ring_sizing_holds_a_window);
  return UNITY_END();
}
