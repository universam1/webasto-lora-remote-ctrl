#include <unity.h>
#include <initializer_list>
#include <string.h>
#include "bap_fsg.h"

using namespace wh;

void setUp() {}
void tearDown() {}

// Test harness: the "cluster" feeds frames in, everything the FSG sends is collected and
// reassembled with the same reassembler a listener would use.
struct Bus {
  BapFsg fsg;
  BapReassembler rx;
  BapMessage msgs[64];
  uint8_t n = 0;
  uint8_t frames = 0;
  uint32_t t = 0;

  void tick(uint32_t ms) {
    for (uint32_t i = 0; i < ms; i += 5) {
      t += 5;
      BapCan c;
      while (fsg.poll(t, c)) {
        frames++;
        BapMessage m;
        if (rx.feed(c.id, c.d, c.dlc, t, m) && n < 64) msgs[n++] = m;
        t += 25;  // frame gap
      }
    }
  }
  void cluster(std::initializer_list<uint8_t> b) {
    uint8_t d[8] = {0};
    uint8_t k = 0;
    for (uint8_t x : b) d[k++] = x;
    fsg.onFrame(0x67C, d, k, t);
  }
  void key(uint8_t code) {
    uint8_t d[4] = {code, 0, 1, 0x60};
    fsg.onFrame(0x5C1, d, 4, t);
  }
  const BapMessage* find(uint8_t op, uint8_t fct, uint8_t from = 0) const {
    for (uint8_t i = from; i < n; i++)
      if (msgs[i].opcode == op && msgs[i].fct == fct) return &msgs[i];
    return nullptr;
  }
};

static void startedBus(Bus& b) {
  b.fsg.begin(0);
  b.tick(10);
}

// BAP_Config Reset first: `0A C2 03 00 2B 00 03 01` in the car log (op 0 = Set, LSG 0x2B, FCT 2)
void test_start_sends_config_reset() {
  Bus b;
  b.fsg.begin(0);
  BapCan c;
  TEST_ASSERT_TRUE(b.fsg.poll(0, c));
  TEST_ASSERT_EQUAL_HEX32(0x66F, c.id);
  const uint8_t want[8] = {0x0A, 0xC2, 0x03, 0x00, 0x2B, 0x00, 0x03, 0x01};
  TEST_ASSERT_EQUAL_UINT8(8, c.dlc);
  TEST_ASSERT_EQUAL_UINT8_ARRAY(want, c.d, 8);
}

// GetAll `1A C1` -> StatusAll `4A C1`, segmented
void test_get_all_answered_with_status_all() {
  Bus b;
  startedBus(b);
  b.cluster({0x1A, 0xC1});
  b.tick(300);
  const BapMessage* m = b.find(bap::OpStatus, bap::FctGetAll);
  TEST_ASSERT_NOT_NULL(m);
  TEST_ASSERT_EQUAL_UINT8(0x2B, m->lsg);
  TEST_ASSERT_EQUAL_UINT16(44, m->len);  // as in the car log
  TEST_ASSERT_EQUAL_HEX8(0x03, m->data[0]);  // BAP_Config starts the list
  TEST_ASSERT_EQUAL_HEX8(0x2B, m->data[2]);
}

// 2A D0 00 03 etc: ASG properties are written and echoed as Status; FrameStatus is not echoed
void test_asg_properties_echoed_and_frame_status_not() {
  Bus b;
  startedBus(b);
  b.cluster({0x2A, 0xD0, 0x00, 0x03});
  b.cluster({0x2A, 0xD1, 0x01, 0x01});
  b.tick(200);
  const BapMessage* cap = b.find(bap::OpStatus, bap::FctAsgCapabilities);
  TEST_ASSERT_NOT_NULL(cap);
  TEST_ASSERT_EQUAL_HEX8(0x00, cap->data[0]);
  TEST_ASSERT_EQUAL_HEX8(0x03, cap->data[1]);
  TEST_ASSERT_NOT_NULL(b.find(bap::OpStatus, bap::FctAsgConfig));

  b.n = 0;
  b.cluster({0x2A, 0xD3, 0x00, 0x00, 0xFF, 0x00, 0x00, 0xFF});  // connect
  b.tick(200);
  const BapMessage* fs = b.find(bap::OpStatus, bap::FctFrameStatus);
  TEST_ASSERT_NOT_NULL(fs);
  const uint8_t want[6] = {0x00, 0x00, 0xFF, 0x00, 0x00, 0x00};  // `4A D3 00 00 FF 00 00 00`
  TEST_ASSERT_EQUAL_UINT8_ARRAY(want, fs->data, 6);
}

