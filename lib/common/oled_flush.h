#pragma once
// Sends only the changed tile rows of the u8g2 frame buffer (lib/webasto_core/oled_diff.h). The panel keeps its RAM
// while it is off, so an unchanged frame costs no I2C transfer. One display per board: the copy of the last frame is
// global. Only the task that owns the OLED may call these.
#include <U8g2lib.h>

namespace oled {

// Replaces U8G2::sendBuffer(). Returns true when something was sent.
bool flush(U8G2& d);
// Forget the last frame: the next flush sends the whole buffer.
void invalidate();

}  // namespace oled
