#pragma once
// Drawing of the OLED home screen, extra pages, menu list and feedback overlay (128x64, U8g2).
// All text and page decisions come from oled_home_logic.h. The caller owns the display and calls
// these from the one task that touches I2C. Each call clears, draws and sends the buffer.
#include <Arduino.h>
#include <U8g2lib.h>

#include "oled_home_logic.h"

class OledHome {
 public:
  void begin(U8G2& display) { u8g2_ = &display; }

  // Home screen (state, big value, one sentence, icons) or the full-screen error alert.
  void drawHome(const wh::HomeInput& in);
  // Extra page with one big value, or two side by side (PageText::tiles). dots: number of pages, cur: index of this one.
  void drawPage(const wh::PageText& t, uint8_t dots, uint8_t cur);
  // Menu list: three rows, the selected one inverted, help line or hold progress at the bottom.
  void drawMenu(const char* const* labels, uint8_t count, uint8_t selected, float holdProgress);
  // Large feedback over a blank screen.
  void drawOverlay(const wh::OledOverlay& o);
  // Provisioning window: the code in large type, seconds left at the bottom.
  void drawSetupCode(const char* code, uint32_t remainingMs);

 private:
  U8G2* u8g2_ = nullptr;
  bool tileSmall_ = false;  // home tiles in the smaller size (see tilePairIdx in oled_home.cpp)
  bool pageSmall_ = false;  // the same for the two-value extra pages
};
