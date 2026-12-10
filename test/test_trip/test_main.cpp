#include <unity.h>
#include <string.h>
#include <vector>
#include "../../lib/webasto_core/trip_ble.h"
#include "../../lib/webasto_core/trip_log.h"

using namespace wh::trip;
using wh::hist::NorIo;
using wh::hist::kSectorBytes;

void setUp() {}
void tearDown() {}

struct FakeNor : NorIo {
  std::vector<uint8_t> m;
  uint32_t n;
  explicit FakeNor(uint32_t sectors) : m(sectors * kSectorBytes, 0xFF), n(sectors) {}
  uint32_t sectorCount() override { return n; }
  bool read(uint32_t off, void* b, size_t l) override { memcpy(b, &m[off], l); return true; }
  bool write(uint32_t off, const void* b, size_t l) override {
    for (size_t i = 0; i < l; i++) m[off + i] &= ((const uint8_t*)b)[i];
    return true;
  }
  bool eraseSector(uint32_t s) override { memset(&m[s * kSectorBytes], 0xFF, kSectorBytes); return true; }
};

// Drives a detector with a car: 100 ms frames.
struct Car {
  Detector d;
  uint32_t t = 1000;
  uint32_t km = 296314;
  bool ign = false, eng = false, bus = true, home = false;
  uint16_t speed = 0;
  std::vector<Event> ev;
  Input in() const {
    Input i;
    i.nowMs = t;
    i.ignFresh = bus;
    i.ignitionOn = ign;
    i.engineRunning = eng;
    i.speedFresh = bus && ign;
    i.speed_dKmh = speed;
    i.odoFresh = bus;
    i.odo_km = km;
    i.homeWifi = home;
    return i;
  }
  void run(uint32_t ms) {
    for (uint32_t k = 0; k < ms; k += 100) {
      Event e = d.step(in());
      if (e.kind != Event::None) ev.push_back(e);
      t += 100;
    }
  }
};

void test_normal_trip() {
  Car c;
  c.run(2000);                       // parked, bus asleep (no frames fresh would be bus=false; here ign off)
  c.ign = true; c.run(3000);         // ignition on
  TEST_ASSERT_EQUAL(0, c.ev.size());
  c.eng = true; c.run(2000);         // engine running, standing
  TEST_ASSERT_EQUAL(0, c.ev.size());
  c.speed = 300; c.run(5000);        // driving
  TEST_ASSERT_EQUAL(1, c.ev.size());
  TEST_ASSERT_EQUAL(Event::Start, c.ev[0].kind);
  TEST_ASSERT_EQUAL(296314, c.ev[0].km);
  c.km += 42; c.run(60000);
  c.speed = 0; c.eng = false; c.run(1500);   // engine off, ignition still on: not the end
  TEST_ASSERT_EQUAL(1, c.ev.size());
  c.ign = false; c.run(2500);
  TEST_ASSERT_EQUAL(2, c.ev.size());
  TEST_ASSERT_EQUAL(Event::End, c.ev[1].kind);
  TEST_ASSERT_EQUAL(296356, c.ev[1].km);
  TEST_ASSERT_FALSE(c.d.armed());
}

void test_no_movement_no_trip() {
  Car c;
  c.ign = true; c.eng = true; c.run(120000);  // idling for 2 minutes (heater warm-up, radio)
  c.eng = false; c.run(3000);
  c.ign = false; c.run(5000);
  TEST_ASSERT_EQUAL(0, c.ev.size());
  TEST_ASSERT_FALSE(c.d.armed());
}

void test_stall_and_restart_is_one_trip() {
  Car c;
  c.ign = true; c.eng = true; c.speed = 300; c.run(5000);
  TEST_ASSERT_EQUAL(1, c.ev.size());
  c.speed = 0; c.eng = false; c.run(8000);   // stalled at a junction, ignition on
  c.eng = true; c.run(2000);
  c.speed = 200; c.km += 3; c.run(5000);
  TEST_ASSERT_EQUAL(1, c.ev.size());
  c.speed = 0; c.eng = false; c.ign = false; c.run(2500);
  TEST_ASSERT_EQUAL(2, c.ev.size());
}

void test_odometer_change_starts_trip_without_speed() {
  Car c;
  c.ign = true; c.eng = true; c.run(2000);
  c.km += 1; c.run(500);
  TEST_ASSERT_EQUAL(1, c.ev.size());
  TEST_ASSERT_EQUAL(296314, c.ev[0].km);
}

