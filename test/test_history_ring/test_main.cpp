#include <unity.h>
#include <stdio.h>
#include <string.h>
#include <vector>
#include "../../lib/webasto_core/history_core.h"
#include "../../lib/webasto_core/history_download.h"

using namespace wh::hist;

void setUp() {}
void tearDown() {}

static Record g_t1[kT1Slots];

static Sample mk(uint8_t phase, int16_t in, int16_t out, uint8_t power = 0, uint16_t fuel = 0) {
  Sample s;
  s.valid = true;
  s.phase = phase;
  s.powerRaw = power;
  s.fuelUsedMl = fuel;
  s.interior_dC = in;
  s.outside_dC = out;
  return s;
}


void test_record_size_and_pack() {
  TEST_ASSERT_EQUAL(16, sizeof(Record));
  Sample sm = mk(2, -123, 215, 100, 4321);
  sm.starter_mV = 12345;
  sm.board_mV = 13850;
  sm.pv_W = 87;
  sm.yield_Wh = 412;
  Record r = makeRecord(sm);
  uint8_t b[kRecordBytes];
  packRecord(r, b);
  Record u = unpackRecord(b);
  TEST_ASSERT_EQUAL(r.flags, u.flags);
  TEST_ASSERT_EQUAL(100, u.powerRaw);
  TEST_ASSERT_EQUAL(4321, u.fuelUsedMl);
  TEST_ASSERT_EQUAL(-123, u.interior_dC);
  TEST_ASSERT_EQUAL(215, decodeOutside(u.outsideRaw));
  TEST_ASSERT_EQUAL(1, u.weight);
  TEST_ASSERT_EQUAL_HEX8(0x0A, b[0]);  // heating | valid
  TEST_ASSERT_EQUAL_HEX8(0xE1, b[2]);  // 4321 = 0x10E1
  TEST_ASSERT_EQUAL_HEX8(0x10, b[3]);
  TEST_ASSERT_EQUAL_HEX8(0x85, b[4]);  // -123 = 0xFF85
  TEST_ASSERT_EQUAL_HEX8(0xFF, b[5]);
  TEST_ASSERT_EQUAL(12345, u.starter_mV);
  TEST_ASSERT_EQUAL(13850, u.board_mV);
  TEST_ASSERT_EQUAL(87, u.pv_W);
  TEST_ASSERT_EQUAL(412, u.yield_Wh);
  TEST_ASSERT_EQUAL_HEX8(0x39, b[8]);   // 12345 = 0x3039
  TEST_ASSERT_EQUAL_HEX8(0x30, b[9]);
  TEST_ASSERT_EQUAL_HEX8(0x1A, b[10]);  // 13850 = 0x361A
  TEST_ASSERT_EQUAL_HEX8(0x36, b[11]);
  TEST_ASSERT_EQUAL_HEX8(87, b[12]);
  TEST_ASSERT_EQUAL_HEX8(0x9C, b[14]);  // 412 = 0x019C
  TEST_ASSERT_EQUAL_HEX8(0x01, b[15]);
  // a sample without solar and CAN voltage keeps the sentinels
  Record n = makeRecord(mk(1, 100, 0));
  TEST_ASSERT_EQUAL(kVoltUnknown, n.starter_mV);
  TEST_ASSERT_EQUAL(kVoltUnknown, n.board_mV);
  TEST_ASSERT_EQUAL(kSolarUnknown, n.pv_W);
  TEST_ASSERT_EQUAL(kSolarUnknown, n.yield_Wh);
  TEST_ASSERT_EQUAL(kSolarUnknown, makeInvalid().pv_W);
}

