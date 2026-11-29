#include <unity.h>
#include <stdio.h>
#include <string.h>
#include <vector>
#include "../../lib/webasto_core/history_download.h"

using namespace wh::hist;

void setUp() {}
void tearDown() {}

static Record g_t1[kT1Slots];
static Record g_t2[kT2Slots];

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

static Ring* newRing() {
  static Ring r;
  memset(g_t1, 0, sizeof(g_t1));
  memset(g_t2, 0, sizeof(g_t2));
  TEST_ASSERT_TRUE(r.init(g_t1, kT1Slots, g_t2, kT2Slots));
  return &r;
}

static std::vector<Record> readAll(const Ring& r, const Plan& p) {
  std::vector<Record> v;
  for (uint16_t i = 0; i < p.total(); i++) {
    Record x;
    TEST_ASSERT_TRUE(r.read(p, i, x));
    v.push_back(x);
  }
  return v;
}

void test_record_size_and_pack() {
  TEST_ASSERT_EQUAL(8, sizeof(Record));
  Record r = makeRecord(mk(2, -123, 215, 100, 4321));
  uint8_t b[8];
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

void test_ordering_tier1_only() {
  Ring* r = newRing();
  uint32_t t = 1000;
  for (int i = 0; i < 100; i++) {
    r->advance(t, mk(1, (int16_t)(100 + i), 50));
    t += kPeriodMs;
  }
  Plan p = r->makePlan(t - kPeriodMs, 0);
  TEST_ASSERT_EQUAL(100, p.n1);
  TEST_ASSERT_EQUAL(0, p.n2);
  std::vector<Record> v = readAll(*r, p);
  for (int i = 0; i < 100; i++) TEST_ASSERT_EQUAL(100 + i, v[i].interior_dC);
  TEST_ASSERT_EQUAL(0, p.ageT1Ms);
}

void test_empty() {
  Ring* r = newRing();
  Plan p = r->makePlan(5000, 0);
  TEST_ASSERT_EQUAL(0, p.total());
  TEST_ASSERT_TRUE(r->empty());
}

void test_tier_handover_and_aggregation() {
  Ring* r = newRing();
  uint32_t t = 0;
  const uint32_t B = kBucketSlots;
  for (uint32_t i = 0; i < kT1Slots + 2 * B; i++) {
    Sample s = mk(i == 2 ? 2 : 1, (int16_t)(100 + i), 20, (uint8_t)(i * 2), (uint16_t)(i * 3));
    r->advance(t, s);
    t += kPeriodMs;
  }
  TEST_ASSERT_EQUAL(kT1Slots, r->count1());
  TEST_ASSERT_EQUAL(2, r->count2());
  Plan p = r->makePlan(t - kPeriodMs, 0);
  TEST_ASSERT_EQUAL(2, p.n2);
  TEST_ASSERT_EQUAL(kT1Slots, p.n1);
  Record b0, b1;
  TEST_ASSERT_TRUE(r->read(p, 0, b0));
  TEST_ASSERT_TRUE(r->read(p, 1, b1));
  TEST_ASSERT_EQUAL(2, phaseOf(b0));  // a heating bucket stays a heating bucket
  TEST_ASSERT_EQUAL(1, phaseOf(b1));
  // interior 100..100+B-1: mean 100 + (B-1)/2, a .5 is rounded up (B even: 100 + B/2)
  TEST_ASSERT_EQUAL(0, B % 2);
  TEST_ASSERT_EQUAL(100 + B / 2, b0.interior_dC);
  TEST_ASSERT_EQUAL((B - 1) * 3, b0.fuelUsedMl);  // max
  TEST_ASSERT_EQUAL(B - 1, b0.powerRaw);          // mean of 0,2,..,2(B-1) = B-1
  TEST_ASSERT_EQUAL(B, b0.weight);
  TEST_ASSERT_TRUE(b0.flags & kFlagAggregate);
  Record f;
  TEST_ASSERT_TRUE(r->read(p, 2, f));  // first tier-1 record follows the last bucket
  TEST_ASSERT_EQUAL(100 + 2 * B, f.interior_dC);
  TEST_ASSERT_EQUAL((kT1Slots + 2 * B - 1 - B) * kPeriodMs, p.ageT2Ms);
}

void test_partial_bucket_in_download() {
  Ring* r = newRing();
  uint32_t t = 0;
  for (uint32_t i = 0; i < kT1Slots + kBucketSlots + 2u; i++) {  // bucket 0 complete, bucket 1 holds 2
    r->advance(t, mk(1, 200, 50));
    t += kPeriodMs;
  }
  Plan p = r->makePlan(t - kPeriodMs, 0);
  TEST_ASSERT_EQUAL(2, p.n2);  // includes the accumulator
  Record b1;
  TEST_ASSERT_TRUE(r->read(p, 1, b1));
  TEST_ASSERT_EQUAL(2, b1.weight);
  TEST_ASSERT_EQUAL(200, b1.interior_dC);
}

void test_invalid_slots_and_gap_catchup() {
  Ring* r = newRing();
  uint32_t t = 0;
  r->advance(t, mk(1, 200, 50));
  t += kPeriodMs;
  Sample bad;  // invalid
  r->advance(t, bad);
  t += kPeriodMs;
  t += 4 * kPeriodMs;  // the caller stalls: missed slots are invalid, the first one carries the sample
  uint32_t n = r->advance(t, mk(1, 210, 50));
  TEST_ASSERT_EQUAL(5, n);
  Plan p = r->makePlan(t, 0);
  TEST_ASSERT_EQUAL(7, p.n1);
  std::vector<Record> v = readAll(*r, p);
  TEST_ASSERT_TRUE(isValid(v[0]));
  TEST_ASSERT_FALSE(isValid(v[1]));
  TEST_ASSERT_TRUE(isValid(v[2]));
  TEST_ASSERT_FALSE(isValid(v[3]));
  TEST_ASSERT_FALSE(isValid(v[6]));
  TEST_ASSERT_EQUAL(kUnknownDC, v[1].interior_dC);
}

void test_bucket_all_invalid_and_unknown_values() {
  Ring* r = newRing();
  uint32_t t = 0;
  Sample bad;
  for (uint32_t i = 0; i < kT1Slots + 2u * kBucketSlots; i++) {
    if (i < kBucketSlots) r->advance(t, bad);
    else r->advance(t, mk(1, i == kBucketSlots ? kUnknownDC : 150, kUnknownDC));
    t += kPeriodMs;
  }
  Plan p = r->makePlan(t - kPeriodMs, 0);
  Record b0, b1;
  r->read(p, 0, b0);
  r->read(p, 1, b1);
  TEST_ASSERT_FALSE(isValid(b0));
  TEST_ASSERT_TRUE(isValid(b1));
  TEST_ASSERT_EQUAL(150, b1.interior_dC);  // the unknown slot does not pull the mean down
  TEST_ASSERT_EQUAL(0xFF, b1.outsideRaw);
}

void test_phase_dominant_without_heating() {
  Acc a;
  a.reset(0);
  a.add(makeRecord(mk(1, 100, 0)));
  a.add(makeRecord(mk(4, 100, 0)));
  a.add(makeRecord(mk(4, 100, 0)));
  TEST_ASSERT_EQUAL(4, phaseOf(a.finish()));
}

void test_max_age_filter() {
  Ring* r = newRing();
  uint32_t t = 0;
  for (uint32_t i = 0; i < kT1Slots + 10u * kBucketSlots; i++) {  // 10 buckets in tier 2
    r->advance(t, mk(1, (int16_t)i, 50));
    t += kPeriodMs;
  }
  uint32_t now = t - kPeriodMs + 3000;  // 3 s after the newest sample
  Plan all = r->makePlan(now, 0);
  TEST_ASSERT_EQUAL(10, all.n2);
  TEST_ASSERT_EQUAL(kT1Slots, all.n1);
  // 5 min = 300 s: 3 s + 29 * 10 s = 293 s fits, 30 * 10 s does not -> 30 slots
  Plan p5 = r->makePlan(now, 5 * 60000);
  TEST_ASSERT_EQUAL(0, p5.n2);
  TEST_ASSERT_EQUAL(30, p5.n1);
  Record f;
  r->read(p5, 0, f);
  TEST_ASSERT_EQUAL(kT1Slots + 10 * kBucketSlots - 30, f.interior_dC);
  Plan p2 = r->makePlan(now, kT1Slots * kPeriodMs + 5 * 60000UL);  // all of tier 1 and 5 min of tier 2
  TEST_ASSERT_EQUAL(kT1Slots, p2.n1);
  TEST_ASSERT_TRUE(p2.n2 > 0 && p2.n2 < 10);
  Plan none = r->makePlan(now + 3600000UL, 60000);
  TEST_ASSERT_EQUAL(0, none.total());
}

void test_wraparound_tier2() {
  Ring* r = newRing();
  uint32_t t = 0;
  const uint32_t slots = (uint32_t)kT1Slots + (uint32_t)kT2Slots * kBucketSlots + 5 * kBucketSlots + 3;
  for (uint32_t i = 0; i < slots; i++) {
    r->advance(t, mk(1, (int16_t)(i / kBucketSlots % 1000), 50));
    t += kPeriodMs;
  }
  TEST_ASSERT_EQUAL(kT2Slots, r->count2());
  Plan p = r->makePlan(t - kPeriodMs, 0);
  TEST_ASSERT_EQUAL(kT2Slots + 1, p.n2);  // + partial accumulator
  std::vector<Record> v = readAll(*r, p);
  for (size_t i = 1; i < p.n2; i++) TEST_ASSERT_EQUAL((v[i - 1].interior_dC + 1) % 1000, v[i].interior_dC);
}

void test_48h_simulation() {
  Ring* r = newRing();
  const uint32_t period = kPeriodMs;
  uint32_t t = 12345;
  const uint32_t total = (48UL * 3600 * 1000) / period;
  for (uint32_t i = 0; i < total; i++) {
    const uint32_t min = i * period / 60000;
    const bool heat = (min % 180) < 20;
    Sample s = mk(heat ? 2 : 1, (int16_t)(150 + (i % 50)), 30, heat ? 90 : 0, (uint16_t)(i % 5000));
    if (i % 997 == 0) s.valid = false;
    r->advance(t, s);
    t += period;
    TEST_ASSERT_TRUE(r->count1() <= kT1Slots);
    TEST_ASSERT_TRUE(r->count2() <= kT2Slots);
  }
  uint32_t now = t - period;
  Plan p = r->makePlan(now, 0);
  TEST_ASSERT_EQUAL(kT1Slots, p.n1);
  TEST_ASSERT_TRUE(p.n2 >= kT2Slots - 1);
  const uint32_t span = p.ageT2Ms + (uint32_t)(p.n2 - 1) * kBucketSlots * period;
  TEST_ASSERT_TRUE(span >= 23UL * 3600 * 1000);
  TEST_ASSERT_TRUE(span <= 25UL * 3600 * 1000);
  Record x;
  uint32_t prevAge = 0xFFFFFFFFu;
  int heatBuckets = 0;
  for (uint16_t i = 0; i < p.total(); i++) {
    TEST_ASSERT_TRUE(r->read(p, i, x));
    uint32_t age = i < p.n2 ? p.ageT2Ms + (uint32_t)(p.n2 - 1 - i) * kBucketSlots * period
                            : p.ageT1Ms + (uint32_t)(p.n2 + p.n1 - 1 - i) * period;
    TEST_ASSERT_TRUE(age < prevAge);
    prevAge = age;
    if (i < p.n2 && isValid(x) && phaseOf(x) == 2) heatBuckets++;
  }
  TEST_ASSERT_TRUE(heatBuckets > 20);
}

void test_millis_wrap() {
  Ring* r = newRing();
  uint32_t t = 0xFFFFFFFFu - 25 * kPeriodMs + 1;  // wraps after 25 slots
  for (int i = 0; i < 100; i++) {
    r->advance(t, mk(1, (int16_t)i, 50));
    t += kPeriodMs;
  }
  uint32_t now = t - kPeriodMs + 4000;
  Plan p = r->makePlan(now, 0);
  TEST_ASSERT_EQUAL(100, p.n1);
  TEST_ASSERT_EQUAL(4000, p.ageT1Ms);
  TEST_ASSERT_EQUAL(4000 + 99 * kPeriodMs, r->ageMs(now, 0));
  Plan q = r->makePlan(now, 4000 + 10 * kPeriodMs);
  TEST_ASSERT_EQUAL(11, q.n1);
  Record f;
  r->read(q, 0, f);
  TEST_ASSERT_EQUAL(89, f.interior_dC);
}

void test_stall_longer_than_tier1_resyncs() {
  Ring* r = newRing();
  r->advance(0, mk(1, 1, 1));
  uint32_t n = r->advance(100UL * 3600 * 1000, mk(1, 2, 2));  // 100 h later
  TEST_ASSERT_TRUE(n <= (uint32_t)kT1Slots + kBucketSlots + 1);
  Plan p = r->makePlan(100UL * 3600 * 1000, 0);
  TEST_ASSERT_TRUE(p.n1 > 0);
  Record x;
  TEST_ASSERT_TRUE(r->read(p, (uint16_t)(p.total() - 1), x));
}

void test_read_after_aging_out() {
  Ring* r = newRing();
  uint32_t t = 0;
  for (uint32_t i = 0; i < kT1Slots; i++) { r->advance(t, mk(1, (int16_t)i, 50)); t += kPeriodMs; }
  Plan p = r->makePlan(t, 0);
  for (int i = 0; i < 3; i++) { r->advance(t, mk(1, 999, 50)); t += kPeriodMs; }  // slot 0 is overwritten
  Record x;
  TEST_ASSERT_FALSE(r->read(p, 0, x));
  TEST_ASSERT_TRUE(r->read(p, 3, x));
  TEST_ASSERT_EQUAL(3, x.interior_dC);
}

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
  TEST_ASSERT_EQUAL(1, b[2]);
  TEST_ASSERT_EQUAL(9, b[3]);
  TEST_ASSERT_EQUAL(1020, get16(b + 4));
  TEST_ASSERT_EQUAL(300, get16(b + 6));
  TEST_ASSERT_EQUAL(0x01020304, get32(b + 8));
  TEST_ASSERT_EQUAL(7200000, get32(b + 12));
  TEST_ASSERT_EQUAL(10, b[16]);
  TEST_ASSERT_EQUAL(kBucketPeriodMs / 1000, b[17]);
  TEST_ASSERT_EQUAL(240, b[17]);  // 4-minute buckets on the wire
  TEST_ASSERT_EQUAL(8, b[18]);
  TEST_ASSERT_EQUAL(30, recordsPerChunk(244));
  TEST_ASSERT_EQUAL(1, recordsPerChunk(5));
  Record rr[2] = {makeRecord(mk(2, 100, 0)), makeRecord(mk(1, 110, 0))};
  n = encodeData(3, rr, 2, b);
  TEST_ASSERT_EQUAL(18, n);
  TEST_ASSERT_EQUAL(kKindData, b[0]);
  TEST_ASSERT_EQUAL(3, b[1]);
  TEST_ASSERT_EQUAL(110, unpackRecord(b + 10).interior_dC);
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

void test_full_download_chunk_count() {
  const size_t per = recordsPerChunk(244);
  const size_t chunks = (size_t)(kT1Slots + kT2Slots + per - 1) / per;
  TEST_ASSERT_EQUAL((kT1Slots + kT2Slots + 29) / 30, chunks);
  TEST_ASSERT_EQUAL(18, chunks);  // 533 records / 30
}

void test_sizes_24h_in_4264_bytes() {
  TEST_ASSERT_EQUAL(240000, kBucketPeriodMs);
  TEST_ASSERT_EQUAL(30UL * 60000UL, (uint32_t)kT1Slots * kPeriodMs);  // tier 1: 30 min
  const uint32_t day = 24UL * 3600000UL, rest = day - (uint32_t)kT1Slots * kPeriodMs;
  TEST_ASSERT_EQUAL((rest + kBucketPeriodMs - 1) / kBucketPeriodMs, kT2Slots);  // tier 2: the rest of 24 h
  TEST_ASSERT_TRUE((uint32_t)kT2Slots * kBucketPeriodMs >= rest);
  TEST_ASSERT_EQUAL(4264, (size_t)(kT1Slots + kT2Slots) * kRecordBytes);
}

void test_choose_sizes() {
  Sizes f, h, q;
  f.t1 = kT1Slots;
  f.t2 = kT2Slots;
  h.t1 = kT1Slots / 2;
  h.t2 = kT2Slots / 2;
  q.t1 = kT1Slots / 4;
  q.t2 = kT2Slots / 4;
  const size_t full = f.bytes(), half = h.bytes(), quarter = q.bytes();
  TEST_ASSERT_EQUAL((kT1Slots + kT2Slots) * kRecordBytes, full);
  TEST_ASSERT_TRUE(half < full && quarter < half && quarter > 0);
  const size_t m = 24 * 1024;
  Sizes s = chooseSizes(100000, 60000, m);
  TEST_ASSERT_EQUAL(kT1Slots, s.t1);
  TEST_ASSERT_EQUAL(kT2Slots, s.t2);
  s = chooseSizes(m + full, m + full, m);  // exactly the margin left: full
  TEST_ASSERT_EQUAL(kT1Slots, s.t1);
  s = chooseSizes(m + full - 1, 60000, m);  // full does not leave the margin, half does
  TEST_ASSERT_EQUAL(kT1Slots / 2, s.t1);
  TEST_ASSERT_EQUAL(kT2Slots / 2, s.t2);
  s = chooseSizes(m + half - 1, 60000, m);  // quarter fits
  TEST_ASSERT_EQUAL(kT1Slots / 4, s.t1);
  TEST_ASSERT_EQUAL(kT2Slots / 4, s.t2);
  s = chooseSizes(m + quarter - 1, 60000, m);  // nothing fits
  TEST_ASSERT_EQUAL(0, s.t1);
  s = chooseSizes(m - 1, 60000, m);  // already under the margin (no unsigned underflow)
  TEST_ASSERT_EQUAL(0, s.t1);
  s = chooseSizes(200000, half - 1, m);  // largest block too small for full and half
  TEST_ASSERT_EQUAL(kT1Slots / 4, s.t1);
  s = chooseSizes(200000, quarter - 1, m);  // too small for everything
  TEST_ASSERT_EQUAL(0, s.t1);
}

void test_alloc_trigger_mqtt() {
  AllocTrigger a(60000, 10000);
  const uint32_t t0 = 0xFFFFFFFFu - 20000;  // survives the millis() wrap
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, a.update(t0, 0));
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, a.update(t0 + 15000, 1));  // WiFi up (PEAP done)
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, a.update(t0 + 20000, 2));  // MQTT up: settle first
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, a.update(t0 + 29999, 2));
  TEST_ASSERT_EQUAL(AllocTrigger::Mqtt, a.update(t0 + 30000, 2));
  TEST_ASSERT_EQUAL(AllocTrigger::Mqtt, a.update(t0 + 31000, 0));  // stays due after a later disconnect
}