void test_bus_silence_ends_trip() {
  Car c;
  c.ign = true; c.eng = true; c.speed = 300; c.run(5000);
  c.km += 10; c.run(2000);
  c.bus = false; c.run(19000);
  TEST_ASSERT_EQUAL(1, c.ev.size());
  c.run(2000);
  TEST_ASSERT_EQUAL(2, c.ev.size());
  TEST_ASSERT_EQUAL(296324, c.ev[1].km);
}

void test_vehicle_on_with_ignition_only_has_no_cap() {
  Car c;
  c.ign = true; c.run(1000);
  TEST_ASSERT_TRUE(c.d.vehicleOn());
  c.run(3 * 3600000UL);  // ignition without engine for hours
  TEST_ASSERT_TRUE(c.d.vehicleOn());
  c.eng = true; c.run(200);
  TEST_ASSERT_TRUE(c.d.vehicleOn());
  c.eng = false; c.run(200);
  TEST_ASSERT_TRUE(c.d.vehicleOn());
  c.ign = false; c.run(200);
  TEST_ASSERT_FALSE(c.d.vehicleOn());
  c.ign = true; c.run(200);
  TEST_ASSERT_TRUE(c.d.vehicleOn());
  c.bus = false; c.run(300);
  TEST_ASSERT_FALSE(c.d.vehicleOn());  // stale frames never hold the receiver awake
}

void test_odometer_glitch_is_ignored() {
  Car c;
  c.ign = true; c.eng = true; c.speed = 300; c.run(5000);
  c.km = 5; c.run(300);      // garbage frame
  c.km = 296320; c.run(300);
  c.ign = false; c.run(2500);
  TEST_ASSERT_EQUAL(2, c.ev.size());
  TEST_ASSERT_EQUAL(296320, c.ev[1].km);
}

// ---- log ----

void test_log_trips_and_time() {
  FakeNor nor(8);
  TripLog l;
  TEST_ASSERT_TRUE(l.begin(&nor, 0));
  l.start(1000, 100);
  l.end(1030, 1900, false);
  TEST_ASSERT_EQUAL(1, l.count());
  TEST_ASSERT_EQUAL(0, l.trip(0).startEpoch);   // undated
  l.setTime(1750000000u, 2000);                  // time arrives after the trip
  TEST_ASSERT_EQUAL(1750000000u - 1900, l.trip(0).startEpoch);
  TEST_ASSERT_EQUAL(1750000000u - 100, l.trip(0).endEpoch);
  TEST_ASSERT_EQUAL(30, l.trip(0).distanceKm());
}

void test_log_survives_restart_and_dates_by_run() {
  FakeNor nor(8);
  {
    TripLog l;
    l.begin(&nor, 0);
    l.setTime(1750000000u, 50);
    l.start(2000, 100);
    l.end(2010, 700, false);
  }
  TripLog l2;                     // restart: uptime starts again
  l2.begin(&nor, 0);
  TEST_ASSERT_EQUAL(1, l2.count());
  TEST_ASSERT_EQUAL(1750000000u + 50, l2.trip(0).startEpoch);
  l2.start(2010, 40);             // new run, no time yet
  l2.end(2020, 300, false);
  TEST_ASSERT_EQUAL(2, l2.count());
  TEST_ASSERT_EQUAL(0, l2.trip(1).startEpoch);   // the old fix must not date the new run
  l2.setTime(1750100000u, 400);
  TEST_ASSERT_EQUAL(1750100000u - 360, l2.trip(1).startEpoch);
  TEST_ASSERT_EQUAL(1750000000u + 50, l2.trip(0).startEpoch);
  TripLog l3;
  l3.begin(&nor, 0);
  TEST_ASSERT_EQUAL(2, l3.count());
  TEST_ASSERT_EQUAL(1750100000u - 360, l3.trip(1).startEpoch);
}

