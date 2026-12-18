#pragma once

#include <Arduino.h>
#include <U8g2lib.h>

class OledUi {
 public:
  OledUi();

  void begin();

  void setPowerSave(bool enable);
  // Panel contrast 0..255 (command 0x81). The panel current rises about linearly with it.
  void setContrast(uint8_t value);
  // Pre-charge period (0xD9) and VCOMH deselect level (0xDB). u8g2 starts with 0xF1 and 0x40, the SSD1306 reset
  // values are 0x22 and 0x20: less panel current, a little less brightness.
  void setTiming(uint8_t precharge, uint8_t vcomh);
  // Display clock (0xD5): A[3:0] divide ratio minus 1, A[7:4] oscillator. Frame rate = Fosc / (D x K x 64) with
  // K = 50 + both pre-charge phases; u8g2 sets 0x80 (D = 1).
  void setClock(uint8_t value);

  void setLine(uint8_t idx, const String& text);
  void render();
  // Raw display access for OledHome. Only the task that owns the OLED may use it.
  U8G2& display() { return u8g2; }
  void setInverted(bool inverted);
  void drawProgressBar(uint8_t y, uint8_t width, float progress);  // progress 0.0-1.0

 private:
  U8G2_SSD1306_128X64_NONAME_F_HW_I2C u8g2;
  String lines[6];
  bool isInverted = false;
  uint8_t progressBarY = 0;
  uint8_t progressBarWidth = 0;
  float progressBarValue = 0.0f;
};