void test_alloc_trigger_wifi_only_and_no_wifi() {
  AllocTrigger a(60000, 10000);
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, a.update(1000, 0));
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, a.update(50000, 1));        // WiFi, broker never answers
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, a.update(70000, 1));        // 60 s counts from the WiFi connect
  TEST_ASSERT_EQUAL(AllocTrigger::WifiOnly, a.update(110000, 0));
  AllocTrigger b(60000, 10000);
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, b.update(1000, 0));
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, b.update(60999, 0));
  TEST_ASSERT_EQUAL(AllocTrigger::NoWifi, b.update(61000, 0));        // 60 s after the first call
  AllocTrigger c(60000, 10000);
  c.update(0, 0);
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, c.update(55000, 2));        // WiFi + MQTT just before the deadline
  TEST_ASSERT_EQUAL(AllocTrigger::NotYet, c.update(61000, 2));        // the no-WiFi deadline no longer applies
  TEST_ASSERT_EQUAL(AllocTrigger::Mqtt, c.update(65000, 2));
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


struct TestSource : Source {
  Ring* ring;
  bool ok = true;
  bool allowed() override { return ok; }
  Plan plan(uint32_t now, uint32_t maxAge) override { return ring->makePlan(now, maxAge); }
  uint8_t read(const Plan& p, uint16_t from, Record* out, uint8_t max) override {
    uint8_t n = 0;
    for (; n < max && from + n < p.total(); n++) {
      Record x;
      if (!ring->read(p, (uint16_t)(from + n), x)) x = makeInvalid();
      out[n] = x;
    }
    return n;
  }
};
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