void test_log_open_trip_after_restart() {
  FakeNor nor(8);
  {
    TripLog l;
    l.begin(&nor, 0);
    l.start(3000, 10);
  }
  TripLog l2;
  l2.begin(&nor, 0);
  TEST_ASSERT_NOT_NULL(l2.openTrip());
  TEST_ASSERT_EQUAL(3000, l2.openTrip()->startKm);
  Recorder r(l2);
  r.begin(0);
  Input in;
  in.nowMs = 1000; in.ignFresh = true; in.ignitionOn = true; in.engineRunning = true;
  r.step(in, 5);                  // engine running: the trip goes on
  TEST_ASSERT_NOT_NULL(l2.openTrip());
  TEST_ASSERT_TRUE(r.detector().moving());
  in.nowMs = 3000; in.ignitionOn = false; in.engineRunning = false; in.odoFresh = true; in.odo_km = 3055;
  r.step(in, 7);
  in.nowMs = 5100;
  r.step(in, 9);
  TEST_ASSERT_NULL(l2.openTrip());
  TEST_ASSERT_EQUAL(3055, l2.trip(0).endKm);
}

void test_recovery_closes_without_frames() {
  FakeNor nor(8);
  { TripLog l; l.begin(&nor, 0); l.start(3000, 10); }
  TripLog l2;
  l2.begin(&nor, 0);
  Recorder r(l2);
  r.begin(0);
  Input in;
  in.nowMs = 31000;
  r.step(in, 31);
  TEST_ASSERT_NULL(l2.openTrip());
  TEST_ASSERT_TRUE(l2.trip(0).flags & Trip::Recovered);
  TEST_ASSERT_EQUAL(kKmUnknown, l2.trip(0).endKm);
  TEST_ASSERT_EQUAL(0, l2.trip(0).distanceKm());
}

void test_publish_cursor() {
  FakeNor nor(8);
  TripLog l;
  l.begin(&nor, 0);
  for (int i = 0; i < 3; i++) { l.start(100 + i * 10, 100 + i * 100); l.end(105 + i * 10, 150 + i * 100, false); }
  l.start(200, 900);              // open: never published
  TEST_ASSERT_EQUAL(3, l.pendingCount(false, 0));
  const Trip* t = l.nextToPublish(false, 0);
  TEST_ASSERT_NOT_NULL(t);
  TEST_ASSERT_EQUAL(100, t->startKm);
  const uint32_t id1 = t->id;
  TEST_ASSERT_EQUAL(2, l.pendingCount(true, id1));
  TEST_ASSERT_EQUAL(110, l.nextToPublish(true, id1)->startKm);
  TEST_ASSERT_NULL(l.nextToPublish(true, l.trip(2).id));
}

void test_cache_keeps_the_newest() {
  FakeNor nor(8);
  TripLog l;
  l.begin(&nor, 0);
  for (uint32_t i = 0; i < kCacheTrips + 20; i++) { l.start(i, i * 10); l.end(i + 1, i * 10 + 5, false); }
  TEST_ASSERT_EQUAL(kCacheTrips, l.count());
  TEST_ASSERT_EQUAL(20, l.trip(0).startKm);
  FakeNor nor2(8);
  TripLog r;
  r.begin(&nor, 0);                // rebuilt from flash
  TEST_ASSERT_EQUAL(kCacheTrips, r.count());
  TEST_ASSERT_EQUAL(20, r.trip(0).startKm);
}

void test_no_flash_keeps_trips_in_ram() {
  TripLog l;
  TEST_ASSERT_FALSE(l.begin(nullptr, 0));
  l.start(10, 1);
  l.end(20, 2, false);
  TEST_ASSERT_EQUAL(1, l.count());
  TEST_ASSERT_EQUAL(10, l.trip(0).distanceKm());
}

void test_uptime_wrap_dating() {
  FakeNor nor(8);
  TripLog l;
  l.begin(&nor, 0);
  l.setTime(1750000000u, 0xFFFFF0);     // fix just before the 24 bit wrap
  l.start(1, 0x10);                      // 32 s later
  l.end(2, 0x20, false);
  TEST_ASSERT_EQUAL(1750000000u + 32, l.trip(0).startEpoch);
}

struct VecSource : TripSource {
  std::vector<Trip> v;
  uint16_t count() override { return (uint16_t)v.size(); }
  bool get(uint16_t i, Trip& o) override { if (i >= v.size()) return false; o = v[i]; return true; }
};
static bool okSend(void* c, const uint8_t* d, size_t n) {
  ((std::vector<std::vector<uint8_t>>*)c)->push_back(std::vector<uint8_t>(d, d + n));
  return true;
}