void test_bucket_aggregates_voltage_and_solar() {
  Acc a;
  a.reset(0);
  const uint16_t starter[4] = {12000, 12400, 0, 12800};   // 0 = unknown, skipped
  const uint16_t board[4] = {13000, 13200, 13400, 0};
  const uint16_t pv[4] = {0, 100, 200, kSolarUnknown};    // mean of 0, 100, 200
  const uint16_t yield[4] = {10, 30, 20, kSolarUnknown};  // maximum
  for (int i = 0; i < 4; i++) {
    Sample sm = mk(1, 100, 0);
    sm.starter_mV = starter[i];
    sm.board_mV = board[i];
    sm.pv_W = pv[i];
    sm.yield_Wh = yield[i];
    a.add(makeRecord(sm));
  }
  Record r = a.finish();
  TEST_ASSERT_EQUAL(12400, r.starter_mV);
  TEST_ASSERT_EQUAL(13200, r.board_mV);
  TEST_ASSERT_EQUAL(100, r.pv_W);
  TEST_ASSERT_EQUAL(30, r.yield_Wh);
  // a bucket where nothing was known stays unknown
  Acc e;
  e.reset(0);
  e.add(makeRecord(mk(1, 100, 0)));
  Record u = e.finish();
  TEST_ASSERT_EQUAL(kVoltUnknown, u.starter_mV);
  TEST_ASSERT_EQUAL(kVoltUnknown, u.board_mV);
  TEST_ASSERT_EQUAL(kSolarUnknown, u.pv_W);
  TEST_ASSERT_EQUAL(kSolarUnknown, u.yield_Wh);
}

void test_outside_encoding() {
  TEST_ASSERT_EQUAL(0xFF, encodeOutside(kUnknownDC));
  TEST_ASSERT_EQUAL(kUnknownDC, decodeOutside(0xFF));
  TEST_ASSERT_EQUAL(80, encodeOutside(0));
  TEST_ASSERT_EQUAL(-100, decodeOutside(encodeOutside(-100)));
  TEST_ASSERT_EQUAL(35, decodeOutside(encodeOutside(33)));  // rounded to 0.5 degC
  TEST_ASSERT_EQUAL(-35, decodeOutside(encodeOutside(-33)));
  TEST_ASSERT_EQUAL(0, encodeOutside(-3000));  // clamped
  TEST_ASSERT_EQUAL(254, encodeOutside(3000));
}


// ---- fake NOR: writes only clear bits, erase per sector, optional cut-off ----
struct FakeNor : NorIo {
  std::vector<uint8_t> m;
  uint32_t n;
  int failWriteAfter = -1;  // number of writes that still work, -1 = all
  explicit FakeNor(uint32_t sectors) : m(sectors * kSectorBytes, 0xFF), n(sectors) {}
  uint32_t sectorCount() override { return n; }
  bool read(uint32_t off, void* b, size_t l) override { memcpy(b, &m[off], l); return true; }
  bool write(uint32_t off, const void* b, size_t l) override {
    if (failWriteAfter == 0) {  // torn: half of the bytes land
      for (size_t i = 0; i < l / 2; i++) m[off + i] &= ((const uint8_t*)b)[i];
      return false;
    }
    if (failWriteAfter > 0) failWriteAfter--;
    for (size_t i = 0; i < l; i++) m[off + i] &= ((const uint8_t*)b)[i];
    return true;
  }
  bool eraseSector(uint32_t s) override { memset(&m[s * kSectorBytes], 0xFF, kSectorBytes); return true; }
};

static void rec8(uint8_t* o, uint32_t v) { memset(o, 0, 8); memcpy(o, &v, 4); }
static uint32_t val(const uint8_t* o) { uint32_t v; memcpy(&v, o, 4); return v; }

void test_log_append_read_and_reboot() {
  FakeNor nor(4);
  FlashLog l;
  TEST_ASSERT_TRUE(l.begin(&nor));
  TEST_ASSERT_EQUAL(0, l.head());
  uint8_t b[8];
  for (uint32_t i = 0; i < 1000; i++) { rec8(b, i); TEST_ASSERT_TRUE(l.append(b)); }
  TEST_ASSERT_EQUAL(1000, l.head());
  FlashLog l2;
  TEST_ASSERT_TRUE(l2.begin(&nor));
  TEST_ASSERT_EQUAL(1000, l2.head());
  TEST_ASSERT_EQUAL(0, l2.oldest());
  for (uint32_t i = 0; i < 1000; i += 37) { TEST_ASSERT_TRUE(l2.read(i, b)); TEST_ASSERT_EQUAL(i, val(b)); }
  TEST_ASSERT_FALSE(l2.read(1000, b));
}