static void fillRing(Ring* r, uint32_t slots, uint32_t& t) {
  for (uint32_t i = 0; i < slots; i++) { r->advance(t, mk(1, (int16_t)(i % 3000), 50)); t += kPeriodMs; }
}

void test_download_full_with_retries() {
  Ring* r = newRing();
  uint32_t t = 0;
  fillRing(r, kT1Slots + 600, t);
  TestSource src;
  src.ring = r;
  Download d;
  Plan p = src.plan(t, 0);
  d.start(7, p, 244, t);
  Sink sink;
  sink.failEvery = 3;
  int ticks = 0;
  Download::Outcome o = Download::None;
  while (o == Download::None && ticks < 1000) { o = d.step(src, t + ticks * 100, sinkSend, &sink); ticks++; }
  TEST_ASSERT_EQUAL(Download::Finished, o);
  TEST_ASSERT_FALSE(d.active());
  // header + data + end, sequence numbers consecutive, record count matches
  TEST_ASSERT_EQUAL(kKindHeader, sink.msgs.front()[0]);
  TEST_ASSERT_EQUAL(kKindEnd, sink.msgs.back()[0]);
  uint32_t recs = 0;
  for (size_t i = 0; i < sink.msgs.size(); i++) {
    TEST_ASSERT_EQUAL((uint8_t)i, sink.msgs[i][1]);
    if (sink.msgs[i][0] == kKindData) recs += (sink.msgs[i].size() - 2) / 8;
  }
  TEST_ASSERT_EQUAL(p.total(), recs);
  const std::vector<uint8_t>& e = sink.msgs.back();
  TEST_ASSERT_EQUAL(sink.msgs.size() - 1, get16(&e[2]));
  TEST_ASSERT_EQUAL(p.total(), get16(&e[4]));
  TEST_ASSERT_EQUAL(p.total(), get16(&sink.msgs.front()[4]));
  // content in order: last data record is the newest slot
  const std::vector<uint8_t>& last = sink.msgs[sink.msgs.size() - 2];
  Record lr = unpackRecord(&last[last.size() - 8]);
  TEST_ASSERT_EQUAL((kT1Slots + 600 - 1) % 3000, lr.interior_dC);
}