void test_ble_trip_encoding() {
  Trip t;
  t.id = 7; t.startEpoch = 1750000000u; t.endEpoch = 1750002400u; t.startKm = 296314; t.endKm = 296356;
  uint8_t b[kTripBytes];
  putTrip(t, b);
  TEST_ASSERT_EQUAL(7, wh::hist::get32(b));
  TEST_ASSERT_EQUAL(1750000000u, wh::hist::get32(b + 4));
  TEST_ASSERT_EQUAL(1750002400u, wh::hist::get32(b + 8));
  TEST_ASSERT_EQUAL(296314, b[12] | (b[13] << 8) | (b[14] << 16));
  TEST_ASSERT_EQUAL(296356, b[15] | (b[16] << 8) | (b[17] << 16));
  t.flags = Trip::StartHome | Trip::EndHome;
  putTrip(t, b);
  TEST_ASSERT_EQUAL(kTripFlagDated | kTripFlagStartHome | kTripFlagEndHome, b[18]);
  t.flags = 0;
  putTrip(t, b);
  TEST_ASSERT_EQUAL(kTripFlagDated, b[18]);
  t.flags = Trip::Open;
  t.startEpoch = 0;
  putTrip(t, b);
  TEST_ASSERT_EQUAL(kTripFlagOpen, b[18]);
  uint8_t id;
  const uint8_t req[] = {0x20, 4};
  TEST_ASSERT_TRUE(decodeTripsRequest(req, 2, 0x20, id));
  TEST_ASSERT_EQUAL(4, id);
  const uint8_t bad[] = {0x20, 0};
  TEST_ASSERT_FALSE(decodeTripsRequest(bad, 2, 0x20, id));
  TEST_ASSERT_EQUAL(12, tripsPerChunk(244));
}

void test_ble_trip_download() {
  VecSource src;
  for (uint32_t i = 0; i < 25; i++) { Trip t; t.id = i; t.startKm = 100 + i; t.endKm = 110 + i; src.v.push_back(t); }
  TripDownload d;
  std::vector<std::vector<uint8_t>> out;
  d.start(9, 244, 0);
  TripDownload::Outcome o = TripDownload::None;
  while (o == TripDownload::None) o = d.step(src, 0, okSend, &out);
  TEST_ASSERT_EQUAL(TripDownload::Finished, o);
  TEST_ASSERT_EQUAL(4, out.size());          // 12 + 12 + 1 trips, end
  TEST_ASSERT_EQUAL(kKindTrips, out[0][0]);
  TEST_ASSERT_EQUAL(0, out[0][1]);
  TEST_ASSERT_EQUAL(2 + 12 * kTripBytes, out[0].size());
  TEST_ASSERT_EQUAL(2 + 1 * kTripBytes, out[2].size());
  TEST_ASSERT_EQUAL(wh::hist::kKindEnd, out[3][0]);
  TEST_ASSERT_EQUAL(25, wh::hist::get16(&out[3][4]));
  TEST_ASSERT_EQUAL(24, wh::hist::get32(&out[2][2]));
  VecSource empty;
  out.clear();
  d.start(1, 244, 0);
  o = d.step(empty, 0, okSend, &out);
  TEST_ASSERT_EQUAL(TripDownload::Finished, o);
  TEST_ASSERT_EQUAL(1, out.size());
}

void test_start_at_home_flag() {
  Car c;
  c.home = true;                      // parked in front of the house, WiFi associated
  c.ign = true; c.eng = true; c.run(2000);
  c.home = false; c.speed = 300; c.run(5000);   // out of range once rolling
  TEST_ASSERT_EQUAL(1, c.ev.size());
  TEST_ASSERT_TRUE(c.ev[0].home);
  Car d;                              // departure from a parking lot
  d.ign = true; d.eng = true; d.speed = 300; d.run(5000);
  TEST_ASSERT_EQUAL(1, d.ev.size());
  TEST_ASSERT_FALSE(d.ev[0].home);
}

struct Drive {
  FakeNor nor{8};
  TripLog log;
  Recorder rec{log};
  uint32_t t = 1000;
  uint32_t km = 5000;
  bool ign = false, eng = false, home = false;
  uint16_t speed = 0;
  Drive() { log.begin(&nor, 0); rec.begin(0); }
  void run(uint32_t ms) {
    for (uint32_t k = 0; k < ms; k += 100) {
      Input i;
      i.nowMs = t; i.ignFresh = true; i.ignitionOn = ign; i.engineRunning = eng;
      i.speedFresh = true; i.speed_dKmh = speed; i.odoFresh = true; i.odo_km = km; i.homeWifi = home;
      rec.step(i, t / 1000);
      t += 100;
    }
  }
};