void test_log_wraps_and_drops_oldest() {
  FakeNor nor(3);
  FlashLog l;
  l.begin(&nor);
  uint8_t b[8];
  const uint32_t total = kEntriesPerSector * 5 + 17;
  for (uint32_t i = 0; i < total; i++) { rec8(b, i); l.append(b); }
  TEST_ASSERT_EQUAL(total, l.head());
  FlashLog r;
  r.begin(&nor);
  TEST_ASSERT_EQUAL(total, r.head());
  TEST_ASSERT_EQUAL(l.oldest(), r.oldest());
  TEST_ASSERT_TRUE(r.oldest() >= total - 3 * kEntriesPerSector);
  TEST_ASSERT_FALSE(r.read(r.oldest() - 1, b));
  TEST_ASSERT_TRUE(r.read(r.oldest(), b));
  TEST_ASSERT_EQUAL(r.oldest(), val(b));
  TEST_ASSERT_TRUE(r.read(total - 1, b));
  TEST_ASSERT_EQUAL(total - 1, val(b));
}

void test_log_torn_entry_is_skipped() {
  FakeNor nor(4);
  FlashLog l;
  l.begin(&nor);
  uint8_t b[8];
  for (uint32_t i = 0; i < 5; i++) { rec8(b, i); l.append(b); }
  nor.failWriteAfter = 0;
  rec8(b, 5);
  TEST_ASSERT_FALSE(l.append(b));  // cut by a power loss
  FlashLog r;
  r.begin(&nor);
  TEST_ASSERT_EQUAL(6, r.head());  // the dirty entry is not reused
  TEST_ASSERT_FALSE(r.read(5, b));
  rec8(b, 6);
  nor.failWriteAfter = -1;
  TEST_ASSERT_TRUE(r.append(b));
  TEST_ASSERT_TRUE(r.read(6, b));
  TEST_ASSERT_EQUAL(6, val(b));
  TEST_ASSERT_TRUE(r.read(4, b));
}

void test_log_garbage_and_empty_flash() {
  FakeNor nor(4);
  for (auto& x : nor.m) x = 0x5A;  // not a log
  FlashLog l;
  TEST_ASSERT_TRUE(l.begin(&nor));
  TEST_ASSERT_EQUAL(0, l.head());
  uint8_t b[8];
  rec8(b, 42);
  TEST_ASSERT_TRUE(l.append(b));  // opens (erases) sector 0
  TEST_ASSERT_TRUE(l.read(0, b));
  TEST_ASSERT_EQUAL(42, val(b));
  FakeNor one(1);
  FlashLog bad;
  TEST_ASSERT_FALSE(bad.begin(&one));
  TEST_ASSERT_FALSE(bad.begin(nullptr));
}

void test_log_sector_opened_but_empty_at_reboot() {
  FakeNor nor(4);
  FlashLog l;
  l.begin(&nor);
  uint8_t b[8];
  for (uint32_t i = 0; i < kEntriesPerSector; i++) { rec8(b, i); l.append(b); }
  nor.failWriteAfter = 1;  // the next sector is erased and gets its header, the entry is cut
  rec8(b, 999);
  l.append(b);
  FlashLog r;
  r.begin(&nor);
  TEST_ASSERT_TRUE(r.head() >= kEntriesPerSector);
  TEST_ASSERT_TRUE(r.read(kEntriesPerSector - 1, b));
  TEST_ASSERT_EQUAL(kEntriesPerSector - 1, val(b));
}

static void rec16(uint8_t* o, uint32_t v) { memset(o, 0, 16); memcpy(o, &v, 4); o[15] = 0xA5; }

