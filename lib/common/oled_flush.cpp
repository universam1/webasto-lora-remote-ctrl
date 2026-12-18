#include "oled_flush.h"

#include <string.h>

#include "../webasto_core/oled_diff.h"

namespace oled {
namespace {
constexpr uint16_t kMaxBuf = 128 * 64 / 8;
uint8_t g_shadow[kMaxBuf];
bool g_valid = false;
}  // namespace

bool flush(U8G2& d) {
  const uint8_t tw = d.getBufferTileWidth(), th = d.getBufferTileHeight();
  const uint16_t rowBytes = (uint16_t)tw * 8;
  if ((uint32_t)rowBytes * th > kMaxBuf) {  // other display size: no diff
    d.sendBuffer();
    return true;
  }
  const uint8_t* buf = d.getBufferPtr();
  if (!g_valid) {
    memcpy(g_shadow, buf, (size_t)rowBytes * th);
    g_valid = true;
    d.sendBuffer();
    return true;
  }
  uint8_t first = 0, last = 0;
  if (!wh::frameChangedRows(buf, g_shadow, th, rowBytes, first, last)) return false;
  d.updateDisplayArea(0, first, tw, (uint8_t)(last - first + 1));
  return true;
}

void invalidate() { g_valid = false; }

}  // namespace oled