// Frame status table from the car log (docs/can/komfort.md, "FrameStatus" table)
void test_frame_status_transitions() {
  BapFsg f;
  uint8_t out[6];
  const uint8_t a[6] = {0x01, 0x00, 0xFF, 0x00, 0x00, 0xFF};
  f.frameStatusReply(a, out);
  const uint8_t wa[6] = {0xFF, 0x00, 0x00, 0x00, 0x00, 0x00};  // frame 1 made invisible
  TEST_ASSERT_EQUAL_UINT8_ARRAY(wa, out, 6);

  const uint8_t b[6] = {0xFE, 0x00, 0x00, 0x00, 0x03, 0xFF};  // page wanted
  f.frameStatusReply(b, out);
  const uint8_t wb[6] = {0x07, 0x00, 0x00, 0x00, 0x03, 0x02};
  TEST_ASSERT_EQUAL_UINT8_ARRAY(wb, out, 6);

  const uint8_t c[6] = {0x07, 0x00, 0x00, 0x07, 0x01, 0xFF};  // frame 7 made visible
  f.frameStatusReply(c, out);
  const uint8_t wc[6] = {0x07, 0x00, 0x07, 0x07, 0x01, 0x01};
  TEST_ASSERT_EQUAL_UINT8_ARRAY(wc, out, 6);

  const uint8_t d[6] = {0x07, 0x00, 0x00, 0x00, 0x00, 0xFF};  // frame 7 made invisible
  f.frameStatusReply(d, out);
  const uint8_t wd[6] = {0x07, 0x00, 0x00, 0x00, 0x00, 0x00};
  TEST_ASSERT_EQUAL_UINT8_ARRAY(wd, out, 6);

  const uint8_t e[6] = {0xFF, 0x00, 0x00, 0x00, 0x00, 0xFF};  // page left
  f.frameStatusReply(e, out);
  const uint8_t we[6] = {0xFF, 0x00, 0x00, 0x00, 0x00, 0x00};
  TEST_ASSERT_EQUAL_UINT8_ARRAY(we, out, 6);
}

// The first screen of the car log: frame 1, "Starting" / "telephone..." / two empty cells.
// With pageFrame = 1 the body must equal the 42 bytes of the log.
void test_screen_matches_car_log() {
  Bus b;
  b.fsg.pageFrame = 1;
  BapCell cells[4];
  cells[0].set(0, 0x80, "Starting");
  cells[1].set(0, 0x80, "telephone...");
  cells[2].set(0, 0x80, "");
  cells[3].set(0, 0x80, "");
  b.fsg.setCells(cells, 4);
  startedBus(b);
  b.tick(300);
  const BapMessage* m = b.find(bap::OpStatus, bap::FctFrameData);
  TEST_ASSERT_NOT_NULL(m);
  TEST_ASSERT_EQUAL_UINT16(42, m->len);
  const uint8_t head[6] = {0x01, 0x00, 0x00, 0x47, 0x00, 0x04};
  TEST_ASSERT_EQUAL_UINT8_ARRAY(head, m->data, 6);
  const uint8_t cell0[12] = {0x00, 0x00, 0x80, 0x08, 'S', 't', 'a', 'r', 't', 'i', 'n', 'g'};
  TEST_ASSERT_EQUAL_UINT8_ARRAY(cell0, m->data + 6, 12);
  TEST_ASSERT_EQUAL_HEX8(0x0C, m->data[6 + 12 + 3]);  // length of "telephone..."
  TEST_ASSERT_EQUAL_HEX8(0x03, m->data[38]);          // cell 3 starts at 38 (position byte)
}

void test_long_screen_is_split_in_chunks_of_seven() {
  Bus b;
  BapCell cells[12];
  for (int i = 0; i < 12; i++) cells[i].set(0, 0x80, "x");
  b.fsg.setCells(cells, 12);
  startedBus(b);
  b.tick(2000);
  const BapMessage* m1 = b.find(bap::OpStatus, bap::FctFrameData);
  TEST_ASSERT_NOT_NULL(m1);
  TEST_ASSERT_EQUAL_HEX8(0x00, m1->data[4]);  // start
  TEST_ASSERT_EQUAL_HEX8(0x07, m1->data[5]);  // 7 cells
  const BapMessage* m2 = b.find(bap::OpStatus, bap::FctFrameData, (uint8_t)(m1 - b.msgs + 1));
  TEST_ASSERT_NOT_NULL(m2);
  TEST_ASSERT_EQUAL_HEX8(0x07, m2->data[4]);  // start 7
  TEST_ASSERT_EQUAL_HEX8(0x05, m2->data[5]);  // 5 cells
}