void test_log_16_byte_records() {
  FakeNor nor(4);
  FlashLog l;
  TEST_ASSERT_TRUE(l.begin(&nor, kHistMagic, 16));
  TEST_ASSERT_EQUAL(226, l.entriesPerSector());  // (4096 - 16) / 18
  uint8_t b[16];
  for (uint32_t i = 0; i < 700; i++) { rec16(b, i); TEST_ASSERT_TRUE(l.append(b)); }
  FlashLog r;
  TEST_ASSERT_TRUE(r.begin(&nor, kHistMagic, 16));
  TEST_ASSERT_EQUAL(700, r.head());
  for (uint32_t i = 0; i < 700; i += 41) {
    TEST_ASSERT_TRUE(r.read(i, b));
    TEST_ASSERT_EQUAL(i, val(b));
    TEST_ASSERT_EQUAL_HEX8(0xA5, b[15]);
  }
  // a torn 16 byte entry is skipped
  nor.failWriteAfter = 0;
  rec16(b, 700);
  TEST_ASSERT_FALSE(r.append(b));
  FlashLog t;
  TEST_ASSERT_TRUE(t.begin(&nor, kHistMagic, 16));
  TEST_ASSERT_EQUAL(701, t.head());
  TEST_ASSERT_FALSE(t.read(700, b));
}

void test_old_format_log_is_ignored() {
  FakeNor nor(4);
  FlashLog old;  // format 2: magic HLG1, 8 byte records
  TEST_ASSERT_TRUE(old.begin(&nor));
  uint8_t b8[8];
  for (uint32_t i = 0; i < 500; i++) { rec8(b8, i); old.append(b8); }
  History h;
  static Record t1[kT1Slots];
  h.init(t1, kT1Slots);
  h.attach(&nor);
  TEST_ASSERT_TRUE(h.logReady());
  TEST_ASSERT_EQUAL(1, h.log().head());  // only the new RunStart, nothing of the old log is read as 16 byte records
  TEST_ASSERT_EQUAL(0, h.log().oldest());
  uint8_t b[16];
  TEST_ASSERT_TRUE(h.log().read(0, b));
  TEST_ASSERT_TRUE(isMarker(unpackRecord(b)));
}

static Record g_t1b[kT1Slots];

struct Hist {
  FakeNor nor;
  History h;
  uint32_t t = 100000;
  explicit Hist(uint32_t sectors = 8) : nor(sectors) {
    TEST_ASSERT_TRUE(h.init(g_t1b, kT1Slots));
    h.attach(&nor);
  }
  void run(uint32_t slots, int16_t base = 100) {
    for (uint32_t i = 0; i < slots; i++) { h.advance(t, mk(1, (int16_t)(base + i), 50)); t += kPeriodMs; }
  }
};

static std::vector<Record> all(History& h, const Plan& p) {
  std::vector<Record> v;
  for (uint16_t i = 0; i < p.total(); i++) {
    Record r;
    TEST_ASSERT_TRUE(h.read(p, i, r));
    v.push_back(r);
  }
  return v;
}

void test_history_buckets_go_to_flash_at_once() {
  Hist x;
  x.run(30);  // 2 complete buckets, nothing aged out of tier 1 yet
  TEST_ASSERT_EQUAL(1 + 2, x.h.log().head());  // RunStart + 2 buckets
  Plan p = x.h.plan(x.t, 0);
  TEST_ASSERT_EQUAL(30, p.n1);  // flash part ends where tier 1 begins: the boundary is before slot 0
}

