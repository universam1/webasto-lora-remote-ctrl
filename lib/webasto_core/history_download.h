#pragma once
// State machine of one history download (pure, no Arduino, no heap, host testable).
// The BLE owner task calls step() every service tick. A chunk is built into one fixed buffer and handed to a
// send function; when the stack cannot take it (returns false) the same chunk is rebuilt and retried on the
// next tick. Nothing here blocks.
#include <stddef.h>
#include <stdint.h>

#include "history_ble.h"

namespace wh {
namespace hist {

// What the download reads from. The firmware implementation takes its lock inside these calls.
class Source {
 public:
  virtual ~Source() {}
  virtual bool allowed() = 0;                                    // false: heap guard refuses downloads
  virtual Plan plan(uint32_t nowMs, uint32_t maxAgeMs) = 0;      // frozen view for one download
  // Reads up to `max` records starting at plan index `from`; entries that aged out meanwhile come back
  // as invalid records so that count and order stay intact. Returns the number of records written.
  virtual uint8_t read(const Plan& p, uint16_t from, Record* out, uint8_t max) = 0;
};

using SendFn = bool (*)(void* ctx, const uint8_t* data, size_t len);

constexpr uint8_t kChunksPerTick = 4;
constexpr uint32_t kStallMs = 10000;  // no chunk accepted for this long: abort
constexpr uint8_t kEndOk = 0;
constexpr uint8_t kEndShort = 1;

class Download {
 public:
  enum State : uint8_t { Idle, Header, Data, End };
  enum Outcome : uint8_t { None, Finished, Stalled };

  bool active() const { return state_ != Idle; }
  uint8_t cmdId() const { return cmdId_; }

  // mtuPayload = ATT MTU - 3 (at least 19 so that the header fits).
  void start(uint8_t cmdId, const Plan& p, size_t mtuPayload, uint32_t nowMs) {
    cmdId_ = cmdId;
    plan_ = p;
    perChunk_ = recordsPerChunk(mtuPayload);
    next_ = 0;
    seq_ = 0;
    chunks_ = 0;
    state_ = Header;
    lastProgress_ = nowMs;
  }
  void abort() { state_ = Idle; }

  Outcome step(Source& src, uint32_t nowMs, SendFn send, void* ctx) {
    if (state_ == Idle) return None;
    for (uint8_t i = 0; i < kChunksPerTick && state_ != Idle; i++) {
      size_t len = 0;
      if (state_ == Header) {
        len = encodeHeader(seq_, cmdId_, plan_, buf_);
      } else if (state_ == Data) {
        Record r[kMaxPerChunk];
        uint8_t want = perChunk_ < kMaxPerChunk ? perChunk_ : kMaxPerChunk;
        if ((uint32_t)plan_.total() - next_ < want) want = (uint8_t)(plan_.total() - next_);
        const uint8_t got = src.read(plan_, next_, r, want);
        len = encodeData(seq_, r, got, buf_);
        pendingCount_ = got;
      } else {
        len = encodeEnd(seq_, chunks_, next_, kEndOk, buf_);
      }
      if (!send(ctx, buf_, len)) break;  // retry next tick
      lastProgress_ = nowMs;
      seq_++;
      if (state_ == Header) {
        chunks_++;
        state_ = plan_.total() ? Data : End;
      } else if (state_ == Data) {
        chunks_++;
        next_ = (uint16_t)(next_ + pendingCount_);
        if (next_ >= plan_.total() || pendingCount_ == 0) state_ = End;
      } else {
        state_ = Idle;
        return Finished;
      }
    }
    if (state_ != Idle && (uint32_t)(nowMs - lastProgress_) >= kStallMs) {
      state_ = Idle;
      return Stalled;
    }
    return None;
  }

 private:
  static constexpr uint8_t kMaxPerChunk = 16;  // (244 - 2) / 16 = 15 records of 16 bytes
  State state_ = Idle;
  Plan plan_;
  uint8_t cmdId_ = 0;
  uint8_t perChunk_ = 1;
  uint8_t seq_ = 0;
  uint8_t pendingCount_ = 0;
  uint16_t next_ = 0;
  uint16_t chunks_ = 0;
  uint32_t lastProgress_ = 0;
  uint8_t buf_[kMaxChunk];
};

}  // namespace hist
}  // namespace wh
