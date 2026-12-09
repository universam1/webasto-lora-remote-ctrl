#pragma once
// The receiver history: tier 1 in RAM (Ring) plus the flash log of buckets (FlashLog), joined with run markers and
// time anchors. Pure logic, host testable. Not thread safe: the owner locks.
//
// Flash log content, oldest first: per run one RunStart marker, then the buckets (120 s each) of that run with
// Anchor markers in between. An Anchor after j buckets of a run says: bucket j of that run starts at its epoch.
// An anchor is written when time is known and (a) the run has none yet, (b) a new flash sector was opened, or
// (c) the predicted epoch is off by more than kAnchorSlackS. A run without any anchor stays undated.
//
// Download stream: flash entries, then the tier-1 slots from the first bucket boundary at or after the oldest
// tier-1 slot. The flash part therefore ends with the bucket just before tier 1 (header ageT2 dates it).
#include "history_log.h"
#include "history_ring.h"

namespace wh {
namespace hist {

constexpr uint32_t kAnchorSlackS = 60;
constexpr uint32_t kMinEpoch = 1700000000u;  // earlier values are no real time (build date guard)

class History : public BucketSink {
 public:
  bool init(Record* t1, uint16_t cap1) { return ring_.init(t1, cap1); }
  bool ready() const { return ring_.ready(); }

  // Opens the flash log and starts a run. A null io (no partition) leaves tier 1 only.
  void attach(NorIo* io) {
    logOk_ = io && log_.begin(io, kHistMagic, (uint8_t)kRecordBytes);
    startRun();
  }
  bool logReady() const { return logOk_; }
  const FlashLog& log() const { return log_; }
  const Ring& ring() const { return ring_; }

  // Epoch known at nowMs (NTP or phone). Ignored below kMinEpoch.
  bool setTime(uint32_t epochS, uint32_t nowMs) {
    if (epochS < kMinEpoch) return false;
    timeEpoch_ = epochS;
    timeMs_ = nowMs;
    timeValid_ = true;
    return true;
  }
  bool timeValid() const { return timeValid_; }

  uint32_t advance(uint32_t nowMs, const Sample& s) {
    const uint32_t n = ring_.advance(nowMs, s, this);
    if (ring_.takeResync()) startRun();
    return n;
  }

  void onBucket(const Record& bucket, uint32_t nextStartMs) override {
    if (!logOk_) {
      bucketsDone_++;
      return;
    }
    bucketLogIdx_[bucketsDone_ & 63] = log_.head();
    uint8_t b[kRecordBytes];
    packRecord(bucket, b);
    log_.append(b);
    bucketsDone_++;
    const bool opened = log_.takeOpened();
    if (!timeValid_) return;
    const uint32_t e = timeEpoch_ + (uint32_t)(((int32_t)(nextStartMs - timeMs_)) / 1000);
    bool want = !anchored_ || opened;
    if (!want) {
      const int32_t pred = (int32_t)(anchorEpoch_ + (bucketsDone_ - anchorBucket_) * (kBucketPeriodMs / 1000));
      int32_t d = (int32_t)e - pred;
      if (d < 0) d = -d;
      want = (uint32_t)d > kAnchorSlackS;
    }
    if (!want) return;
    packRecord(makeAnchor(e), b);
    log_.append(b);
    anchored_ = true;
    anchorEpoch_ = e;
    anchorBucket_ = bucketsDone_;
    log_.takeOpened();
  }

  // maxAgeMs == 0: everything.
  Plan plan(uint32_t nowMs, uint32_t maxAgeMs) const {
    Plan p;
    if (ring_.empty()) return p;
    p.ageT1Ms = ring_.ageT1(nowMs);
    const uint32_t next = ring_.nextSeq();
    const uint32_t oldest = ring_.oldestSeq();
    const uint32_t done = next / kBucketSlots;
    uint32_t B = logOk_ ? (oldest + kBucketSlots - 1) / kBucketSlots : 0;
    if (B > done) B = done;
    uint32_t first1 = logOk_ ? B * kBucketSlots : oldest;
    if (first1 < oldest) first1 = oldest;
    bool all1 = true;
    if (maxAgeMs != 0) {
      if (p.ageT1Ms > maxAgeMs) {
        first1 = next;
        all1 = false;
      } else {
        const uint32_t back = (maxAgeMs - p.ageT1Ms) / kPeriodMs;
        if (back < next - 1 - first1) {
          first1 = next - 1 - back;
          all1 = false;
        }
      }
    }
    p.firstSeq = first1;
    p.n1 = (uint16_t)(next - first1);
    if (!logOk_ || !all1) return p;
    const uint32_t cut = B < done ? bucketLogIdx_[B & 63] : log_.head();
    uint32_t from = log_.oldest();
    uint32_t span = cut > from ? cut - from : 0;
    if (B > 0) p.ageT2Ms = ring_.ageMs(nowMs, (B - 1) * kBucketSlots);
    if (maxAgeMs != 0) {
      if (B == 0) span = 0;
      else {
        const uint32_t age = p.ageT2Ms;
        uint32_t n = age >= maxAgeMs ? 1 : (maxAgeMs - age) / kBucketPeriodMs + 2;
        n += n / 100 + 4;  // markers in between
        if (n < span) span = n;
      }
    }
    const uint32_t room = 65535u - p.n1;
    if (span > room) span = room;
    p.n2 = (uint16_t)span;
    p.firstLog = cut - span;
    if (p.n2 == 0) p.ageT2Ms = kAgeNone;
    return p;
  }

  bool read(const Plan& p, uint16_t i, Record& out) {
    if (i < p.n2) {
      uint8_t b[kRecordBytes];
      if (!log_.read(p.firstLog + i, b)) return false;
      out = unpackRecord(b);
      return true;
    }
    return ring_.getSlot(p.firstSeq + (uint16_t)(i - p.n2), out);
  }

 private:
  void startRun() {
    bucketsDone_ = 0;
    anchored_ = false;
    anchorEpoch_ = 0;
    anchorBucket_ = 0;
    if (!logOk_) return;
    uint8_t b[kRecordBytes];
    packRecord(makeRunStart(), b);
    log_.append(b);
    log_.takeOpened();
  }

  Ring ring_;
  FlashLog log_;
  bool logOk_ = false;
  uint32_t bucketsDone_ = 0;
  uint32_t bucketLogIdx_[64] = {0};
  bool anchored_ = false;
  uint32_t anchorEpoch_ = 0, anchorBucket_ = 0;
  bool timeValid_ = false;
  uint32_t timeEpoch_ = 0, timeMs_ = 0;
};

}  // namespace hist
}  // namespace wh