void test_history_plan_ordering_and_overlap() {
  Hist x;
  x.run(kT1Slots + 100);
  Plan p = x.h.plan(x.t, 0);
  // tier 1 starts at a bucket boundary, the flash part holds the buckets before it, no duplicates
  TEST_ASSERT_EQUAL(0, p.firstSeq % kBucketSlots);
  TEST_ASSERT_EQUAL(kT1Slots + 100 - p.firstSeq, p.n1);
  std::vector<Record> v = all(x.h, p);
  TEST_ASSERT_TRUE(isMarker(v[0]));  // RunStart
  const uint32_t buckets = p.n2 - 1;
  TEST_ASSERT_EQUAL(p.firstSeq / kBucketSlots, buckets);
  TEST_ASSERT_EQUAL(100 + p.firstSeq, v[p.n2].interior_dC);  // first tier-1 record follows
  TEST_ASSERT_EQUAL((int16_t)(100 + p.firstSeq - kBucketSlots + 6), v[p.n2 - 1].interior_dC);  // mean of 12 slots
  TEST_ASSERT_TRUE(v[p.n2 - 1].flags & kFlagAggregate);
  // age of the newest flash bucket = age of its first slot
  TEST_ASSERT_EQUAL(x.h.ring().ageMs(x.t, p.firstSeq - kBucketSlots), p.ageT2Ms);
}

void test_history_max_age() {
  Hist x;
  x.run(kT1Slots + 600);
  Plan a = x.h.plan(x.t, 0);
  Plan p30 = x.h.plan(x.t, 5 * 60 * 1000);  // 5 min: tier 1 only
  TEST_ASSERT_EQUAL(0, p30.n2);
  TEST_ASSERT_EQUAL(30, p30.n1);
  Plan p2h = x.h.plan(x.t, 2 * 3600 * 1000);
  TEST_ASSERT_TRUE(p2h.n2 > 0 && p2h.n2 < a.n2);
  TEST_ASSERT_EQUAL(a.n1, p2h.n1);
  Plan none = x.h.plan(x.t + 10 * 3600000u, 60000);
  TEST_ASSERT_EQUAL(0, none.total());
}

void test_history_restart_adds_run_start_and_keeps_data() {
  Hist x;
  x.run(100);
  const uint32_t before = x.h.log().head();
  History h2;
  static Record t1[kT1Slots];
  h2.init(t1, kT1Slots);
  h2.attach(&x.nor);
  TEST_ASSERT_EQUAL(before + 1, h2.log().head());
  h2.advance(5000, mk(1, 1, 1));
  Plan p = h2.plan(5000, 0);
  TEST_ASSERT_EQUAL(1, p.n1);
  TEST_ASSERT_TRUE(p.n2 >= before);  // old run is still in the stream
  Record r;
  TEST_ASSERT_TRUE(h2.read(p, p.n2 - 1, r));
  TEST_ASSERT_TRUE(isMarker(r) && !isAnchor(r));  // RunStart of the new run
}

void test_history_anchors() {
  Hist x;
  x.run(5);
  TEST_ASSERT_TRUE(x.h.setTime(1750000000u, x.t));
  TEST_ASSERT_FALSE(x.h.setTime(1000, x.t));  // below kMinEpoch
  x.run(60);
  uint8_t b[kRecordBytes];
  uint32_t anchors = 0, firstEpoch = 0;
  for (uint32_t i = x.h.log().oldest(); i < x.h.log().head(); i++) {
    TEST_ASSERT_TRUE(x.h.log().read(i, b));
    Record r = unpackRecord(b);
    if (isAnchor(r)) { if (!anchors) firstEpoch = anchorEpoch(r); anchors++; }
  }
  TEST_ASSERT_EQUAL(1, anchors);  // first one only, the clock stays consistent afterwards
  // slot 12 starts the 2nd bucket: 7 slots after setTime (now is slot 5): epoch + 70 s
  TEST_ASSERT_EQUAL(1750000000u + 7 * 10, firstEpoch);
  // a clock jump of 10 minutes writes a new anchor
  x.h.setTime(1750000000u + 600 + 65 * 10, x.t);
  x.run(30);
  anchors = 0;
  for (uint32_t i = x.h.log().oldest(); i < x.h.log().head(); i++) {
    x.h.log().read(i, b);
    if (isAnchor(unpackRecord(b))) anchors++;
  }
  TEST_ASSERT_EQUAL(2, anchors);
}

