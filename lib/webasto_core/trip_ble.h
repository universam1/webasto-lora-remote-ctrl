#pragma once
// BLE wire format of the trip list (pure, host testable). Request on the Command characteristic:
// [OP_TRIPS_GET u8][cmdId u8]. The answer comes on the History characteristic, oldest trip first:
//   kind 3 data: [3][seq u8][Trip * k], k <= (MTU - 3 - 20 - 2) / 19
//   kind 2 end : as in history_ble.h ([chunks u16][records u16][status u8])
// seq starts at 0 with the first data chunk. One trip is 19 bytes, little endian:
//   id u32, start epoch u32, end epoch u32, start km u24, end km u24, flags u8
//   flags b0 = open (still driving), b1 = recovered or arrival lost, b2 = dated (epochs are real time),
//   b3 = departure at home (home WiFi connected), b4 = arrival at home
// An epoch of 0 is unknown. km 0xFFFFFF is unknown.
#include <stddef.h>
#include <stdint.h>

#include "history_download.h"
#include "trip_log.h"

namespace wh {
namespace trip {

constexpr uint8_t kKindTrips = 3;
constexpr size_t kTripBytes = 19;
constexpr uint8_t kTripFlagOpen = 1, kTripFlagGuess = 2, kTripFlagDated = 4, kTripFlagStartHome = 8, kTripFlagEndHome = 16;

class TripSource {
 public:
  virtual ~TripSource() {}
  virtual uint16_t count() = 0;                     // trips in the list, oldest first
  virtual bool get(uint16_t i, Trip& out) = 0;      // false: gone meanwhile
};

inline void putTrip(const Trip& t, uint8_t* o) {
  hist::put32(o, t.id);
  hist::put32(o + 4, t.startEpoch);
  hist::put32(o + 8, t.endEpoch);
  for (int i = 0; i < 3; i++) {
    o[12 + i] = (uint8_t)(t.startKm >> (8 * i));
    o[15 + i] = (uint8_t)(t.endKm >> (8 * i));
  }
  o[18] = (uint8_t)((t.open() ? kTripFlagOpen : 0) | ((t.flags & (Trip::Recovered | Trip::EndLost)) ? kTripFlagGuess : 0) |
                    (t.startEpoch ? kTripFlagDated : 0) | ((t.flags & Trip::StartHome) ? kTripFlagStartHome : 0) |
                    ((t.flags & Trip::EndHome) ? kTripFlagEndHome : 0));
}

inline bool decodeTripsRequest(const uint8_t* d, size_t len, uint8_t opCode, uint8_t& cmdId) {
  if (!d || len != 2 || d[0] != opCode || d[1] == 0) return false;
  cmdId = d[1];
  return true;
}

inline uint8_t tripsPerChunk(size_t mtuPayload) {
  if (mtuPayload > hist::kMaxChunk) mtuPayload = hist::kMaxChunk;
  if (mtuPayload < hist::kChunkOverhead + kTripBytes) return 1;
  return (uint8_t)((mtuPayload - hist::kChunkOverhead) / kTripBytes);
}

// Builds the data chunk that starts at trip index `from` (at most `max` trips). Returns its length, 0 if empty.
inline size_t encodeTripChunk(TripSource& src, uint8_t seq, uint16_t from, uint8_t max, uint8_t* o, uint8_t& got) {
  o[0] = kKindTrips;
  o[1] = seq;
  got = 0;
  const uint16_t n = src.count();
  for (; got < max && (uint32_t)from + got < n; got++) {
    Trip t;
    if (!src.get((uint16_t)(from + got), t)) break;
    putTrip(t, o + hist::kChunkOverhead + (size_t)got * kTripBytes);
  }
  return got ? hist::kChunkOverhead + (size_t)got * kTripBytes : 0;
}

// State machine like hist::Download: step() sends up to a few chunks per tick, a refused chunk is rebuilt next tick.
class TripDownload {
 public:
  enum Outcome : uint8_t { None, Finished, Stalled };
  bool active() const { return active_; }
  uint8_t cmdId() const { return cmdId_; }
  void start(uint8_t cmdId, size_t mtuPayload, uint32_t nowMs) {
    cmdId_ = cmdId;
    per_ = tripsPerChunk(mtuPayload);
    next_ = 0;
    seq_ = 0;
    chunks_ = 0;
    active_ = true;
    end_ = false;
    last_ = nowMs;
  }
  void abort() { active_ = false; }

  Outcome step(TripSource& src, uint32_t nowMs, hist::SendFn send, void* ctx) {
    if (!active_) return None;
    for (uint8_t i = 0; i < hist::kChunksPerTick && active_; i++) {
      size_t len = 0;
      uint8_t got = 0;
      if (!end_) {
        len = encodeTripChunk(src, seq_, next_, per_, buf_, got);
        if (len == 0) end_ = true;
      }
      if (end_) len = hist::encodeEnd(seq_, chunks_, next_, hist::kEndOk, buf_);
      if (!send(ctx, buf_, len)) break;
      last_ = nowMs;
      seq_++;
      if (end_) {
        active_ = false;
        return Finished;
      }
      chunks_++;
      next_ = (uint16_t)(next_ + got);
    }
    if (active_ && (uint32_t)(nowMs - last_) >= hist::kStallMs) {
      active_ = false;
      return Stalled;
    }
    return None;
  }

 private:
  bool active_ = false, end_ = false;
  uint8_t cmdId_ = 0, per_ = 1, seq_ = 0;
  uint16_t next_ = 0, chunks_ = 0;
  uint32_t last_ = 0;
  uint8_t buf_[hist::kMaxChunk];
};

}  // namespace trip
}  // namespace wh