void test_arrival_home_flag_within_window() {
  Drive x;
  x.home = true; x.ign = true; x.eng = true; x.run(2000);
  x.home = false; x.speed = 300; x.run(5000);
  x.km += 20; x.run(30000);
  x.speed = 0; x.eng = false; x.ign = false; x.run(3000);
  TEST_ASSERT_EQUAL(1, x.log.count());
  TEST_ASSERT_FALSE(x.log.trip(0).flags & Trip::EndHome);
  TEST_ASSERT_NULL(x.log.nextToPublish(false, 0));          // held back: the flag may still arrive
  TEST_ASSERT_EQUAL(0, x.log.pendingCount(false, 0));
  x.run(40000);
  x.home = true; x.run(1000);                                // the home WiFi connects 45 s after arrival
  TEST_ASSERT_TRUE(x.log.trip(0).flags & Trip::StartHome);
  TEST_ASSERT_TRUE(x.log.trip(0).flags & Trip::EndHome);
  TEST_ASSERT_NOT_NULL(x.log.nextToPublish(false, 0));       // released at once
}

void test_arrival_without_home_released_after_window() {
  Drive x;
  x.ign = true; x.eng = true; x.speed = 300; x.run(5000);
  x.km += 5; x.speed = 0; x.eng = false; x.ign = false; x.run(3000);
  TEST_ASSERT_NULL(x.log.nextToPublish(false, 0));
  x.run(kHomeWindowMs);
  TEST_ASSERT_NOT_NULL(x.log.nextToPublish(false, 0));
  TEST_ASSERT_FALSE(x.log.trip(0).flags & (Trip::StartHome | Trip::EndHome));
  x.home = true; x.run(1000);                                // too late: a later connect says nothing
  TEST_ASSERT_FALSE(x.log.trip(0).flags & Trip::EndHome);
}

void test_home_flags_survive_restart() {
  Drive x;
  x.home = true; x.ign = true; x.eng = true; x.run(2000);
  x.speed = 300; x.run(5000);
  x.km += 9; x.speed = 0; x.eng = false; x.ign = false; x.run(3000);
  x.run(20000);
  TripLog l2;
  l2.begin(&x.nor, 0);
  TEST_ASSERT_EQUAL(1, l2.count());
  TEST_ASSERT_TRUE(l2.trip(0).flags & Trip::StartHome);
  TEST_ASSERT_TRUE(l2.trip(0).flags & Trip::EndHome);
}

void test_new_trip_closes_the_window() {
  Drive x;
  x.ign = true; x.eng = true; x.speed = 300; x.run(5000);
  x.km += 5; x.speed = 0; x.eng = false; x.ign = false; x.run(3000);
  x.ign = true; x.eng = true; x.speed = 300; x.km += 1; x.run(8000);   // a fuel stop: on again within the window
  TEST_ASSERT_EQUAL(2, x.log.count());
  x.home = true; x.run(1000);
  TEST_ASSERT_FALSE(x.log.trip(0).flags & Trip::EndHome);   // not marked on the wrong trip
  TEST_ASSERT_NOT_NULL(x.log.nextToPublish(false, 0));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_normal_trip);
  RUN_TEST(test_no_movement_no_trip);
  RUN_TEST(test_stall_and_restart_is_one_trip);
  RUN_TEST(test_odometer_change_starts_trip_without_speed);
  RUN_TEST(test_bus_silence_ends_trip);
  RUN_TEST(test_vehicle_on_with_ignition_only_has_no_cap);
  RUN_TEST(test_odometer_glitch_is_ignored);
  RUN_TEST(test_log_trips_and_time);
  RUN_TEST(test_log_survives_restart_and_dates_by_run);
  RUN_TEST(test_log_open_trip_after_restart);
  RUN_TEST(test_recovery_closes_without_frames);
  RUN_TEST(test_publish_cursor);
  RUN_TEST(test_cache_keeps_the_newest);
  RUN_TEST(test_no_flash_keeps_trips_in_ram);
  RUN_TEST(test_uptime_wrap_dating);
  RUN_TEST(test_start_at_home_flag);
  RUN_TEST(test_arrival_home_flag_within_window);
  RUN_TEST(test_arrival_without_home_released_after_window);
  RUN_TEST(test_home_flags_survive_restart);
  RUN_TEST(test_new_trip_closes_the_window);
  RUN_TEST(test_ble_trip_encoding);
  RUN_TEST(test_ble_trip_download);
  return UNITY_END();
}