void test_history_without_partition_is_tier1_only() {
  History h;
  static Record t1[kT1Slots];
  h.init(t1, kT1Slots);
  h.attach(nullptr);
  TEST_ASSERT_FALSE(h.logReady());
  uint32_t t = 0;
  for (int i = 0; i < 400; i++) { h.advance(t, mk(1, i, 0)); t += kPeriodMs; }
  Plan p = h.plan(t, 0);
  TEST_ASSERT_EQUAL(0, p.n2);
  TEST_ASSERT_EQUAL(kT1Slots, p.n1);
}

void test_history_stall_starts_new_run() {
  Hist x;
  x.run(20);
  const uint32_t h0 = x.h.log().head();
  x.t += (kT1Slots + 50) * kPeriodMs;
  x.h.advance(x.t, mk(1, 5, 5));
  TEST_ASSERT_TRUE(x.h.log().head() > h0);
  uint8_t b[kRecordBytes];
  x.h.log().read(x.h.log().head() - 1, b);
  TEST_ASSERT_TRUE(isMarker(unpackRecord(b)));
  TEST_ASSERT_EQUAL(1, x.h.ring().count1());
}

void test_history_millis_wrap() {
  Hist x;
  x.t = 0xFFFFFFFFu - 50 * kPeriodMs;
  x.run(200);
  Plan p = x.h.plan(x.t, 0);
  TEST_ASSERT_EQUAL(200 - p.firstSeq, p.n1);
  TEST_ASSERT_EQUAL(20000, x.h.ring().ageMs(x.t, 198));
}

void test_history_flash_lap_keeps_plan_valid() {
  Hist x(3);  // 3 sectors = about 1200 entries
  x.run(kEntriesPerSector * 3 * kBucketSlots + 500);
  Plan p = x.h.plan(x.t, 0);
  TEST_ASSERT_TRUE(p.n2 > 0 && p.n2 <= 3 * kEntriesPerSector);
  std::vector<Record> v = all(x.h, p);
  TEST_ASSERT_EQUAL(p.total(), v.size());
}

struct TestSource : Source {
  History* h;
  bool ok = true;
  bool allowed() override { return ok; }
  Plan plan(uint32_t now, uint32_t maxAge) override { return h->plan(now, maxAge); }
  uint8_t read(const Plan& p, uint16_t from, Record* out, uint8_t max) override {
    uint8_t n = 0;
    for (; n < max && from + n < p.total(); n++) {
      Record x;
      if (!h->read(p, (uint16_t)(from + n), x)) x = makeInvalid();
      out[n] = x;
    }
    return n;
  }
};

void test_ble_header_and_chunks() {
  Plan p;
  p.n2 = 300;
  p.n1 = 720;
  p.ageT1Ms = 0x01020304;
  p.ageT2Ms = 7200000;
  uint8_t b[64];
  size_t n = encodeHeader(0, 9, p, b);
  TEST_ASSERT_EQUAL(19, n);
  TEST_ASSERT_EQUAL(kKindHeader, b[0]);
  TEST_ASSERT_EQUAL(0, b[1]);
  TEST_ASSERT_EQUAL(3, b[2]);
  TEST_ASSERT_EQUAL(9, b[3]);
  TEST_ASSERT_EQUAL(1020, get16(b + 4));
  TEST_ASSERT_EQUAL(300, get16(b + 6));
  TEST_ASSERT_EQUAL(0x01020304, get32(b + 8));
  TEST_ASSERT_EQUAL(7200000, get32(b + 12));
  TEST_ASSERT_EQUAL(10, b[16]);
  TEST_ASSERT_EQUAL(kBucketPeriodMs / 1000, b[17]);
  TEST_ASSERT_EQUAL(120, b[17]);  // 2-minute buckets on the wire
  TEST_ASSERT_EQUAL(16, b[18]);
  TEST_ASSERT_EQUAL(15, recordsPerChunk(244));
  TEST_ASSERT_EQUAL(1, recordsPerChunk(5));
  Record rr[2] = {makeRecord(mk(2, 100, 0)), makeRecord(mk(1, 110, 0))};
  n = encodeData(3, rr, 2, b);
  TEST_ASSERT_EQUAL(34, n);
  TEST_ASSERT_EQUAL(kKindData, b[0]);
  TEST_ASSERT_EQUAL(3, b[1]);
  TEST_ASSERT_EQUAL(110, unpackRecord(b + 2 + kRecordBytes).interior_dC);
  n = encodeEnd(4, 35, 1020, 0, b);
  TEST_ASSERT_EQUAL(7, n);
  TEST_ASSERT_EQUAL(kKindEnd, b[0]);
  TEST_ASSERT_EQUAL(35, get16(b + 2));
  TEST_ASSERT_EQUAL(1020, get16(b + 4));
  uint8_t id;
  uint16_t m;
  const uint8_t req[] = {7, 5, 0x2C, 0x01};
  TEST_ASSERT_TRUE(decodeHistoryRequest(req, 4, 7, id, m));
  TEST_ASSERT_EQUAL(5, id);
  TEST_ASSERT_EQUAL(300, m);
  const uint8_t bad[] = {7, 0, 0, 0};
  TEST_ASSERT_FALSE(decodeHistoryRequest(bad, 4, 7, id, m));
  TEST_ASSERT_FALSE(decodeHistoryRequest(req, 3, 7, id, m));
}

