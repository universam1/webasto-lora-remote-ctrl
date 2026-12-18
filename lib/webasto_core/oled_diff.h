#pragma once
// Frame diff for the OLED: the caller keeps a copy of the last frame sent and sends only the tile rows (8 pixel rows,
// one SSD1306 page each) that changed. The panel keeps its RAM, so an unchanged frame needs no I2C transfer at all.
// Pure logic, no u8g2.
#include <stdint.h>
#include <string.h>

namespace wh {

// Compares `frame` with `shadow` row by row (rows of rowBytes bytes). Returns false when nothing changed. Otherwise sets
// first and last to the first and last changed row and copies the changed rows into `shadow`.
inline bool frameChangedRows(const uint8_t* frame, uint8_t* shadow, uint8_t rows, uint16_t rowBytes, uint8_t& first,
                             uint8_t& last) {
  bool any = false;
  for (uint8_t r = 0; r < rows; ++r) {
    const uint8_t* src = frame + (uint32_t)r * rowBytes;
    uint8_t* dst = shadow + (uint32_t)r * rowBytes;
    if (memcmp(src, dst, rowBytes) == 0) continue;
    memcpy(dst, src, rowBytes);
    if (!any) first = r;
    last = r;
    any = true;
  }
  return any;
}

}  // namespace wh