void test_download_small_mtu_and_empty() {
  Ring* r = newRing();
  uint32_t t = 0;
  TestSource src;
  src.ring = r;
  Download d;
  Sink sink;
  d.start(1, src.plan(0, 0), 20, 0);  // empty history: header + end only
  TEST_ASSERT_EQUAL(Download::Finished, d.step(src, 0, sinkSend, &sink));
  TEST_ASSERT_EQUAL(2, sink.msgs.size());
  fillRing(r, 5, t);
  Sink s2;
  d.start(2, src.plan(t, 0), 20, t);  // 2 records per chunk
  Download::Outcome o = Download::None;
  while (o == Download::None) o = d.step(src, t, sinkSend, &s2);
  TEST_ASSERT_EQUAL(1 + 3 + 1, s2.msgs.size());
  for (auto& m : s2.msgs) TEST_ASSERT_TRUE(m.size() <= 20);
}

void test_download_stall_aborts() {
  Ring* r = newRing();
  uint32_t t = 0;
  fillRing(r, 50, t);
  TestSource src;
  src.ring = r;
  Download d;
  Sink sink;
  sink.failEvery = 1;  // nothing is ever accepted
  d.start(3, src.plan(t, 0), 244, t);
  TEST_ASSERT_EQUAL(Download::None, d.step(src, t + 5000, sinkSend, &sink));
  TEST_ASSERT_TRUE(d.active());
  TEST_ASSERT_EQUAL(Download::Stalled, d.step(src, t + kStallMs, sinkSend, &sink));
  TEST_ASSERT_FALSE(d.active());
}

