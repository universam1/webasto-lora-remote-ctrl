#pragma once
// Trip log on its own flash sectors (history_log.h FlashLog with kTripMagic) and a RAM cache of the newest trips.
// Pure logic, host testable.
//
// Record (8 bytes): [type u8] then
//   RunStart (1): zeros. Written at every boot.
//   TimeFix  (2): [up u24 s][epoch u32]  uptime seconds (esp_timer, 24 bit, compared modulo 2^24) and real time.
//   Start    (3): [flags u8][up u24][km u24]   departure; flags b0 = home WiFi connected
//   End      (4): [flags u8][up u24][km u24]   arrival; flags b0 = recovered (closed after a restart)
//   EndHome  (5): zeros. The home WiFi connected within kHomeWindowMs after the newest trip's End.
// A trip knows its time only through a TimeFix of the same run (the closest one, before or after). Without one the
// trip stays undated (epoch 0). The trip id is the log index of its Start record: unique, increasing, never reused.
#include <stdint.h>
#include <string.h>

#include "history_core.h"
#include "history_log.h"
#include "trip_detector.h"

namespace wh {
namespace trip {

using hist::FlashLog;
using hist::NorIo;
using hist::kTripMagic;

constexpr uint8_t kRecRunStart = 1, kRecTimeFix = 2, kRecStart = 3, kRecEnd = 4, kRecEndHome = 5;
constexpr uint8_t kFlagRecovered = 1;  // End: closed after a restart
constexpr uint8_t kFlagHome = 1;       // Start: the home WiFi was connected before the departure
constexpr uint32_t kHomeWindowMs = 3UL * 60000;  // after an arrival the home WiFi may take this long to connect
constexpr size_t kCacheTrips = 128;
constexpr uint32_t kFixMinGapS = 3600;      // a second TimeFix in a run needs this much uptime between ...
constexpr uint32_t kFixDriftS = 60;         // ... and a predicted epoch off by more than this
constexpr uint32_t kDistNone = 0xFFFFFFFFu;

struct Trip {
  enum Flags : uint8_t { Open = 1, Recovered = 2, EndLost = 4, StartHome = 8, EndHome = 16 };
  uint32_t id = 0;
  uint32_t startUp = 0, endUp = 0;       // uptime seconds
  uint32_t startKm = kKmUnknown, endKm = kKmUnknown;
  uint32_t startEpoch = 0, endEpoch = 0;  // 0 = undated
  uint32_t startDist = kDistNone, endDist = kDistNone;
  uint16_t run = 0;
  uint8_t flags = 0;
  bool open() const { return flags & Open; }
  bool closed() const { return !(flags & Open); }
  uint32_t distanceKm() const {
    return startKm != kKmUnknown && endKm != kKmUnknown && endKm >= startKm ? endKm - startKm : 0;
  }
};

inline int32_t diff24(uint32_t a, uint32_t b) {
  uint32_t d = (a - b) & 0xFFFFFF;
  if (d & 0x800000) d |= 0xFF000000u;
  return (int32_t)d;
}

class TripLog {
 public:
  // Opens the log (scans the sectors, rebuilds the cache) and writes a RunStart. False: no usable flash; trips are
  // then only kept in the cache until the next restart.
  bool begin(NorIo* io, uint32_t upS) {
    count_ = 0;
    run_ = 0;
    nextTrip_ = 0;
    fixSeen_ = false;
    fixN_ = 0;
    first_ = 0;
    logOk_ = io && log_.begin(io, kTripMagic);
    if (logOk_) {
      for (uint32_t i = log_.oldest(); i < log_.head(); i++) {
        uint8_t b[8];
        if (log_.read(i, b)) apply(i, b);
      }
    }
    // Trips of earlier runs without an End: the arrival is lost, except the newest one, which may be resumed.
    run_++;
    fixSeen_ = false;  // a new run starts without a time
    for (size_t i = 0; i < count_; i++) {
      Trip& t = at(i);
      if (t.open() && i + 1 < count_) {
        t.flags = (uint8_t)((t.flags & ~Trip::Open) | Trip::EndLost);
      }
    }
    append(kRecRunStart, 0, 0, 0, 0);
    (void)upS;
    return logOk_;
  }

