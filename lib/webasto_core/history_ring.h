#pragma once
// Two-tier history of the receiver, kept in RAM only. Pure logic (no Arduino, no heap, no locking), host testable.
//
// What is kept per sample (8 bytes): heater phase, heating power, fuel counter, interior and outside
// temperature. Nothing else (no coolant, voltage, climate status, target).
//
// Tiers (sizes are constants, the buffers are handed in by the caller and never grow):
//   Tier 1: the last kT1Slots slots (default 180 = 30 min) at kPeriodMs (10 s) each.
//   Tier 2: older data, one aggregate per kBucketSlots slots (24 = 4 min), kT2Slots buckets (default 353 = 23.5 h).
//   Together 533 records = 4264 bytes for 24 h.
// Interim sizing: the WPA2-Enterprise connect leaves only about 16 KB as minimum free heap, the full design
// (1 h of 10 s slots + 2-min buckets = 8400 bytes) did not fit with a safe margin. 5-min buckets would be the
// next step but 300 s does not fit the u8 seconds field of the BLE header, so 4 min (240 s) it is.
// A tier-1 slot that ages out is folded into the accumulator of its bucket. When the bucket is
// complete (or the next slot belongs to another bucket) it is written to tier 2.
//
// There is no real-time clock: a slot has a sequence number (uint32, counts slots since boot) and only the
// newest slot has a time (millis() of its due time). The age of every slot follows from that, see ageMs().
// All time differences use uint32 arithmetic and survive the 49 day wrap of millis().
//
// Aggregation rules (mirror pwa/history.js merge()): interior, outside and power are weighted means over
// the valid slots with a known value, the fuel counter is the maximum, the phase is Heating if any slot
// heated (a heating bucket stays a heating bucket), otherwise the most frequent phase (ties: the latest).
// A bucket without any valid slot is invalid (the PWA breaks the line there).
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace wh {
namespace hist {

constexpr uint8_t kFormatVersion = 1;
constexpr uint32_t kPeriodMs = 10000;       // tier 1 slot
constexpr uint8_t kBucketSlots = 24;        // slots per tier-2 bucket (240 s)
constexpr uint32_t kBucketPeriodMs = kPeriodMs * kBucketSlots;
constexpr uint16_t kT1Slots = 180;          // 30 min
constexpr uint16_t kT2Slots = 353;          // 23.5 h (rounded up to whole buckets)
static_assert(kBucketPeriodMs / 1000 <= 255, "the BLE header carries the bucket period in seconds as u8");
static_assert((uint32_t)kT1Slots * kPeriodMs + (uint32_t)kT2Slots * kBucketPeriodMs >= 24UL * 3600 * 1000,
              "the two tiers cover 24 h");
static_assert(kBucketPeriodMs % 1000 == 0, "the BLE header carries the bucket period in whole seconds");
constexpr size_t kRecordBytes = 8;

constexpr int16_t kUnknownDC = INT16_MIN;   // same sentinel as the status
constexpr uint8_t kOutsideUnknown = 0xFF;
constexpr uint8_t kPhaseHeating = 2;        // wh::HeaterPhase::Heating
constexpr uint8_t kPhaseCount = 8;          // 3 bits

// flags byte
constexpr uint8_t kFlagPhaseMask = 0x07;
constexpr uint8_t kFlagValid = 0x08;        // 0: the receiver could not sample (nothing invented)
constexpr uint8_t kFlagAggregate = 0x10;    // tier-2 bucket made of more than one slot

// One stored sample. Little endian on the wire (see pack/unpack), the RAM layout is the same on the ESP32.
struct Record {
  uint8_t flags;        // b0-2 phase, b3 valid, b4 aggregate
  uint8_t powerRaw;     // as in the LoRa status, W = raw * 20.7
  uint16_t fuelUsedMl;
  int16_t interior_dC;  // 0.1 degC, kUnknownDC = unknown
  uint8_t outsideRaw;   // 0.5 degC steps, (T + 40) * 2, 0xFF unknown (-40..+87 degC)
  uint8_t weight;       // number of valid slots behind it (1 in tier 1)
};
static_assert(sizeof(Record) == kRecordBytes, "Record must be 8 bytes");

// Input of the sampler (what ctrlTask knows).
struct Sample {
  bool valid = false;
  uint8_t phase = 0;
  uint8_t powerRaw = 0;
  uint16_t fuelUsedMl = 0;
  int16_t interior_dC = kUnknownDC;
  int16_t outside_dC = kUnknownDC;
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

inline Record makeInvalid() {
  Record r;
  memset(&r, 0, sizeof(r));
  r.interior_dC = kUnknownDC;
  r.outsideRaw = kOutsideUnknown;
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
  return r;
}

// Wire format of one record: 8 bytes, little endian.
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
}
inline Record unpackRecord(const uint8_t* i) {
  Record r;
  r.flags = i[0];
  r.powerRaw = i[1];
  r.fuelUsedMl = (uint16_t)(i[2] | (i[3] << 8));
  r.interior_dC = (int16_t)(uint16_t)(i[4] | (i[5] << 8));
  r.outsideRaw = i[6];
  r.weight = i[7];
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
    return r;
  }
};

// What a download will contain, frozen when it starts. Order on the wire: tier 2 oldest to newest, then
// tier 1 oldest to newest (so the whole stream is oldest first).
struct Plan {
  uint16_t n2 = 0;          // tier-2 entries (incl. the partial bucket still in the accumulator)
  uint16_t n1 = 0;          // tier-1 entries
  uint32_t firstBucket = 0; // id of the oldest tier-2 entry
  uint32_t firstSeq = 0;    // sequence number of the oldest tier-1 entry
  uint32_t ageT1Ms = 0;     // age of the newest tier-1 slot when the plan was made
  uint32_t ageT2Ms = 0;     // age of the first slot of the newest tier-2 bucket
  uint16_t total() const { return (uint16_t)(n1 + n2); }
};

// Buffers are owned by the caller (static or one allocation at boot). Not thread safe: the owner locks.
class Ring {
 public:
  // cap1 / cap2 > 0. Both buffers are used as given and never reallocated.
  bool init(Record* t1, uint16_t cap1, Record* t2, uint16_t cap2) {
    if (!t1 || !t2 || cap1 == 0 || cap2 == 0) return false;
    t1_ = t1;
    t2_ = t2;
    cap1_ = cap1;
    cap2_ = cap2;
    reset();
    return true;
  }
  void reset() {
    nextSeq_ = 0;
    count1_ = 0;
    count2_ = 0;
    newestBucket_ = 0;
    newestMs_ = 0;
    acc_ = Acc();
    started_ = false;
  }
  bool ready() const { return t1_ != nullptr; }
  uint16_t cap1() const { return cap1_; }
  uint16_t cap2() const { return cap2_; }
  uint16_t count1() const { return count1_; }
  uint16_t count2() const { return count2_; }  // complete buckets in tier 2 (without the accumulator)
  uint32_t nextSeq() const { return nextSeq_; }
  bool empty() const { return !started_; }

  // Called at least every period. Appends the slots that are due: the first with `s`, slots missed by a
  // stalled caller as invalid. Returns the number of slots appended. `now` is millis() (wraps).
  uint32_t advance(uint32_t nowMs, const Sample& s) {
    if (!t1_) return 0;
    if (!started_) {
      started_ = true;
      newestMs_ = nowMs;
      push(makeRecord(s));
      return 1;
    }
    uint32_t pushed = 0;
    bool first = true;
    while ((int32_t)(nowMs - (uint32_t)(newestMs_ + kPeriodMs)) >= 0) {
      newestMs_ += kPeriodMs;
      push(first ? makeRecord(s) : makeInvalid());
      first = false;
      pushed++;
      if (pushed > (uint32_t)cap1_ + kBucketSlots) {  // stalled for more than the whole tier 1: resync
        newestMs_ = nowMs;
        break;
      }
    }
    return pushed;
  }

  // Age of slot `seq` in ms at time now.
  uint32_t ageMs(uint32_t nowMs, uint32_t seq) const {
    return (uint32_t)(nowMs - newestMs_) + (uint32_t)(nextSeq_ - 1 - seq) * kPeriodMs;
  }

  // maxAgeMs == 0: everything. Entries older than maxAgeMs are left out (a bucket counts by its first slot).
  Plan makePlan(uint32_t nowMs, uint32_t maxAgeMs) const {
    Plan p;
    if (!started_) return p;
    const uint32_t newest = nextSeq_ - 1;
    p.ageT1Ms = (uint32_t)(nowMs - newestMs_);
    // tier 1
    uint32_t oldest1 = nextSeq_ - count1_;
    uint32_t first1 = oldest1;
    bool any1 = true;
    if (maxAgeMs != 0) {
      if (p.ageT1Ms > maxAgeMs) any1 = false;
      else {
        const uint32_t back = (maxAgeMs - p.ageT1Ms) / kPeriodMs;  // slots older than the newest that still fit
        if (back < newest - oldest1) first1 = newest - back;
      }
    }
    if (any1) {
      p.firstSeq = first1;
      p.n1 = (uint16_t)(nextSeq_ - first1);
    }
    // tier 2
    const bool hasAcc = acc_.slots > 0;
    const uint32_t total2 = (uint32_t)count2_ + (hasAcc ? 1 : 0);
    if (total2 > 0) {
      const uint32_t newestB = hasAcc ? acc_.bucket : newestBucket_;
      const uint32_t oldestB = newestB - (total2 - 1);
      p.ageT2Ms = ageMs(nowMs, newestB * kBucketSlots);
      uint32_t firstB = oldestB;
      bool any2 = true;
      if (maxAgeMs != 0) {
        if (p.ageT2Ms > maxAgeMs) any2 = false;
        else {
          const uint32_t back = (maxAgeMs - p.ageT2Ms) / kBucketPeriodMs;
          if (back < newestB - oldestB) firstB = newestB - back;
        }
      }
      if (any2) {
        p.firstBucket = firstB;
        p.n2 = (uint16_t)(newestB - firstB + 1);
      }
    }
    return p;
  }

  // Index i of the plan (0 = oldest). Returns false if the entry is gone (aged out while downloading).
  bool read(const Plan& p, uint16_t i, Record& out) const {
    if (i < p.n2) return getBucket(p.firstBucket + i, out);
    return getSlot(p.firstSeq + (uint16_t)(i - p.n2), out);
  }

  bool getSlot(uint32_t seq, Record& out) const {
    if (!started_ || count1_ == 0) return false;
    if ((uint32_t)(nextSeq_ - seq) > count1_ || seq >= nextSeq_) return false;
    out = t1_[seq % cap1_];
    return true;
  }
  bool getBucket(uint32_t id, Record& out) const {
    if (acc_.slots > 0 && id == acc_.bucket) {
      out = acc_.finish();
      return true;
    }
    if (count2_ == 0) return false;
    if ((uint32_t)(newestBucket_ - id) >= count2_ || id > newestBucket_) return false;
    out = t2_[id % cap2_];
    return true;
  }

 private:
  void push(const Record& r) {
    if (count1_ == cap1_) {
      const uint32_t old = nextSeq_ - cap1_;
      fold(t1_[old % cap1_], old / kBucketSlots);
    }
    t1_[nextSeq_ % cap1_] = r;
    nextSeq_++;
    if (count1_ < cap1_) count1_++;
  }
  void fold(const Record& r, uint32_t bucket) {
    if (acc_.slots > 0 && acc_.bucket != bucket) flush();
    if (acc_.slots == 0) acc_.reset(bucket);
    acc_.add(r);
    if (acc_.slots >= kBucketSlots) flush();
  }
  void flush() {
    t2_[acc_.bucket % cap2_] = acc_.finish();
    newestBucket_ = acc_.bucket;
    if (count2_ < cap2_) count2_++;
    acc_.slots = 0;
  }

  Record* t1_ = nullptr;
  Record* t2_ = nullptr;
  uint16_t cap1_ = 0, cap2_ = 0;
  uint16_t count1_ = 0, count2_ = 0;
  uint32_t nextSeq_ = 0;
  uint32_t newestBucket_ = 0;
  uint32_t newestMs_ = 0;
  Acc acc_;
  bool started_ = false;
};

// ---- heap guard (pure decisions, the firmware feeds in the numbers) ----

struct Sizes {
  uint16_t t1 = 0;
  uint16_t t2 = 0;
  size_t bytes() const { return (size_t)(t1 + t2) * kRecordBytes; }
};

// Chooses the largest of full, half, quarter size whose allocation leaves at least marginBytes free and fits
// into the largest free block. The firmware passes the minimum free heap seen so far (incl. the WiFi peak) as
// freeBytes, so that the same peak still leaves marginBytes after the allocation. t1 == 0 means: history disabled.
inline Sizes chooseSizes(size_t freeBytes, size_t largestBlock, size_t marginBytes) {
  for (uint8_t shift = 0; shift < 3; shift++) {
    Sizes s;
    s.t1 = (uint16_t)(kT1Slots >> shift);
    s.t2 = (uint16_t)(kT2Slots >> shift);
    const size_t b = s.bytes();
    if (b <= largestBlock && freeBytes >= b && freeBytes - b >= marginBytes) return s;
  }
  return Sizes();
}

// When to allocate the buffers. A WPA2-Enterprise (PEAP) connect needs a large transient heap peak (about
// 110 KB on the receiver), so the free heap at boot says little. The buffers are allocated once that peak has
// happened and esp_get_minimum_free_heap_size() has seen it:
//   - settleMs after MQTT connected for the first time (WiFi + MQTT are up, discovery published), or
//   - waitMs after WiFi connected for the first time (broker unreachable), or
//   - waitMs after boot if WiFi never connected (no WiFi configured or out of reach; the min free heap
//     then includes the failed connect attempts so far).
// linkState: 0 = no WiFi, 1 = WiFi only, 2 = WiFi and MQTT (netTaskLinkState()).
class AllocTrigger {
 public:
  enum Reason : uint8_t { NotYet = 0, Mqtt, WifiOnly, NoWifi };
  AllocTrigger(uint32_t waitMs, uint32_t settleMs) : wait_(waitMs), settle_(settleMs) {}
  // Call regularly with millis() and the link state. Returns the reason once due (and from then on).
  Reason update(uint32_t nowMs, uint8_t linkState) {
    if (!started_) {
      started_ = true;
      bootMs_ = nowMs;
    }
    if (linkState >= 1 && !wifi_) {
      wifi_ = true;
      wifiMs_ = nowMs;
    }
    if (linkState >= 2 && !mqtt_) {
      mqtt_ = true;
      mqttMs_ = nowMs;
    }
    if (mqtt_ && (uint32_t)(nowMs - mqttMs_) >= settle_) return Mqtt;
    if (wifi_ && (uint32_t)(nowMs - wifiMs_) >= wait_) return WifiOnly;
    if (!wifi_ && (uint32_t)(nowMs - bootMs_) >= wait_) return NoWifi;
    return NotYet;
  }

 private:
  uint32_t wait_, settle_;
  bool started_ = false, wifi_ = false, mqtt_ = false;
  uint32_t bootMs_ = 0, wifiMs_ = 0, mqttMs_ = 0;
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
