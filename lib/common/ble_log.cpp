#include "ble_log.h"

#include <Arduino.h>
#include <stdarg.h>

#include <atomic>

#include "log_stream.h"

namespace blelog {
namespace {
constexpr size_t kRingBytes = 4096;
wh::logstream::Ring<kRingBytes> g_ring;
portMUX_TYPE g_mux = portMUX_INITIALIZER_UNLOCKED;
std::atomic<bool> g_on{false};

void emit(const char* line, size_t n) {
  Serial.write((const uint8_t*)line, n);
  if (!g_on.load(std::memory_order_relaxed) || !wh::logstream::tagAllowed(line, n)) return;
  portENTER_CRITICAL(&g_mux);
  g_ring.push(line, n);
  portEXIT_CRITICAL(&g_mux);
}
}  // namespace

void logf(const char* fmt, ...) {
  char b[224];
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(b, sizeof b, fmt, ap);
  va_end(ap);
  if (n < 0) return;
  if ((size_t)n >= sizeof b) n = sizeof b - 1;
  emit(b, (size_t)n);
}

void logln(const char* line) {
  char b[224];
  int n = snprintf(b, sizeof b, "%s\n", line);
  if (n < 0) return;
  if ((size_t)n >= sizeof b) n = sizeof b - 1;
  emit(b, (size_t)n);
}

void setEnabled(bool on) {
  if (g_on.exchange(on) == on) return;
  if (!on) {
    portENTER_CRITICAL(&g_mux);
    g_ring.clear();
    portEXIT_CRITICAL(&g_mux);
  }
}

size_t popChunk(uint8_t* out, size_t max) {
  portENTER_CRITICAL(&g_mux);
  const size_t n = g_ring.popChunk(out, max);
  portEXIT_CRITICAL(&g_mux);
  return n;
}

}  // namespace blelog
