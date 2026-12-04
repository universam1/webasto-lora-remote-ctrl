#pragma once
// Append-only record log on raw NOR flash (pure logic, host testable behind NorIo).
//
// Layout: the partition is an array of 4 KB sectors used as a ring. Sector s holds the sector with sequence number
// seq where seq % sectorCount == s. A sector starts with a 16 byte header (magic, seq, CRC16) followed by
// kEntriesPerSector entries of 10 bytes (8 byte record, CRC16). An erased entry (all 0xFF) is free. A record's
// index is seq * kEntriesPerSector + position; indices grow without bound, oldest()..head() are readable.
//
// Crash safety: an entry cut by a power loss fails its CRC and is skipped, never rewritten. A sector erased but
// without header is ignored at boot and opened again by the next append. A sector is erased only when it is
// opened, so a lap costs one erase per sector.
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace wh {
namespace hist {

class NorIo {
 public:
  virtual ~NorIo() {}
  virtual uint32_t sectorCount() = 0;
  virtual bool read(uint32_t off, void* buf, size_t len) = 0;
  virtual bool write(uint32_t off, const void* buf, size_t len) = 0;  // only clears bits
  virtual bool eraseSector(uint32_t sector) = 0;
};

constexpr uint32_t kSectorBytes = 4096;
constexpr uint32_t kLogHeaderBytes = 16;
constexpr uint32_t kLogEntryBytes = 10;
constexpr uint32_t kEntriesPerSector = (kSectorBytes - kLogHeaderBytes) / kLogEntryBytes;  // 408
constexpr uint32_t kLogMagic = 0x31474C48;   // "HLG1": history log
constexpr uint32_t kTripMagic = 0x31474C54;  // "TLG1": trip log (own sectors at the end of the partition)

inline uint16_t crc16(const uint8_t* d, size_t n) {
  uint16_t c = 0xFFFF;
  for (size_t i = 0; i < n; i++) {
    c ^= (uint16_t)d[i] << 8;
    for (int b = 0; b < 8; b++) c = (c & 0x8000) ? (uint16_t)((c << 1) ^ 0x1021) : (uint16_t)(c << 1);
  }
  return c;
}

// A sector window of another NorIo: sectors [first, first + count) of `base`.
class WindowIo : public NorIo {
 public:
  WindowIo(NorIo* base, uint32_t first, uint32_t count) : base_(base), first_(first), count_(count) {}
  uint32_t sectorCount() override { return count_; }
  bool read(uint32_t off, void* b, size_t l) override { return base_->read(first_ * kSectorBytes + off, b, l); }
  bool write(uint32_t off, const void* b, size_t l) override { return base_->write(first_ * kSectorBytes + off, b, l); }
  bool eraseSector(uint32_t s) override { return base_->eraseSector(first_ + s); }

 private:
  NorIo* base_;
  uint32_t first_, count_;
};

class FlashLog {
 public:
  // Scans the sector headers and the newest sector. False: no usable flash (less than 2 sectors or read error).
  bool begin(NorIo* io, uint32_t magic = kLogMagic) {
    io_ = io;
    magic_ = magic;
    curValid_ = false;
    pos_ = kEntriesPerSector;
    head_ = oldest_ = 0;
    nextSeq_ = 0;
    opened_ = false;
    n_ = io ? io->sectorCount() : 0;
    if (n_ < 2) return false;
    bool any = false;
    uint32_t minSeq = 0, maxSeq = 0;
    for (uint32_t s = 0; s < n_; s++) {
      uint32_t seq;
      if (!readHeader(s, seq) || seq % n_ != s) continue;
      if (!any) minSeq = maxSeq = seq;
      else {
        if (seq < minSeq) minSeq = seq;
        if (seq > maxSeq) maxSeq = seq;
      }
      any = true;
    }
    if (!any) return true;
    uint32_t last = 0;
    bool used = false;
    uint8_t blk[40 * kLogEntryBytes];
    for (uint32_t i = 0; i < kEntriesPerSector;) {
      const uint32_t k = kEntriesPerSector - i < 40 ? kEntriesPerSector - i : 40;
      if (!io_->read((maxSeq % n_) * kSectorBytes + kLogHeaderBytes + i * kLogEntryBytes, blk, k * kLogEntryBytes))
        return false;
      for (uint32_t j = 0; j < k; j++)
        if (!isBlank(blk + j * kLogEntryBytes)) {
          last = i + j;
          used = true;
        }
      i += k;
    }
    curValid_ = true;
    curSeq_ = maxSeq;
    nextSeq_ = maxSeq + 1;
    pos_ = used ? last + 1 : 0;
    head_ = maxSeq * kEntriesPerSector + pos_;
    oldest_ = minSeq * kEntriesPerSector;
    return true;
  }

  bool ready() const { return io_ != nullptr && n_ >= 2; }
  uint32_t oldest() const { return oldest_; }
  uint32_t head() const { return head_; }  // index of the next record
  uint32_t sectors() const { return n_; }
  uint32_t capacity() const { return n_ * kEntriesPerSector; }
  // True once if an append opened (erased) a new sector since the last call.
  bool takeOpened() {
    const bool o = opened_;
    opened_ = false;
    return o;
  }

  // False if the flash refused; the record is then lost, the position still advances past a dirty entry.
  bool append(const uint8_t rec[8]) {
    if (!ready()) return false;
    if (!curValid_ || pos_ >= kEntriesPerSector) {
      if (!openNext()) return false;
      opened_ = true;
    }
    uint8_t e[kLogEntryBytes];
    memcpy(e, rec, 8);
    const uint16_t c = crc16(rec, 8);
    e[8] = (uint8_t)c;
    e[9] = (uint8_t)(c >> 8);
    const uint32_t off = (curSeq_ % n_) * kSectorBytes + kLogHeaderBytes + pos_ * kLogEntryBytes;
    pos_++;
    head_++;
    return io_->write(off, e, kLogEntryBytes);
  }

  // False: out of range, never written (torn), or failed its CRC.
  bool read(uint32_t idx, uint8_t out[8]) const {
    if (!ready() || idx < oldest_ || idx >= head_) return false;
    const uint32_t seq = idx / kEntriesPerSector;
    uint8_t e[kLogEntryBytes];
    if (!io_->read((seq % n_) * kSectorBytes + kLogHeaderBytes + (idx % kEntriesPerSector) * kLogEntryBytes, e,
                   kLogEntryBytes))
      return false;
    if (isBlank(e)) return false;
    if (crc16(e, 8) != (uint16_t)(e[8] | (e[9] << 8))) return false;
    memcpy(out, e, 8);
    return true;
  }

 private:
  static bool isBlank(const uint8_t* e) {
    for (uint32_t i = 0; i < kLogEntryBytes; i++)
      if (e[i] != 0xFF) return false;
    return true;
  }
  bool readHeader(uint32_t s, uint32_t& seq) const {
    uint8_t h[kLogHeaderBytes];
    if (!io_->read(s * kSectorBytes, h, sizeof h)) return false;
    const uint32_t magic = (uint32_t)h[0] | ((uint32_t)h[1] << 8) | ((uint32_t)h[2] << 16) | ((uint32_t)h[3] << 24);
    if (magic != magic_) return false;
    if (crc16(h, 8) != (uint16_t)(h[8] | (h[9] << 8))) return false;
    seq = (uint32_t)h[4] | ((uint32_t)h[5] << 8) | ((uint32_t)h[6] << 16) | ((uint32_t)h[7] << 24);
    return true;
  }
  bool openNext() {
    const uint32_t s = nextSeq_ % n_;
    if (!io_->eraseSector(s)) return false;
    uint8_t h[kLogHeaderBytes];
    memset(h, 0xFF, sizeof h);
    for (int i = 0; i < 4; i++) {
      h[i] = (uint8_t)(magic_ >> (8 * i));
      h[4 + i] = (uint8_t)(nextSeq_ >> (8 * i));
    }
    const uint16_t c = crc16(h, 8);
    h[8] = (uint8_t)c;
    h[9] = (uint8_t)(c >> 8);
    if (!io_->write(s * kSectorBytes, h, sizeof h)) return false;
    curSeq_ = nextSeq_++;
    curValid_ = true;
    pos_ = 0;
    head_ = curSeq_ * kEntriesPerSector;
    if (curSeq_ >= n_) oldest_ = (curSeq_ - n_ + 1) * kEntriesPerSector;
    return true;
  }

  NorIo* io_ = nullptr;
  uint32_t magic_ = kLogMagic;
  uint32_t n_ = 0;
  bool curValid_ = false;
  uint32_t curSeq_ = 0, nextSeq_ = 0, pos_ = kEntriesPerSector;
  uint32_t head_ = 0, oldest_ = 0;
  bool opened_ = false;
};

}  // namespace hist
}  // namespace wh
