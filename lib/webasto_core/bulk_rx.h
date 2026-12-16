#pragma once
// Receive side of the BLE bulk transfer (docs/ble.md, section Bulk transfer). Pure logic, no ESP includes, host
// testable: CRC-32, in-order acceptance by offset, ACK / NAK / DONE cadence, the 10 s frame timeout, the 5 s timeout
// for delivering DONE, and the SPSC ring that carries frames from the NimBLE host task to the bulk task.
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include <atomic>

#include "ble_profile.h"

namespace wh {
namespace bulk {

constexpr size_t kMaxFrame = 512;            // ATT attribute value limit of the NimBLE stack
constexpr size_t kNotifMax = 13;             // DONE is the longest notification
constexpr uint32_t kFrameTimeoutMs = 10000;  // no accepted in-order frame for this long: FAILED + Timeout
constexpr uint32_t kDoneTimeoutMs = 5000;    // complete, but DONE not delivered for this long: FAILED + Timeout
constexpr uint32_t kNakIntervalMs = 100;     // at most one NAK per interval

// CRC-32 (IEEE 802.3, reflected, java.util.zip.CRC32 compatible). `crc` is the finished value of the bytes so far,
// start with 0. Two table lookups per byte from a 16 entry table.
struct CrcTable {
  uint32_t v[16];
  constexpr CrcTable() : v() {
    for (uint32_t i = 0; i < 16; ++i) {
      uint32_t c = i;
      for (int k = 0; k < 4; ++k) c = (c & 1u) ? (c >> 1) ^ 0xEDB88320u : (c >> 1);
      v[i] = c;
    }
  }
};
inline constexpr CrcTable kCrcTable{};

inline uint32_t crc32Update(uint32_t crc, const uint8_t* d, size_t n) {
  uint32_t c = ~crc;
  for (size_t i = 0; i < n; ++i) {
    c ^= d[i];
    c = kCrcTable.v[c & 0xF] ^ (c >> 4);
    c = kCrcTable.v[c & 0xF] ^ (c >> 4);
  }
  return ~c;
}

inline uint32_t rd32(const uint8_t* p) {
  return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
inline void wr32(uint8_t* p, uint32_t v) {
  p[0] = (uint8_t)v;
  p[1] = (uint8_t)(v >> 8);
  p[2] = (uint8_t)(v >> 16);
  p[3] = (uint8_t)(v >> 24);
}

// State of one transfer. Owned by one task; nothing here blocks or allocates.
class Rx {
 public:
  enum class State : uint8_t { Idle, Open, Complete, Failed };
  enum class Frame : uint8_t { Accepted, Duplicate, Gap, Rejected };

  void begin(uint32_t total, uint16_t window, uint32_t nowMs) {
    *this = Rx();
    total_ = total;
    ackStep_ = window / 2 ? (uint32_t)(window / 2) : 1u;
    lastFrameMs_ = nowMs;
    state_ = State::Open;
  }

  // frame = [offset u32 LE][payload]. On Accepted, payload/n is the part to consume (cut at `total`); the CRC and
  // the position are already advanced.
  Frame onFrame(const uint8_t* frame, size_t len, uint32_t nowMs, const uint8_t*& payload, size_t& n) {
    payload = nullptr;
    n = 0;
    if (state_ != State::Open || len <= 4) return Frame::Rejected;
    if (!started_) {
      started_ = true;
      firstMs_ = nowMs;
    }
    const uint32_t off = rd32(frame);
    if (off != expected_) {
      nakPending_ = true;
      return off < expected_ ? Frame::Duplicate : Frame::Gap;
    }
    size_t take = len - 4;
    if (take > (size_t)(total_ - expected_)) take = (size_t)(total_ - expected_);
    payload = frame + 4;
    n = take;
    crc_ = crc32Update(crc_, payload, take);
    expected_ += (uint32_t)take;
    lastAcceptMs_ = nowMs;
    lastFrameMs_ = nowMs;  // only an accepted in-order frame is progress; duplicates and gaps do not reset the timer
    if (expected_ == total_) {
      state_ = State::Complete;
      completeMs_ = nowMs;
      nakPending_ = false;
    }
    return Frame::Accepted;
  }

  // Open: no accepted frame for kFrameTimeoutMs. Complete: DONE not marked delivered within kDoneTimeoutMs.
  bool timedOut(uint32_t nowMs) const {
    if (state_ == State::Open) return (uint32_t)(nowMs - lastFrameMs_) >= kFrameTimeoutMs;
    if (state_ == State::Complete) return !delivered_ && (uint32_t)(nowMs - completeMs_) >= kDoneTimeoutMs;
    return false;
  }
  // The owner calls this once the DONE notification went out.
  void markDelivered() { delivered_ = true; }
  bool delivered() const { return delivered_; }
  void fail() { state_ = State::Failed; }

  // Mode 1 flushes the last sector before DONE may go out; call once all bytes are written (0 for mode 0).
  void finalize(uint32_t flashMs) {
    flashMs_ = flashMs;
    finalized_ = true;
  }

  // Next notification into out (kNotifMax bytes), its length, or 0 when nothing is due. Order: NAK, ACK, DONE.
  size_t nextNotification(uint8_t* out, uint32_t nowMs) {
    if (state_ != State::Open && state_ != State::Complete) return 0;
    if (nakPending_ && (!nakSent_ || (uint32_t)(nowMs - lastNakMs_) >= kNakIntervalMs)) {
      nakPending_ = false;
      nakSent_ = true;
      lastNakMs_ = nowMs;
      out[0] = ble::BULK_NAK;
      wr32(out + 1, expected_);
      return 5;
    }
    if (expected_ != ackedOff_ && (expected_ - ackedOff_ >= ackStep_ || expected_ == total_)) {
      ackedOff_ = expected_;
      out[0] = ble::BULK_ACK;
      wr32(out + 1, expected_);
      wr32(out + 5, crc_);
      return 9;
    }
    if (state_ == State::Complete && finalized_ && !doneSent_) {
      doneSent_ = true;
      out[0] = ble::BULK_DONE;
      wr32(out + 1, total_);
      wr32(out + 5, rxMs());
      wr32(out + 9, flashMs_);
      return 13;
    }
    return 0;
  }

  State state() const { return state_; }
  bool complete() const { return state_ == State::Complete; }
  bool doneSent() const { return doneSent_; }
  uint32_t expected() const { return expected_; }
  uint32_t total() const { return total_; }
  uint32_t crc() const { return crc_; }
  uint32_t rxMs() const { return started_ ? (uint32_t)(lastAcceptMs_ - firstMs_) : 0; }

 private:
  State state_ = State::Idle;
  uint32_t total_ = 0;
  uint32_t expected_ = 0;
  uint32_t crc_ = 0;
  uint32_t ackStep_ = 1;
  uint32_t ackedOff_ = 0;
  uint32_t lastFrameMs_ = 0;
  uint32_t completeMs_ = 0;
  uint32_t firstMs_ = 0;
  uint32_t lastAcceptMs_ = 0;
  uint32_t lastNakMs_ = 0;
  uint32_t flashMs_ = 0;
  bool started_ = false;
  bool nakPending_ = false;
  bool nakSent_ = false;
  bool finalized_ = false;
  bool doneSent_ = false;
  bool delivered_ = false;
};

// Single producer (NimBLE host task) / single consumer (bulk task) ring of records [len u16][bytes]. The storage
// belongs to the caller. A record that does not fit is dropped and counted; the client sees a gap and gets a NAK.
class Ring {
 public:
  void init(uint8_t* buf, size_t cap) {
    buf_ = buf;
    cap_ = (uint32_t)cap;
    head_.store(0);
    tail_.store(0);
    dropped_.store(0);
  }

  bool push(const uint8_t* d, size_t n) {
    const uint32_t need = (uint32_t)n + 2;
    const uint32_t t = tail_.load(std::memory_order_relaxed);
    const uint32_t h = head_.load(std::memory_order_acquire);
    if (n == 0 || n > 0xFFFF || cap_ - (t - h) < need) {
      dropped_.fetch_add(1, std::memory_order_relaxed);
      return false;
    }
    const uint8_t hdr[2] = {(uint8_t)n, (uint8_t)(n >> 8)};
    copyIn(t, hdr, 2);
    copyIn(t + 2, d, n);
    tail_.store(t + need, std::memory_order_release);
    return true;
  }

  // Copies the oldest record into out. False when empty. A record longer than max is discarded.
  bool pop(uint8_t* out, size_t max, size_t& n) {
    const uint32_t h = head_.load(std::memory_order_relaxed);
    if (h == tail_.load(std::memory_order_acquire)) return false;
    uint8_t hdr[2];
    copyOut(h, hdr, 2);
    const size_t len = (size_t)hdr[0] | ((size_t)hdr[1] << 8);
    n = len <= max ? len : 0;
    if (n) copyOut(h + 2, out, n);
    head_.store(h + 2 + (uint32_t)len, std::memory_order_release);
    return true;
  }

  uint32_t used() const { return tail_.load(std::memory_order_acquire) - head_.load(std::memory_order_acquire); }
  uint32_t dropped() const { return dropped_.load(std::memory_order_relaxed); }

 private:
  void copyIn(uint32_t pos, const uint8_t* s, size_t n) {
    const uint32_t i = pos % cap_;
    const size_t first = n < (size_t)(cap_ - i) ? n : (size_t)(cap_ - i);
    memcpy(buf_ + i, s, first);
    if (first < n) memcpy(buf_, s + first, n - first);
  }
  void copyOut(uint32_t pos, uint8_t* d, size_t n) const {
    const uint32_t i = pos % cap_;
    const size_t first = n < (size_t)(cap_ - i) ? n : (size_t)(cap_ - i);
    memcpy(d, buf_ + i, first);
    if (first < n) memcpy(d + first, buf_, n - first);
  }

  uint8_t* buf_ = nullptr;
  uint32_t cap_ = 1;
  std::atomic<uint32_t> head_{0};
  std::atomic<uint32_t> tail_{0};
  std::atomic<uint32_t> dropped_{0};
};

// Ring storage for a window: the window itself plus the 2 byte record headers and 4 byte offsets, and one frame.
inline size_t ringBytes(uint16_t window) { return (size_t)window + window / 4u + 2u * kMaxFrame; }

}  // namespace bulk
}  // namespace wh
