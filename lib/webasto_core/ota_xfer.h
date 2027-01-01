#pragma once
// Pure logic of the over-the-air update over BLE (docs/ble.md, section Bulk transfer, subs OtaStart and OtaFinish).
// No ESP includes, host testable: the OtaStart arguments and their checks, the phase of an update, the pipe that
// turns wire bytes into a hashed image written in 4 KB sectors, and the driver around a streaming inflate step.
// The ESP side (lib/common/bulk_task.cpp) plugs ROM tinfl_decompress, PSA SHA-256 and esp_ota_write into the
// templates.
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include "ble_profile.h"
#include "bulk_rx.h"
#include "heater_types.h"

namespace wh {
namespace ota {

constexpr uint8_t kRoleReceiver = 1;  // role byte of OtaStart (differs from ble::Role, which counts from 0)
constexpr uint8_t kRoleSender = 2;
constexpr uint8_t kRoleLight = 3;
constexpr uint8_t kFlagZlib = 0x01;  // the wire stream is zlib (RFC 1950); other bits must be 0
constexpr size_t kShaLen = 32;
constexpr size_t kStartArgsLen = 1 + 1 + 4 + 4 + kShaLen + 2;  // role, flags, wireSize, imageSize, sha256, window
constexpr size_t kSector = 4096;                               // esp_ota_write goes out in whole sectors
constexpr size_t kDictSize = 32768;                            // inflate window, used as a circular output buffer
constexpr uint32_t kFinishTimeoutMs = 60000;                   // DONE delivered, OtaFinish not received
constexpr uint32_t kRestartDelayMs = 2000;                     // after the boot partition is set

struct Start {
  uint8_t role = 0;
  uint8_t flags = 0;
  uint32_t wireSize = 0;
  uint32_t imageSize = 0;
  uint8_t sha[kShaLen] = {0};
  uint16_t window = 0;
  bool zlib() const { return (flags & kFlagZlib) != 0; }
};

// OtaStart role byte of a device (ble::Role is 0 receiver, 1 sender, 2 light).
inline uint8_t ownRole(uint8_t bleRole) { return bleRole == ble::RoleSender ? kRoleSender : bleRole == ble::RoleLight ? kRoleLight : kRoleReceiver; }

// args = [role u8][flags u8][wireSize u32 LE][imageSize u32 LE][sha256 32][window u16 LE]. Ok or Unsupported (wrong
// length, a role that is not the device's own, unknown flag bits, zero sizes or window, raw with wireSize !=
// imageSize). The slot size is checked by the caller, which knows the partition.
inline uint8_t parseStart(const uint8_t* a, size_t n, uint8_t ownRoleByte, Start& out) {
  const uint8_t bad = (uint8_t)CmdResult::Unsupported;
  if (!a || n != kStartArgsLen) return bad;
  Start s;
  s.role = a[0];
  s.flags = a[1];
  s.wireSize = bulk::rd32(a + 2);
  s.imageSize = bulk::rd32(a + 6);
  memcpy(s.sha, a + 10, kShaLen);
  s.window = (uint16_t)(a[10 + kShaLen] | (a[11 + kShaLen] << 8));
  if (s.role != ownRoleByte) return bad;
  if (s.flags & (uint8_t)~kFlagZlib) return bad;
  if (s.wireSize == 0 || s.imageSize == 0 || s.window == 0) return bad;
  if (!s.zlib() && s.wireSize != s.imageSize) return bad;
  out = s;
  return (uint8_t)CmdResult::Ok;
}

// The app descriptor of an image names its build (project_name, 32 bytes, set per environment in CMakeLists.txt:
// webasto_receiver for CAN receivers, webasto_receiver_wbus, webasto_sender). An image goes onto a device only when
// the name equals the one of the running image. An unreadable or empty name never matches.
constexpr size_t kProjectNameLen = 32;
inline bool sameBuild(const char* running, const char* image) {
  if (!running || !image || running[0] == '\0') return false;
  return strncmp(running, image, kProjectNameLen) == 0;
}

inline bool fitsSlot(const Start& s, uint32_t slotSize) { return s.imageSize <= slotSize; }

// Phase of one update, owned by the bulk task. Receiving until every wire byte is in and written, then it waits
// for OtaFinish (kFinishTimeoutMs), then Finishing until the boot partition is set.
class Phase {
 public:
  enum class S : uint8_t { Idle, Receiving, AwaitFinish, Finishing };
  void begin() { s_ = S::Receiving; }
  void dataDone(uint32_t nowMs) {
    if (s_ == S::Receiving) {
      s_ = S::AwaitFinish;
      since_ = nowMs;
    }
  }
  // True once, when the update waits for it.
  bool takeFinish() {
    if (s_ != S::AwaitFinish) return false;
    s_ = S::Finishing;
    return true;
  }
  bool finishTimedOut(uint32_t nowMs) const { return s_ == S::AwaitFinish && (uint32_t)(nowMs - since_) >= kFinishTimeoutMs; }
  S state() const { return s_; }