// Cluster asks for a frame that is not ours: an empty array is the answer
void test_get_array_for_other_frame() {
  Bus b;
  BapCell cells[1];
  cells[0].set(0, 0x80, "Hi");
  b.fsg.setCells(cells, 1);
  startedBus(b);
  b.tick(300);
  b.n = 0;
  b.cluster({0x80, 0x04, 0x1A, 0xD4, 0x03, 0x07, 0x00, 0x04});  // GetArray frame 3
  b.tick(200);
  const BapMessage* m = b.find(bap::OpStatus, bap::FctFrameData);
  TEST_ASSERT_NOT_NULL(m);
  TEST_ASSERT_EQUAL_HEX8(0x03, m->data[0]);
  TEST_ASSERT_EQUAL_UINT16(6, m->len);  // empty array
  TEST_ASSERT_EQUAL_HEX8(0x00, m->data[5]);
}

void test_frame_data_ack_and_lsg_status_recorded() {
  Bus b;
  startedBus(b);
  b.cluster({0x0A, 0xD5, 0x07});
  b.cluster({0x0A, 0xD7, 0x01});
  TEST_ASSERT_EQUAL_UINT8(7, b.fsg.lastAckedFrame());
  TEST_ASSERT_EQUAL_UINT8(1, b.fsg.clusterLsgStatus());
  TEST_ASSERT_EQUAL_UINT32(1, b.fsg.stats.acks);
}

void test_heartbeat_rotates_when_idle() {
  Bus b;
  startedBus(b);
  b.tick(100);
  b.n = 0;
  b.tick(3300);
  uint8_t hb = 0;
  for (uint8_t i = 0; i < b.n; i++)
    if (b.msgs[i].opcode == bap::OpHeartbeat) hb++;
  TEST_ASSERT_TRUE(hb >= 3);
}

void test_keys() {
  Bus b;
  startedBus(b);
  b.key(0x23);
  TEST_ASSERT_EQUAL(bap::KeyDown, b.fsg.takeKey());
  TEST_ASSERT_EQUAL(bap::KeyNone, b.fsg.takeKey());
  b.key(0x23);  // wheel repeats while held: no second press
  TEST_ASSERT_EQUAL(bap::KeyNone, b.fsg.takeKey());
  uint8_t up[4] = {0, 0, 2, 0x60};
  b.fsg.onFrame(0x5C1, up, 4, b.t);
  b.key(0x28);
  TEST_ASSERT_EQUAL(bap::KeyOk, b.fsg.takeKey());
}

// Messages of other LSGs on 0x67C are ignored
void test_other_lsg_ignored() {
  Bus b;
  startedBus(b);
  b.n = 0;
  b.cluster({0x11, 0xC1});  // GetAll, LSG 0x07
  b.tick(300);
  TEST_ASSERT_NULL(b.find(bap::OpStatus, bap::FctGetAll));
}

// Frames are spaced by frameGapMs
void test_frame_spacing() {
  BapFsg f;
  f.frameGapMs = 25;
  f.begin(0);
  BapCan c;
  TEST_ASSERT_TRUE(f.poll(0, c));
  const uint8_t getAll[2] = {0x1A, 0xC1};
  f.onFrame(0x67C, getAll, 2, 1);
  TEST_ASSERT_FALSE(f.poll(10, c));
  TEST_ASSERT_TRUE(f.poll(30, c));
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_start_sends_config_reset);
  RUN_TEST(test_get_all_answered_with_status_all);
  RUN_TEST(test_asg_properties_echoed_and_frame_status_not);
  RUN_TEST(test_frame_status_transitions);
  RUN_TEST(test_screen_matches_car_log);
  RUN_TEST(test_long_screen_is_split_in_chunks_of_seven);
  RUN_TEST(test_get_array_for_other_frame);
  RUN_TEST(test_frame_data_ack_and_lsg_status_recorded);
  RUN_TEST(test_heartbeat_rotates_when_idle);
  RUN_TEST(test_keys);
  RUN_TEST(test_other_lsg_ignored);
  RUN_TEST(test_frame_spacing);
  return UNITY_END();
}