  bool logReady() const { return logOk_; }
  size_t count() const { return count_; }
  const Trip& trip(size_t i) const { return cache_[(first_ + i) % kCacheTrips]; }  // 0 = oldest
  const Trip* openTrip() const {
    if (!count_ || !trip(count_ - 1).open()) return nullptr;
    return &trip(count_ - 1);
  }
  const FlashLog& log() const { return log_; }

  void start(uint32_t km, uint32_t upS, bool home = false) {
    Trip* o = openMut();
    if (o) {  // the previous trip never got an End
      o->flags = (uint8_t)((o->flags & ~Trip::Open) | Trip::EndLost);
    }
    const uint32_t idx = log_.head();
    append(kRecStart, home ? kFlagHome : 0, upS, km, 0);
    pushTrip(logOk_ ? idx : nextTrip_++, upS, km);
    if (home) at(count_ - 1).flags |= Trip::StartHome;
    fixesToTrips();
  }

  void end(uint32_t km, uint32_t upS, bool recovered) {
    Trip* o = openMut();
    if (!o) return;
    o->flags = (uint8_t)((o->flags & ~Trip::Open) | (recovered ? Trip::Recovered : 0));
    o->endUp = upS;
    o->endKm = km;
    append(kRecEnd, recovered ? kFlagRecovered : 0, upS, km, 0);
    fixesToTrips();
  }

  // The home WiFi connected shortly after the newest trip ended: the arrival was at home.
  void markEndHome() {
    if (!count_ || at(count_ - 1).open()) return;
    at(count_ - 1).flags |= Trip::EndHome;
    append(kRecEndHome, 0, 0, 0, 0);
  }
  // While set, the newest finished trip is not offered for delivery: its EndHome flag may still change.
  void holdNewest(bool hold) { hold_ = hold; }

  // Time source (NTP or phone). Writes a TimeFix for the first time in a run and when the clocks drift apart.
  void setTime(uint32_t epochS, uint32_t upS) {
    if (epochS < hist::kMinEpoch) return;
    bool want = !fixSeen_;
    if (!want) {
      const int32_t pred = (int32_t)(lastFixEpoch_ + (uint32_t)diff24(upS, lastFixUp_));
      int32_t d = (int32_t)epochS - pred;
      if (d < 0) d = -d;
      want = (uint32_t)diff24(upS, lastFixUp_) >= kFixMinGapS && (uint32_t)d > kFixDriftS;
    }
    if (!want) return;
    uint8_t b[8] = {kRecTimeFix, (uint8_t)upS, (uint8_t)(upS >> 8), (uint8_t)(upS >> 16)};
    for (int i = 0; i < 4; i++) b[4 + i] = (uint8_t)(epochS >> (8 * i));
    if (logOk_) log_.append(b);
    applyFix(upS, epochS);
  }

  // The oldest closed trip with an id above `cursor` (0 = none acknowledged yet, ids start at 0 so use hasCursor).
  const Trip* nextToPublish(bool hasCursor, uint32_t cursor) const {
    for (size_t i = 0; i < count_; i++) {
      const Trip& t = trip(i);
      if (t.open() || held(i)) continue;
      if (!hasCursor || t.id > cursor) return &t;
    }
    return nullptr;
  }
  size_t pendingCount(bool hasCursor, uint32_t cursor) const {
    size_t n = 0;
    for (size_t i = 0; i < count_; i++) {
      const Trip& t = trip(i);
      if (!t.open() && !held(i) && (!hasCursor || t.id > cursor)) n++;
    }
    return n;
  }

