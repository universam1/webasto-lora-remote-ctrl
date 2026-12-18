#include "oled_ui.h"

#include <Wire.h>

#include "oled_flush.h"
#include "project_config.h"

// Charge pump setting for "on": 0x14 is the SSD1306 value (7.5 V). A SSD1315 panel may take 0x15 for 6.0 V; the
// display gets darker then, build with -D OLED_CHARGE_PUMP_ON=0x15 to try (docs/power.md, "OLED rule").
#ifndef OLED_CHARGE_PUMP_ON
#define OLED_CHARGE_PUMP_ON 0x14
#endif

OledUi::OledUi() : u8g2(U8G2_R0, /* reset */ OLED_RST) {}

void OledUi::begin() {
  Wire.begin(OLED_SDA, OLED_SCL);
  u8g2.begin();
  if (OLED_CHARGE_PUMP_ON != 0x14) u8g2.sendF("ca", 0x8d, OLED_CHARGE_PUMP_ON);  // u8g2 init sent 0x14
  u8g2.setFont(u8g2_font_6x12_tr);
  u8g2.setFontPosTop();
}

// u8g2 only sends 0xAE/0xAF; the SSD1306 charge pump (enabled with 0x8D 0x14 at init) keeps running
// while the display is off. Power-down per the SSD1306 application note: display off, then charge
// pump off; on wake the pump goes on before the display. Saves up to about 1-2 mA in Sleep
// (docs/power.md, Current measurement).
void OledUi::setPowerSave(bool enable) {
  if (enable) {
    u8g2.setPowerSave(1);
    u8g2.sendF("ca", 0x8d, 0x10);
  } else {
    u8g2.sendF("ca", 0x8d, OLED_CHARGE_PUMP_ON);
    u8g2.setPowerSave(0);
    oled::invalidate();  // the RAM survives display off; one full frame after the wake costs little
  }
}

void OledUi::setContrast(uint8_t value) { u8g2.setContrast(value); }

void OledUi::setTiming(uint8_t precharge, uint8_t vcomh) {
  u8g2.sendF("ca", 0xd9, precharge);
  u8g2.sendF("ca", 0xdb, vcomh);
}

void OledUi::setClock(uint8_t value) { u8g2.sendF("ca", 0xd5, value); }

void OledUi::setLine(uint8_t idx, const String& text) {
  if (idx >= 6) return;
  lines[idx] = text;
}

void OledUi::render() {
  u8g2.clearBuffer();
  
  if (isInverted) {
    // Draw inverted: fill screen with white, draw text in black
    u8g2.setDrawColor(1);
    u8g2.drawBox(0, 0, 128, 64);
    u8g2.setDrawColor(0);
  } else {
    u8g2.setDrawColor(1);
  }
  
  for (uint8_t i = 0; i < 6; i++) {
    if (lines[i].length() == 0) continue;
    u8g2.drawStr(0, i * 11, lines[i].c_str());
  }
  
  // Draw progress bar if set
  if (progressBarValue > 0.0f && progressBarWidth > 0) {
    uint8_t fillWidth = static_cast<uint8_t>(progressBarValue * progressBarWidth);
    // Draw outline
    u8g2.drawFrame(128 - progressBarWidth - 2, progressBarY, progressBarWidth + 2, 10);
    // Draw fill
    if (fillWidth > 0) {
      u8g2.drawBox(128 - progressBarWidth - 1, progressBarY + 1, fillWidth, 8);
    }
  }
  
  u8g2.setDrawColor(1);  // Reset to normal
  oled::flush(u8g2);
}

void OledUi::setInverted(bool inverted) {
  isInverted = inverted;
}

void OledUi::drawProgressBar(uint8_t y, uint8_t width, float progress) {
  progressBarY = y;
  progressBarWidth = width;
  progressBarValue = progress;
}