void test_heap_gate() {
  HeapGate g(40000, 46000);
  TEST_ASSERT_FALSE(g.update(50000));
  TEST_ASSERT_TRUE(g.update(39000));
  TEST_ASSERT_TRUE(g.refusing());
  TEST_ASSERT_FALSE(g.update(41000));  // hysteresis
  TEST_ASSERT_TRUE(g.refusing());
  TEST_ASSERT_TRUE(g.update(47000));
  TEST_ASSERT_FALSE(g.refusing());
}


struct Sink {
  std::vector<std::vector<uint8_t>> msgs;
  int failEvery = 0;  // reject every n-th attempt
  int attempts = 0;
};
static bool sinkSend(void* c, const uint8_t* d, size_t n) {
  Sink* s = (Sink*)c;
  s->attempts++;
  if (s->failEvery && s->attempts % s->failEvery == 0) return false;
  TEST_ASSERT_TRUE(n <= kMaxChunk);
  s->msgs.push_back(std::vector<uint8_t>(d, d + n));
  return true;
}


void test_download_full_with_retries() {
  Hist x;
  x.run(kT1Slots + 600);
  TestSource src;
  src.h = &x.h;
  Download d;
  Plan p = src.plan(x.t, 0);
  d.start(7, p, 244, x.t);
  Sink sink;
  sink.failEvery = 3;
  int ticks = 0;
  Download::Outcome o = Download::None;
  while (o == Download::None && ticks < 1000) { o = d.step(src, x.t + ticks * 100, sinkSend, &sink); ticks++; }
  TEST_ASSERT_EQUAL(Download::Finished, o);
  TEST_ASSERT_FALSE(d.active());
  TEST_ASSERT_EQUAL(kKindHeader, sink.msgs.front()[0]);
  TEST_ASSERT_EQUAL(kKindEnd, sink.msgs.back()[0]);
  uint32_t recs = 0;
  for (size_t i = 0; i < sink.msgs.size(); i++) {
    TEST_ASSERT_EQUAL((uint8_t)i, sink.msgs[i][1]);
    if (sink.msgs[i][0] == kKindData) recs += (sink.msgs[i].size() - 2) / kRecordBytes;
  }
  TEST_ASSERT_EQUAL(p.total(), recs);
  const std::vector<uint8_t>& e = sink.msgs.back();
  TEST_ASSERT_EQUAL(sink.msgs.size() - 1, get16(&e[2]));
  TEST_ASSERT_EQUAL(p.total(), get16(&e[4]));
  TEST_ASSERT_EQUAL(p.total(), get16(&sink.msgs.front()[4]));
  const std::vector<uint8_t>& last = sink.msgs[sink.msgs.size() - 2];
  Record lr = unpackRecord(&last[last.size() - kRecordBytes]);
  TEST_ASSERT_EQUAL((int16_t)(100 + kT1Slots + 600 - 1), lr.interior_dC);
}