 private:
  Trip& at(size_t i) { return cache_[(first_ + i) % kCacheTrips]; }
  Trip* openMut() {
    if (!count_ || !at(count_ - 1).open()) return nullptr;
    return &at(count_ - 1);
  }
  void pushTrip(uint32_t id, uint32_t upS, uint32_t km) {
    if (count_ == kCacheTrips) {
      first_ = (first_ + 1) % kCacheTrips;
      count_--;
    }
    Trip& t = at(count_);
    t = Trip();
    t.id = id;
    t.startUp = upS;
    t.endUp = upS;
    t.startKm = km;
    t.flags = Trip::Open;
    t.run = run_;
    count_++;
  }
  bool append(uint8_t type, uint8_t flags, uint32_t upS, uint32_t km, uint32_t) {
    if (!logOk_) return false;
    uint8_t b[8] = {type, flags, (uint8_t)upS, (uint8_t)(upS >> 8), (uint8_t)(upS >> 16), (uint8_t)km,
                    (uint8_t)(km >> 8), (uint8_t)(km >> 16)};
    if (type == kRecRunStart) memset(b + 1, 0, 7);
    if (type == kRecStart || type == kRecEnd) {
      b[1] = flags;
    }
    return log_.append(b);
  }

  void apply(uint32_t idx, const uint8_t* b) {
    const uint32_t up = (uint32_t)b[2] | ((uint32_t)b[3] << 8) | ((uint32_t)b[4] << 16);
    const uint32_t km = (uint32_t)b[5] | ((uint32_t)b[6] << 8) | ((uint32_t)b[7] << 16);
    switch (b[0]) {
      case kRecRunStart:
        run_++;
        fixSeen_ = false;
        break;
      case kRecTimeFix: {
        const uint32_t u = (uint32_t)b[1] | ((uint32_t)b[2] << 8) | ((uint32_t)b[3] << 16);
        uint32_t e = 0;
        for (int i = 0; i < 4; i++) e |= (uint32_t)b[4 + i] << (8 * i);
        applyFix(u, e);
        break;
      }
      case kRecStart: {
        Trip* o = openMut();
        if (o) o->flags = (uint8_t)((o->flags & ~Trip::Open) | Trip::EndLost);
        pushTrip(idx, up, km);
        if (b[1] & kFlagHome) at(count_ - 1).flags |= Trip::StartHome;
        fixesToTrips();
        break;
      }
      case kRecEnd: {
        Trip* o = openMut();
        if (o) {
          o->flags = (uint8_t)((o->flags & ~Trip::Open) | ((b[1] & kFlagRecovered) ? Trip::Recovered : 0));
          o->endUp = up;
          o->endKm = km;
        }
        fixesToTrips();
        break;
      }
      case kRecEndHome:
        if (count_ && !at(count_ - 1).open()) at(count_ - 1).flags |= Trip::EndHome;
        break;
      default: break;
    }
  }
  bool held(size_t i) const { return hold_ && i + 1 == count_; }

  // Keeps the fixes of the current run (the newest few) so that trips written later can be dated, too.
  void applyFix(uint32_t upS, uint32_t epochS) {
    fixSeen_ = true;
    lastFixUp_ = upS;
    lastFixEpoch_ = epochS;
    fixUp_[fixN_ % kFixes] = upS;
    fixEpoch_[fixN_ % kFixes] = epochS;
    fixRun_[fixN_ % kFixes] = run_;
    fixN_++;
    for (size_t i = 0; i < count_; i++) dateTrip(at(i), upS, epochS);
  }
  void fixesToTrips() {
    for (size_t k = 0; k < kFixes && k < fixN_; k++) {
      if (fixRun_[k] != run_) continue;
      for (size_t i = 0; i < count_; i++) dateTrip(at(i), fixUp_[k], fixEpoch_[k]);
    }
  }
  static void dateOne(uint32_t up, uint32_t fixUp, uint32_t fixEpoch, uint32_t& epoch, uint32_t& dist) {
    const int32_t d = diff24(up, fixUp);
    const uint32_t ad = (uint32_t)(d < 0 ? -d : d);
    if (ad >= dist) return;
    dist = ad;
    epoch = (uint32_t)((int32_t)fixEpoch + d);
  }
  void dateTrip(Trip& t, uint32_t fixUp, uint32_t fixEpoch) {
    if (t.run != run_) return;
    dateOne(t.startUp, fixUp, fixEpoch, t.startEpoch, t.startDist);
    if (!t.open() && !(t.flags & Trip::EndLost)) dateOne(t.endUp, fixUp, fixEpoch, t.endEpoch, t.endDist);
  }