void test_download_survives_millis_wrap_and_aging() {
  Ring* r = newRing();
  uint32_t t = 0xFFFFFFFFu - 100 * kPeriodMs;
  fillRing(r, kT1Slots + 30, t);
  TestSource src;
  src.ring = r;
  Download d;
  Sink sink;
  sink.failEvery = 2;
  d.start(4, src.plan(t, 0), 244, t);
  int ticks = 0;
  Download::Outcome o = Download::None;
  while (o == Download::None && ticks < 1000) {
    if (ticks == 3) { r->advance(t, mk(1, 1, 1)); t += kPeriodMs; }  // sampler keeps running meanwhile
    o = d.step(src, t, sinkSend, &sink);
    ticks++;
  }
  TEST_ASSERT_EQUAL(Download::Finished, o);
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_record_size_and_pack);
  RUN_TEST(test_outside_encoding);
  RUN_TEST(test_ordering_tier1_only);
  RUN_TEST(test_empty);
  RUN_TEST(test_tier_handover_and_aggregation);
  RUN_TEST(test_partial_bucket_in_download);
  RUN_TEST(test_invalid_slots_and_gap_catchup);
  RUN_TEST(test_bucket_all_invalid_and_unknown_values);
  RUN_TEST(test_phase_dominant_without_heating);
  RUN_TEST(test_max_age_filter);
  RUN_TEST(test_wraparound_tier2);
  RUN_TEST(test_48h_simulation);
  RUN_TEST(test_millis_wrap);
  RUN_TEST(test_stall_longer_than_tier1_resyncs);
  RUN_TEST(test_read_after_aging_out);
  RUN_TEST(test_ble_header_and_chunks);
  RUN_TEST(test_full_download_chunk_count);
  RUN_TEST(test_sizes_24h_in_4264_bytes);
  RUN_TEST(test_choose_sizes);
  RUN_TEST(test_alloc_trigger_mqtt);
  RUN_TEST(test_alloc_trigger_wifi_only_and_no_wifi);
  RUN_TEST(test_heap_gate);
  RUN_TEST(test_download_full_with_retries);
  RUN_TEST(test_download_small_mtu_and_empty);
  RUN_TEST(test_download_stall_aborts);
  RUN_TEST(test_download_survives_millis_wrap_and_aging);
  return UNITY_END();
}
