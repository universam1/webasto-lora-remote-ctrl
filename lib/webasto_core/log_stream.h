#pragma once
// Log lines for the BLE log characteristic and the allow-listed console commands. Pure logic, no locking:
// the caller serialises push() and popChunk() (a critical section on the device).
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

namespace wh {
namespace logstream {

constexpr size_t kMaxLine = 160;  // longer lines are cut

// Tags that may leave the device. Anything else (secrets, provisioning, update URLs) is never queued.
inline bool tagAllowed(const char* line, size_t n) {
  static const char* const kTags[] = {"[can]", "[climate]", "[ctrl]", "[power]", "[heater]", "[status]",
                                      "[ble]", "[lora]",    "[diag]", "[trip]",  "[hist]",   "[log]"};
  for (const char* t : kTags) {
    const size_t tl = strlen(t);
    if (n >= tl && memcmp(line, t, tl) == 0) return true;
  }
  return false;
}

// Byte ring of lines, each stored as [len u8][bytes]. A full ring drops the new line and counts it.
template <size_t N>
class Ring {
 public:
  bool push(const char* line, size_t n) {
    while (n > 0 && (line[n - 1] == '\n' || line[n - 1] == '\r')) --n;
    if (n == 0) return true;
    if (n > kMaxLine) n = kMaxLine;
    if (N - used_ < n + 1) {
      ++dropped_;
      return false;
    }
    put((uint8_t)n);
    for (size_t i = 0; i < n; ++i) put((uint8_t)line[i]);
    return true;
  }

  // Writes whole lines, each ended by '\n', into out (at most max bytes). A line longer than max is split.
  // A pending drop count goes out first as "[log] dropped N". Returns the byte count, 0 when empty.
  size_t popChunk(uint8_t* out, size_t max) {
    if (max < 2) return 0;
    size_t w = 0;
    if (dropped_ > 0) {
      char m[32];
      const int l = snprintf(m, sizeof m, "[log] dropped %u\n", (unsigned)dropped_);
      if (l > 0 && (size_t)l <= max) {
        memcpy(out, m, (size_t)l);
        w = (size_t)l;
        dropped_ = 0;
      }
    }
    while (used_ > 0) {
      const size_t len = buf_[tail_];
      const size_t remaining = len - partial_;
      const size_t room = max - w;
      const size_t from = (tail_ + 1 + partial_) % N;
      if (remaining + 1 <= room) {
        for (size_t i = 0; i < remaining; ++i) out[w++] = buf_[(from + i) % N];
        out[w++] = '\n';
        take(len + 1);
        partial_ = 0;
        continue;
      }
      if (w > 0) break;  // the line goes into the next chunk
      for (size_t i = 0; i < room; ++i) out[w++] = buf_[(from + i) % N];  // longer than a chunk: split
      partial_ += room;
      break;
    }
    return w;
  }

  size_t used() const { return used_; }
  uint32_t dropped() const { return dropped_; }
  void clear() {
    head_ = tail_ = used_ = 0;
    dropped_ = 0;
  }

 private:
  void put(uint8_t b) {
    buf_[head_] = b;
    head_ = (head_ + 1) % N;
    ++used_;
  }
  uint8_t take1() {
    const uint8_t b = buf_[tail_];
    tail_ = (tail_ + 1) % N;
    --used_;
    return b;
  }
  void take(size_t n) {
    while (n--) take1();
  }
  uint8_t buf_[N];
  size_t head_ = 0, tail_ = 0, used_ = 0;
  size_t partial_ = 0;
  uint32_t dropped_ = 0;
};

constexpr size_t kConsoleMax = 32;  // longest accepted command line, with the terminating 0

// Checks a console line from BLE against the serial commands and writes it normalised (trimmed, lower case, single
// spaces, 0 terminated) into out. Same commands as the serial console, except "sleep": a connected phone keeps the
// receiver awake, so it would do nothing.
//   status | can | can wake | update | txpower <min|std|power|auto|2..20>
inline bool parseConsole(const uint8_t* d, size_t n, char* out, size_t outMax) {
  if (outMax < kConsoleMax) return false;
  size_t w = 0;
  bool space = false;
  for (size_t i = 0; i < n; ++i) {
    char c = (char)d[i];
    if (c >= 'A' && c <= 'Z') c = (char)(c + 32);
    if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
      space = w > 0;
      continue;
    }
    if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) return false;
    if (space) {
      if (w + 1 >= kConsoleMax) return false;
      out[w++] = ' ';
      space = false;
    }
    if (w + 1 >= kConsoleMax) return false;
    out[w++] = c;
  }
  out[w] = 0;
  if (strcmp(out, "status") == 0 || strcmp(out, "can") == 0 || strcmp(out, "can wake") == 0 ||
      strcmp(out, "update") == 0)
    return true;
  if (strncmp(out, "txpower ", 8) == 0) {
    const char* a = out + 8;
    if (strchr(a, ' ') != nullptr || *a == 0) return false;
    if (strcmp(a, "min") == 0 || strcmp(a, "std") == 0 || strcmp(a, "power") == 0 || strcmp(a, "auto") == 0) return true;
    for (const char* q = a; *q; ++q)
      if (*q < '0' || *q > '9') return false;
    return true;
  }
  return false;
}

}  // namespace logstream
}  // namespace wh