  static constexpr size_t kFixes = 8;
  FlashLog log_;
  bool logOk_ = false;
  bool hold_ = false;
  Trip cache_[kCacheTrips];
  size_t first_ = 0, count_ = 0;
  uint16_t run_ = 0;
  uint32_t nextTrip_ = 0;
  bool fixSeen_ = false;
  uint32_t lastFixUp_ = 0, lastFixEpoch_ = 0;
  uint32_t fixUp_[kFixes] = {0}, fixEpoch_[kFixes] = {0};
  uint16_t fixRun_[kFixes] = {0};
  size_t fixN_ = 0;
};

// Detector plus log, plus the recovery of a trip that was open when the receiver restarted (cranking can brown it
// out): engine running again -> the trip goes on; ignition off or no frames for 30 s -> closed as recovered.
class Recorder {
 public:
  explicit Recorder(TripLog& log) : log_(log) {}

  void begin(uint32_t nowMs) {
    bootMs_ = nowMs;
    pending_ = log_.openTrip() != nullptr;
  }
  void setTime(uint32_t epochS, uint32_t upS) { log_.setTime(epochS, upS); }

  // upS: uptime in seconds at in.nowMs.
  void step(const Input& in, uint32_t upS) {
    if (pending_) {
      const Trip* o = log_.openTrip();
      if (!o) pending_ = false;
      else if (in.ignFresh && in.engineRunning) {
        det_.resume(o->startKm, in.nowMs);
        pending_ = false;
      } else if (in.ignFresh) {
        log_.end(in.odoFresh ? in.odo_km : kKmUnknown, upS, true);
        pending_ = false;
      } else if ((uint32_t)(in.nowMs - bootMs_) >= 30000) {
        log_.end(kKmUnknown, upS, true);
        pending_ = false;
      }
    }
    const Event ev = det_.step(in);
    if (window_) {  // the arrival at home shows as the home WiFi connecting shortly after the trip ended
      if (in.homeWifi) {
        log_.markEndHome();
        closeWindow();
      } else if ((uint32_t)(in.nowMs - windowStartMs_) >= kHomeWindowMs) {
        closeWindow();
      }
    }
    if (ev.kind == Event::None) return;
    const uint32_t evUp = upS - (uint32_t)(in.nowMs - ev.atMs) / 1000;
    if (ev.kind == Event::Start) {
      closeWindow();
      log_.start(ev.km, evUp, ev.home);
    } else {
      log_.end(ev.km, evUp, ev.recovered);
      window_ = true;
      windowStartMs_ = in.nowMs;
      log_.holdNewest(true);
      if (in.homeWifi) {
        log_.markEndHome();
        closeWindow();
      }
    }
  }

  const Detector& detector() const { return det_; }
  bool vehicleOn() const { return det_.vehicleOn(); }

 private:
  void closeWindow() {
    window_ = false;
    log_.holdNewest(false);
  }

  TripLog& log_;
  Detector det_;
  bool window_ = false;
  uint32_t windowStartMs_ = 0;
  bool pending_ = false;
  uint32_t bootMs_ = 0;
};

}  // namespace trip
}  // namespace wh