void test_download_small_mtu_and_empty() {
  Hist x;
  TestSource src;
  src.h = &x.h;
  Download d;
  Sink sink;
  d.start(1, src.plan(0, 0), 20, 0);  // empty history: header + end only
  TEST_ASSERT_EQUAL(Download::Finished, d.step(src, 0, sinkSend, &sink));
  TEST_ASSERT_EQUAL(2, sink.msgs.size());
  x.run(5);
  Sink s2;
  Plan p = src.plan(x.t, 0);
  d.start(2, p, 36, x.t);  // 2 records per chunk
  Download::Outcome o = Download::None;
  while (o == Download::None) o = d.step(src, x.t, sinkSend, &s2);
  TEST_ASSERT_EQUAL(1 + (p.total() + 1) / 2 + 1, s2.msgs.size());
  for (auto& m : s2.msgs) TEST_ASSERT_TRUE(m.size() <= 36);
}

void test_download_stall_aborts() {
  Hist x;
  x.run(50);
  TestSource src;
  src.h = &x.h;
  Download d;
  Sink sink;
  sink.failEvery = 1;
  d.start(3, src.plan(x.t, 0), 244, x.t);
  TEST_ASSERT_EQUAL(Download::None, d.step(src, x.t + 5000, sinkSend, &sink));
  TEST_ASSERT_TRUE(d.active());
  TEST_ASSERT_EQUAL(Download::Stalled, d.step(src, x.t + kStallMs, sinkSend, &sink));
  TEST_ASSERT_FALSE(d.active());
}

void test_download_survives_millis_wrap_and_running_sampler() {
  Hist x;
  x.t = 0xFFFFFFFFu - 100 * kPeriodMs;
  x.run(kT1Slots + 30);
  TestSource src;
  src.h = &x.h;
  Download d;
  Sink sink;
  sink.failEvery = 2;
  d.start(4, src.plan(x.t, 0), 244, x.t);
  int ticks = 0;
  Download::Outcome o = Download::None;
  while (o == Download::None && ticks < 1000) {
    if (ticks == 3) x.run(1);
    o = d.step(src, x.t, sinkSend, &sink);
    ticks++;
  }
  TEST_ASSERT_EQUAL(Download::Finished, o);
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_record_size_and_pack);
  RUN_TEST(test_outside_encoding);
  RUN_TEST(test_bucket_aggregates_voltage_and_solar);
  RUN_TEST(test_log_16_byte_records);
  RUN_TEST(test_old_format_log_is_ignored);
  RUN_TEST(test_log_append_read_and_reboot);
  RUN_TEST(test_log_wraps_and_drops_oldest);
  RUN_TEST(test_log_torn_entry_is_skipped);
  RUN_TEST(test_log_garbage_and_empty_flash);
  RUN_TEST(test_log_sector_opened_but_empty_at_reboot);
  RUN_TEST(test_history_buckets_go_to_flash_at_once);
  RUN_TEST(test_history_plan_ordering_and_overlap);
  RUN_TEST(test_history_max_age);
  RUN_TEST(test_history_restart_adds_run_start_and_keeps_data);
  RUN_TEST(test_history_anchors);
  RUN_TEST(test_history_without_partition_is_tier1_only);
  RUN_TEST(test_history_stall_starts_new_run);
  RUN_TEST(test_history_millis_wrap);
  RUN_TEST(test_history_flash_lap_keeps_plan_valid);
  RUN_TEST(test_ble_header_and_chunks);
  RUN_TEST(test_heap_gate);
  RUN_TEST(test_download_full_with_retries);
  RUN_TEST(test_download_small_mtu_and_empty);
  RUN_TEST(test_download_stall_aborts);
  RUN_TEST(test_download_survives_millis_wrap_and_running_sampler);
  return UNITY_END();
}
