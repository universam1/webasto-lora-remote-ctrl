#pragma once
// Receiver log lines: always to Serial, and while a BLE client has the log characteristic subscribed also into a
// ring that bleTask drains (lib/webasto_core/log_stream.h). Callable from any task, never blocks.
#include <stddef.h>
#include <stdint.h>

namespace blelog {

void logf(const char* fmt, ...) __attribute__((format(printf, 1, 2)));
void logln(const char* line);

// bleTask: true while a client is subscribed. Off clears the ring, so nothing is kept in Sleep.
void setEnabled(bool on);
// bleTask: next chunk of whole lines for one notification, 0 when empty.
size_t popChunk(uint8_t* out, size_t max);

}  // namespace blelog