 private:
  S s_ = S::Idle;
  uint32_t since_ = 0;
};

enum class Err : uint8_t {
  None = 0,
  Inflate,     // zlib error, or no progress
  Size,        // more bytes than imageSize, or fewer at the end
  Flash,       // esp_ota_write failed
  Trailing,    // wire bytes after the end of the zlib stream
  Incomplete,  // all wire bytes in, but the zlib stream did not end
};

inline const char* errText(Err e) {
  switch (e) {
    case Err::None: return "none";
    case Err::Inflate: return "zlib error";
    case Err::Size: return "size mismatch";
    case Err::Flash: return "flash write failed";
    case Err::Trailing: return "data after the zlib stream";
    case Err::Incomplete: return "zlib stream incomplete";
  }
  return "?";
}

// Decompressed (or raw) image bytes -> size limit, running hash, sector buffer, flash. Hash: update(p, n).
// Flash: bool write(p, n). The sector buffer (kSector bytes) belongs to the caller.
template <class Hash, class Flash>
class ImagePipe {
 public:
  void begin(Hash* h, Flash* f, uint8_t* sector, uint32_t imageSize) {
    hash_ = h;
    flash_ = f;
    sector_ = sector;
    imageSize_ = imageSize;
    written_ = 0;
    fill_ = 0;
  }

  Err push(const uint8_t* p, size_t n) {
    if (n > (size_t)(imageSize_ - written_)) return Err::Size;
    hash_->update(p, n);
    written_ += (uint32_t)n;
    while (n) {
      size_t k = kSector - fill_;
      if (k > n) k = n;
      memcpy(sector_ + fill_, p, k);
      fill_ += k;
      p += k;
      n -= k;
      if (fill_ == kSector) {
        fill_ = 0;
        if (!flash_->write(sector_, kSector)) return Err::Flash;
      }
    }
    return Err::None;
  }

  // After the last byte: writes the partial sector and checks the total.
  Err finish() {
    if (written_ != imageSize_) return Err::Size;
    if (fill_) {
      const size_t n = fill_;
      fill_ = 0;
      if (!flash_->write(sector_, n)) return Err::Flash;
    }
    return Err::None;
  }

  uint32_t written() const { return written_; }

 private:
  Hash* hash_ = nullptr;
  Flash* flash_ = nullptr;
  uint8_t* sector_ = nullptr;
  uint32_t imageSize_ = 0;
  uint32_t written_ = 0;
  size_t fill_ = 0;
};

enum class Step : uint8_t { NeedInput, MoreOutput, Done, Error };

// Streaming inflate over a circular dictionary of kDictSize bytes, shaped like tinfl_decompress: the step consumes
// part or all of the input, writes at most *outLen bytes at `out` (inside `dict`, never past its end) and reports
//   NeedInput  : all input consumed, wants more
//   MoreOutput : output space was the limit, call again
//   Done       : stream ended (zlib trailer checked)
//   Error      : corrupt stream
// StepFn: Step step(const uint8_t* in, size_t* inLen, uint8_t* dict, uint8_t* out, size_t* outLen).
// Out: Err push(const uint8_t*, size_t).
template <class StepFn, class Out>
class Inflater {
 public:
  void begin(StepFn* step, Out* out, uint8_t* dict) {
    step_ = step;
    out_ = out;
    dict_ = dict;
    ofs_ = 0;
    done_ = false;
  }

  Err feed(const uint8_t* in, size_t n) {
    if (done_) return n ? Err::Trailing : Err::None;
    for (;;) {
      size_t inLen = n;
      size_t outLen = kDictSize - ofs_;
      const Step st = step_->step(in, &inLen, dict_, dict_ + ofs_, &outLen);
      in += inLen;
      n -= inLen;
      if (outLen) {
        const Err e = out_->push(dict_ + ofs_, outLen);
        if (e != Err::None) return e;
        ofs_ = (ofs_ + outLen) & (kDictSize - 1);
      }
      if (st == Step::Error) return Err::Inflate;
      if (st == Step::Done) {
        done_ = true;
        return n ? Err::Trailing : Err::None;
      }
      if (n == 0 && st == Step::NeedInput) return Err::None;
      if (inLen == 0 && outLen == 0) return Err::Inflate;  // no progress: a stuck decoder must not spin
    }
  }

  // After the last wire byte: the zlib stream must have ended.
  Err finish() const { return done_ ? Err::None : Err::Incomplete; }
  bool done() const { return done_; }

 private:
  StepFn* step_ = nullptr;
  Out* out_ = nullptr;
  uint8_t* dict_ = nullptr;
  size_t ofs_ = 0;
  bool done_ = false;
};

}  // namespace ota
}  // namespace wh
