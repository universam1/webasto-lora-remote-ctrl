#pragma once
// History of the receiver. Pure logic (no Arduino, no heap, no locking), host testable.
//
// What is kept per sample (16 bytes): heater phase, heating power, fuel counter, interior and outside
// temperature, starter battery voltage (CAN), board battery voltage and PV power and yield of the Victron
// SmartSolar. Nothing else (no coolant, climate status, target).
//
// Tier 1 lives in RAM: the last kT1Slots slots (default 360 = 1 h) at kPeriodMs (10 s) each.
// Tier 2 lives in flash (history_log.h): every kBucketSlots slots (12 = 2 min) the ring aggregates one bucket as
// soon as it is complete and hands it to a BucketSink. history_core.h joins both.
//
// There is no real-time clock: a slot has a sequence number (uint32, counts slots since the run began) and only the
// newest slot has a time (millis() of its due time). The age of every slot follows from that, see ageMs().
// All time differences use uint32 arithmetic and survive the 49 day wrap of millis().
//
// Aggregation rules (mirrored in android/protocol/src/main/kotlin/webasto/protocol/History.kt): interior, outside, power, both voltages and the PV power
// are weighted means over the valid slots with a known value, the fuel counter and the solar yield are the
// maximum, the phase is Heating if any slot
// heated (a heating bucket stays a heating bucket), otherwise the most frequent phase (ties: the latest).
// A bucket without any valid slot is invalid (the app breaks the line there).
//
// Marker records (flags b5 set, never valid) structure the flash log across restarts:
//   RunStart: a new run began (boot or resync); the time before it is unknown.
//   Anchor:   epoch (u32 in bytes 2..5) of the start of the next bucket of the same run.
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace wh {
namespace hist {

constexpr uint8_t kFormatVersion = 3;
constexpr uint32_t kPeriodMs = 10000;       // tier 1 slot
constexpr uint8_t kBucketSlots = 12;        // slots per tier-2 bucket (120 s)
constexpr uint32_t kBucketPeriodMs = kPeriodMs * kBucketSlots;
constexpr uint16_t kT1Slots = 360;          // 1 h
static_assert(kBucketPeriodMs / 1000 <= 255, "the BLE header carries the bucket period in seconds as u8");
static_assert(kBucketPeriodMs % 1000 == 0, "the BLE header carries the bucket period in whole seconds");
constexpr size_t kRecordBytes = 16;

constexpr int16_t kUnknownDC = INT16_MIN;   // same sentinel as the status
constexpr uint8_t kOutsideUnknown = 0xFF;
constexpr uint16_t kVoltUnknown = 0;          // starter and board battery in mV
constexpr uint16_t kSolarUnknown = 0xFFFF;    // PV power in W and yield in Wh
constexpr uint8_t kPhaseHeating = 2;        // wh::HeaterPhase::Heating
constexpr uint8_t kPhaseCount = 8;          // 3 bits

// flags byte
constexpr uint8_t kFlagPhaseMask = 0x07;
constexpr uint8_t kFlagValid = 0x08;        // 0: the receiver could not sample (nothing invented)
constexpr uint8_t kFlagAggregate = 0x10;    // tier-2 bucket made of more than one slot
constexpr uint8_t kFlagMarker = 0x20;       // not a sample: RunStart, or Anchor with kFlagAnchor
constexpr uint8_t kFlagAnchor = 0x40;
constexpr uint32_t kAgeNone = 0xFFFFFFFFu;  // Plan::ageT2Ms: no bucket of the current run in the stream

// One stored sample. Little endian on the wire (see pack/unpack), the RAM layout is the same on the ESP32.
struct Record {
  uint8_t flags;        // b0-2 phase, b3 valid, b4 aggregate
  uint8_t powerRaw;     // as in the LoRa status, W = raw * 20.7
  uint16_t fuelUsedMl;
  int16_t interior_dC;  // 0.1 degC, kUnknownDC = unknown
  uint8_t outsideRaw;   // 0.5 degC steps, (T + 40) * 2, 0xFF unknown (-40..+87 degC)
  uint8_t weight;       // number of valid slots behind it (1 in tier 1)
  uint16_t starter_mV;  // starter battery (CAN 0x571), 0 = unknown
  uint16_t board_mV;    // board battery at the Victron charger, 0 = unknown
  uint16_t pv_W;        // PV power (mean in a bucket), kSolarUnknown = unknown
  uint16_t yield_Wh;    // yield today (maximum in a bucket), kSolarUnknown = unknown
};
static_assert(sizeof(Record) == kRecordBytes, "Record must be 16 bytes");

// Input of the sampler (what ctrlTask knows).
struct Sample {
  bool valid = false;
  uint8_t phase = 0;
  uint8_t powerRaw = 0;
  uint16_t fuelUsedMl = 0;
  int16_t interior_dC = kUnknownDC;
  int16_t outside_dC = kUnknownDC;
  uint16_t starter_mV = kVoltUnknown;
  uint16_t board_mV = kVoltUnknown;
  uint16_t pv_W = kSolarUnknown;
  uint16_t yield_Wh = kSolarUnknown;
};

inline uint8_t encodeOutside(int16_t dC) {
  if (dC == kUnknownDC) return kOutsideUnknown;
  int32_t h = (dC >= 0 ? dC + 2 : dC - 2) / 5;  // rounded half degrees
  h += 80;
  if (h < 0) h = 0;
  if (h > 254) h = 254;
  return (uint8_t)h;
}
inline int16_t decodeOutside(uint8_t raw) { return raw == kOutsideUnknown ? kUnknownDC : (int16_t)(((int)raw - 80) * 5); }

inline bool isValid(const Record& r) { return (r.flags & kFlagValid) != 0; }
inline uint8_t phaseOf(const Record& r) { return r.flags & kFlagPhaseMask; }
inline bool isMarker(const Record& r) { return (r.flags & kFlagMarker) != 0; }
inline bool isAnchor(const Record& r) { return isMarker(r) && (r.flags & kFlagAnchor) != 0; }
inline uint32_t anchorEpoch(const Record& r) { return (uint32_t)r.fuelUsedMl | ((uint32_t)(uint16_t)r.interior_dC << 16); }

inline Record makeInvalid() {
  Record r;
  memset(&r, 0, sizeof(r));
  r.interior_dC = kUnknownDC;
  r.outsideRaw = kOutsideUnknown;
  r.pv_W = kSolarUnknown;
  r.yield_Wh = kSolarUnknown;
  return r;
}

inline Record makeRunStart() {
  Record r = makeInvalid();
  r.flags = kFlagMarker;
  return r;
}
inline Record makeAnchor(uint32_t epoch) {
  Record r = makeInvalid();
  r.flags = (uint8_t)(kFlagMarker | kFlagAnchor);
  r.fuelUsedMl = (uint16_t)(epoch & 0xFFFF);
  r.interior_dC = (int16_t)(uint16_t)(epoch >> 16);
  return r;
}

inline Record makeRecord(const Sample& s) {
  if (!s.valid) return makeInvalid();
  Record r;
  r.flags = (uint8_t)((s.phase & kFlagPhaseMask) | kFlagValid);
  r.powerRaw = s.powerRaw;
  r.fuelUsedMl = s.fuelUsedMl;
  r.interior_dC = s.interior_dC;
  r.outsideRaw = encodeOutside(s.outside_dC);
  r.weight = 1;
  r.starter_mV = s.starter_mV;
  r.board_mV = s.board_mV;
  r.pv_W = s.pv_W;
  r.yield_Wh = s.yield_Wh;
  return r;
}

// Wire format of one record: 16 bytes, little endian.
inline void packRecord(const Record& r, uint8_t* o) {
  o[0] = r.flags;
  o[1] = r.powerRaw;
  o[2] = (uint8_t)(r.fuelUsedMl & 0xFF);
  o[3] = (uint8_t)(r.fuelUsedMl >> 8);
  const uint16_t t = (uint16_t)r.interior_dC;
  o[4] = (uint8_t)(t & 0xFF);
  o[5] = (uint8_t)(t >> 8);
  o[6] = r.outsideRaw;
  o[7] = r.weight;
  o[8] = (uint8_t)(r.starter_mV & 0xFF);
  o[9] = (uint8_t)(r.starter_mV >> 8);
  o[10] = (uint8_t)(r.board_mV & 0xFF);
  o[11] = (uint8_t)(r.board_mV >> 8);
  o[12] = (uint8_t)(r.pv_W & 0xFF);
  o[13] = (uint8_t)(r.pv_W >> 8);
  o[14] = (uint8_t)(r.yield_Wh & 0xFF);
  o[15] = (uint8_t)(r.yield_Wh >> 8);
}
inline Record unpackRecord(const uint8_t* i) {
  Record r;
  r.flags = i[0];
  r.powerRaw = i[1];
  r.fuelUsedMl = (uint16_t)(i[2] | (i[3] << 8));
  r.interior_dC = (int16_t)(uint16_t)(i[4] | (i[5] << 8));
  r.outsideRaw = i[6];
  r.weight = i[7];
  r.starter_mV = (uint16_t)(i[8] | (i[9] << 8));
  r.board_mV = (uint16_t)(i[10] | (i[11] << 8));
  r.pv_W = (uint16_t)(i[12] | (i[13] << 8));
  r.yield_Wh = (uint16_t)(i[14] | (i[15] << 8));
  return r;
}

// Accumulates the slots of one tier-2 bucket.
struct Acc {
  uint32_t bucket = 0;
  uint8_t slots = 0;   // slots folded in (valid or not); 0 = empty
  uint8_t valid = 0;
  uint32_t powerSum = 0;
  int32_t interiorSum = 0;
  uint8_t interiorN = 0;
  uint32_t outsideSum = 0;
  uint8_t outsideN = 0;
  uint16_t fuelMax = 0;
  uint32_t starterSum = 0, boardSum = 0, pvSum = 0;
  uint8_t starterN = 0, boardN = 0, pvN = 0;
  uint16_t yieldMax = 0;
  bool yieldSeen = false;
  uint8_t phaseCount[kPhaseCount] = {0};
  uint8_t lastPhase = 0;

  void reset(uint32_t b) {
    *this = Acc();
    bucket = b;
  }
  void add(const Record& r) {
    slots++;
    if (!isValid(r)) return;
    valid++;
    const uint8_t p = phaseOf(r);
    phaseCount[p]++;
    lastPhase = p;
    powerSum += r.powerRaw;
    if (r.fuelUsedMl > fuelMax) fuelMax = r.fuelUsedMl;
    if (r.interior_dC != kUnknownDC) {
      interiorSum += r.interior_dC;
      interiorN++;
    }
    if (r.outsideRaw != kOutsideUnknown) {
      outsideSum += r.outsideRaw;
      outsideN++;
    }
    if (r.starter_mV != kVoltUnknown) {
      starterSum += r.starter_mV;
      starterN++;
    }
    if (r.board_mV != kVoltUnknown) {
      boardSum += r.board_mV;
      boardN++;
    }
    if (r.pv_W != kSolarUnknown) {
      pvSum += r.pv_W;
      pvN++;
    }
    if (r.yield_Wh != kSolarUnknown) {
      if (!yieldSeen || r.yield_Wh > yieldMax) yieldMax = r.yield_Wh;
      yieldSeen = true;
    }
  }
  Record finish() const {
    if (valid == 0) return makeInvalid();
    Record r;
    uint8_t best = lastPhase;
    for (uint8_t p = 0; p < kPhaseCount; p++)
      if (phaseCount[p] > phaseCount[best]) best = p;
    if (phaseCount[kPhaseHeating] > 0) best = kPhaseHeating;
    r.flags = (uint8_t)(best | kFlagValid | (slots > 1 ? kFlagAggregate : 0));
    r.powerRaw = (uint8_t)((powerSum + valid / 2) / valid);
    r.fuelUsedMl = fuelMax;
    r.interior_dC = interiorN ? (int16_t)(interiorSum >= 0 ? (interiorSum + interiorN / 2) / interiorN
                                                           : (interiorSum - interiorN / 2) / interiorN)
                              : kUnknownDC;
    r.outsideRaw = outsideN ? (uint8_t)((outsideSum + outsideN / 2) / outsideN) : kOutsideUnknown;
    r.weight = valid;
    r.starter_mV = starterN ? (uint16_t)((starterSum + starterN / 2) / starterN) : kVoltUnknown;
    r.board_mV = boardN ? (uint16_t)((boardSum + boardN / 2) / boardN) : kVoltUnknown;
    r.pv_W = pvN ? (uint16_t)((pvSum + pvN / 2) / pvN) : kSolarUnknown;
    r.yield_Wh = yieldSeen ? yieldMax : kSolarUnknown;
    return r;
  }
};

// What a download will contain, frozen when it starts. Order on the wire: flash log records (buckets and markers,
// oldest first), then tier 1 oldest to newest.
struct Plan {
  uint16_t n2 = 0;          // flash log records (buckets and markers)
  uint16_t n1 = 0;          // tier-1 entries
  uint32_t firstLog = 0;    // log index of the oldest flash entry
  uint32_t firstSeq = 0;    // sequence number of the oldest tier-1 entry
  uint32_t ageT1Ms = 0;     // age of the newest tier-1 slot when the plan was made
  uint32_t ageT2Ms = kAgeNone;  // age of the first slot of the newest bucket of the current run in the stream
  uint16_t total() const { return (uint16_t)(n1 + n2); }
};

// Receives every completed bucket. nextStartMs = millis() at which the following bucket begins.
class BucketSink {
 public:
  virtual ~BucketSink() {}
  virtual void onBucket(const Record& bucket, uint32_t nextStartMs) = 0;
};

// Tier 1 plus the bucket accumulator. The buffer is owned by the caller. Not thread safe: the owner locks.
class Ring {
 public:
  bool init(Record* t1, uint16_t cap1) {
    if (!t1 || cap1 < kBucketSlots) return false;
    t1_ = t1;
    cap1_ = cap1;
    reset();
    return true;
  }
  void reset() {
    nextSeq_ = 0;
    count1_ = 0;
    newestMs_ = 0;
    acc_ = Acc();
    started_ = false;
    resync_ = false;
  }
  bool ready() const { return t1_ != nullptr; }
  uint16_t cap1() const { return cap1_; }
  uint16_t count1() const { return count1_; }
  uint32_t nextSeq() const { return nextSeq_; }
  uint32_t oldestSeq() const { return nextSeq_ - count1_; }
  bool empty() const { return !started_; }
  // True once after advance() dropped slots it could not catch up (a new run must start in the log).
  bool takeResync() {
    const bool r = resync_;
    resync_ = false;
    return r;
  }

  // Called at least every period. Appends the slots that are due: the first with `s`, slots missed by a
  // stalled caller as invalid. Returns the number of slots appended. `nowMs` is millis() (wraps).
  uint32_t advance(uint32_t nowMs, const Sample& s, BucketSink* sink) {
    if (!t1_) return 0;
    if (!started_) {
      started_ = true;
      newestMs_ = nowMs;
      push(makeRecord(s), sink);
      return 1;
    }
    const uint32_t due = (uint32_t)(nowMs - newestMs_) / kPeriodMs;
    if (due == 0) return 0;
    if (due > (uint32_t)cap1_ + kBucketSlots) {  // stalled for more than the whole tier 1: start over
      nextSeq_ = 0;
      count1_ = 0;
      acc_ = Acc();
      newestMs_ = nowMs;
      resync_ = true;
      push(makeRecord(s), sink);
      return 1;
    }
    for (uint32_t i = 0; i < due; i++) {
      newestMs_ += kPeriodMs;
      push(i == 0 ? makeRecord(s) : makeInvalid(), sink);
    }
    return due;
  }

  // Age of slot `seq` in ms at time now.
  uint32_t ageMs(uint32_t nowMs, uint32_t seq) const {
    return (uint32_t)(nowMs - newestMs_) + (uint32_t)(nextSeq_ - 1 - seq) * kPeriodMs;
  }
  uint32_t ageT1(uint32_t nowMs) const { return (uint32_t)(nowMs - newestMs_); }

  bool getSlot(uint32_t seq, Record& out) const {
    if (!started_ || count1_ == 0) return false;
    if ((uint32_t)(nextSeq_ - seq) > count1_ || seq >= nextSeq_) return false;
    out = t1_[seq % cap1_];
    return true;
  }

 private:
  void push(const Record& r, BucketSink* sink) {
    t1_[nextSeq_ % cap1_] = r;
    nextSeq_++;
    if (count1_ < cap1_) count1_++;
    acc_.add(r);
    if (acc_.slots >= kBucketSlots) {
      const Record b = acc_.finish();
      acc_ = Acc();
      if (sink) sink->onBucket(b, (uint32_t)(newestMs_ + kPeriodMs));
    }
  }

  Record* t1_ = nullptr;
  uint16_t cap1_ = 0, count1_ = 0;
  uint32_t nextSeq_ = 0;
  uint32_t newestMs_ = 0;
  Acc acc_;
  bool started_ = false;
  bool resync_ = false;
};

// Refuse downloads while the heap is low. Hysteresis so that it does not flap around the limit.
class HeapGate {
 public:
  HeapGate(size_t lowBytes, size_t recoverBytes) : low_(lowBytes), recover_(recoverBytes) {}
  // Returns true when the state changed.
  bool update(size_t freeBytes) {
    const bool before = refusing_;
    if (!refusing_ && freeBytes < low_) refusing_ = true;
    else if (refusing_ && freeBytes >= recover_) refusing_ = false;
    return before != refusing_;
  }
  bool refusing() const { return refusing_; }

 private:
  size_t low_, recover_;
  bool refusing_ = false;
};

}  // namespace hist
}  // namespace wh
