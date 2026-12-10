#include "oled_home.h"

#include <string.h>

// Fonts: 7x13B_tr (state, labels), 6x12_tr (sentences, help; 21 characters per line, see wh::kOledCols),
// logisoso32_tn / 24_tn (numbers), logisoso16_tr (short words in large type).
namespace {
constexpr int kW = 128;
constexpr int kH = 64;
constexpr int kValueBase = 47;  // baseline of the big number
constexpr int kSubY = 51;       // top of the sentence line

int centerX(int w) { return (kW - w) / 2 > 0 ? (kW - w) / 2 : 0; }

bool isNumber(const char* s) {
  for (; *s; s++)
    if (!((*s >= '0' && *s <= '9') || *s == '-' || *s == ',' || *s == '.')) return false;
  return true;
}

// ---- 8x8 icons, drawn with primitives (x, y = top left) ----
void iconRadio(U8G2& d, int x, int y, uint8_t bars) {  // signal bars: `bars` filled, the rest as a base dot
  for (int i = 0; i < 4; i++) {
    const int h = i * 2 + 2;
    if (i < bars) d.drawBox(x + i * 2, y + 8 - h, 1, h);
    else d.drawPixel(x + i * 2, y + 7);
  }
}
void iconWifi(U8G2& d, int x, int y, uint8_t arcs) {  // dot plus 1..3 arcs (radius 2, 4, 6)
  const int cx = x + 4, cy = y + 7;
  d.drawPixel(cx, cy);
  for (int i = 1; i <= 3; i++)
    if (arcs >= i) d.drawCircle(cx, cy, i * 2, U8G2_DRAW_UPPER_RIGHT | U8G2_DRAW_UPPER_LEFT);
}
void iconBle(U8G2& d, int x, int y) {
  d.drawVLine(x + 4, y, 8);
  d.drawLine(x + 4, y, x + 6, y + 2);
  d.drawLine(x + 6, y + 2, x + 2, y + 5);
  d.drawLine(x + 2, y + 2, x + 6, y + 5);
  d.drawLine(x + 6, y + 5, x + 4, y + 7);
}
void iconWarn(U8G2& d, int x, int y) {
  d.drawTriangle(x + 4, y, x, y + 7, x + 8, y + 7);
  d.setDrawColor(0);
  d.drawVLine(x + 4, y + 3, 2);
  d.drawPixel(x + 4, y + 6);
  d.setDrawColor(1);
}

// Draws the icons right aligned in the top row; returns the x of the left-most icon.
int drawIcons(U8G2& d, uint8_t icons, uint8_t radioBars, uint8_t wifiArcs) {
  int x = kW - 9;
  if (icons & wh::kIconWarn) { iconWarn(d, x, 2); x -= 12; }
  if (icons & wh::kIconBle) { iconBle(d, x, 2); x -= 12; }
  if (icons & wh::kIconWifi) { iconWifi(d, x, 2, wifiArcs); x -= 12; }
  if (icons & wh::kIconRadio) { iconRadio(d, x, 2, radioBars); x -= 12; }
  return x + 12;
}

// Centered 6x12 text, one line or two separated by '\n' (12 px apart). Font position top.
void drawLines(U8G2& d, const char* s, int y) {
  d.setFont(u8g2_font_6x12_tr);
  char line[48];
  while (*s) {
    size_t n = 0;
    while (s[n] && s[n] != '\n' && n + 1 < sizeof(line)) n++;
    memcpy(line, s, n);
    line[n] = 0;
    d.drawStr(centerX(d.getStrWidth(line)), y, line);
    y += 12;
    s += n;
    if (*s == '\n') s++;
  }
}

// One tile of the two-tile home screen: small label on top, whole degrees large, the decimal small at the
// baseline to their right and the unit above the decimal.
void drawTile(U8G2& d, int x0, const char* label, const char* value, const char* dec) {
  constexpr int kTileW = kW / 2;
  d.setFontPosTop();
  d.setFont(u8g2_font_6x12_tr);
  d.drawStr(x0 + (kTileW - d.getStrWidth(label)) / 2, 11, label);  // glyphs 11..20, digits start at 23
  d.setFontPosBaseline();
  d.setFont(u8g2_font_7x13B_tr);
  const int decW = d.getStrWidth(dec);  // 7 px per glyph: ",3" = 14 px
  d.setFont(u8g2_font_logisoso24_tn);   // 15 px per digit and minus: "-12" = 45 px, plus 2 + 14 = 61 px of 62
  if (d.getStrWidth(value) + 2 + decW > kTileW - 2) d.setFont(u8g2_font_logisoso20_tn);
  const int w = d.getStrWidth(value);
  const int x = x0 + (kTileW - (w + 2 + decW)) / 2;
  d.drawStr(x, kValueBase, value);
  d.setFont(u8g2_font_7x13B_tr);
  d.drawStr(x + w + 2, kValueBase, dec);
  d.drawStr(x + w + 2, kValueBase - 17, "C");
}
}  // namespace

void OledHome::drawHome(const wh::HomeInput& in) {
  if (!u8g2_) return;
  U8G2& d = *u8g2_;
  const wh::HomeText t = wh::formatHome(in);

  d.clearBuffer();
  d.setFontMode(1);
  d.setFontPosTop();
  if (t.alert) {
    d.setDrawColor(1);
    d.drawBox(0, 0, kW, kH);
    d.setDrawColor(0);
    d.setFont(u8g2_font_7x13B_tr);
    d.drawStr(2, 0, t.status);
    iconWarn(d, kW - 10, 2);  // black on white: the triangle is drawn white, so draw it as a frame
    d.setFontPosBaseline();
    d.setFont(u8g2_font_logisoso16_tr);
    if (d.getStrWidth(t.errTitle) > kW) d.setFont(u8g2_font_7x13B_tr);
    d.drawStr(centerX(d.getStrWidth(t.errTitle)), 34, t.errTitle);  // 16 px tall: 18..34, below the status row
    d.setFontPosTop();
    drawLines(d, t.errHint, strchr(t.errHint, '\n') ? 39 : 46);  // two lines: 39..51 and 51..63
    d.setDrawColor(1);
    d.sendBuffer();
    return;
  }

  d.setDrawColor(1);
  const int iconsX = drawIcons(d, t.icons, t.radioBars, t.wifiArcs);
  d.setFont(u8g2_font_7x13B_tr);
  if (d.getStrWidth(t.status) > iconsX - 2) d.setFont(u8g2_font_6x12_tr);
  d.drawStr(0, 0, t.status);

  if (t.tiles) {  // interior left, outside right, 64 px each
    drawTile(d, 0, t.tileLabel[0], t.tileValue[0], t.tileDec[0]);
    drawTile(d, kW / 2, t.tileLabel[1], t.tileValue[1], t.tileDec[1]);
  } else {  // Big value, unit and side text.
    d.setFontPosBaseline();
    d.setFont(u8g2_font_7x13B_tr);
    const int unitW = t.unit[0] ? d.getStrWidth(t.unit) + 2 : 0;
    d.setFont(u8g2_font_logisoso32_tn);
    int w = d.getStrWidth(t.value);
    const bool hasSide = t.side1[0];
    const int sideW = hasSide ? 44 : 0;
    if (w + unitW + sideW > kW) {
      d.setFont(u8g2_font_logisoso24_tn);
      w = d.getStrWidth(t.value);
    }
    const int x = hasSide ? 2 : centerX(w + unitW);
    d.drawStr(x, kValueBase, t.value);
    if (t.unit[0]) {
      d.setFont(u8g2_font_7x13B_tr);
      d.drawStr(x + w + 2, kValueBase - 17, t.unit);
    }
    if (hasSide) {
      d.setFont(u8g2_font_6x12_tr);
      d.drawStr(kW - d.getStrWidth(t.side1) - 1, kValueBase - 22, t.side1);
    }
  }

  d.setFontPosTop();
  if (t.sub[0]) drawLines(d, t.sub, kSubY);
  d.sendBuffer();
}

void OledHome::drawPage(const wh::PageText& t, uint8_t dots, uint8_t cur) {
  if (!u8g2_) return;
  U8G2& d = *u8g2_;
  d.clearBuffer();
  d.setFontMode(1);
  d.setDrawColor(1);
  d.setFontPosTop();
  d.setFont(u8g2_font_7x13B_tr);
  d.drawStr(0, 0, t.title);

  d.setFontPosBaseline();
  d.setFont(u8g2_font_7x13B_tr);
  const int unitW = t.unit[0] ? d.getStrWidth(t.unit) + 3 : 0;
  const bool number = isNumber(t.value);
  d.setFont(number ? u8g2_font_logisoso32_tn : u8g2_font_logisoso16_tr);
  int w = d.getStrWidth(t.value);
  if (w + unitW > kW && number) {
    d.setFont(u8g2_font_logisoso24_tn);
    w = d.getStrWidth(t.value);
  }
  const int x = centerX(w + unitW);
  d.drawStr(x, number ? kValueBase : kValueBase - 8, t.value);
  if (t.unit[0]) {
    d.setFont(u8g2_font_7x13B_tr);
    d.drawStr(x + w + 3, number ? kValueBase : kValueBase - 8, t.unit);
  }

  d.setFontPosTop();
  if (t.sub[0]) drawLines(d, t.sub, kSubY);
  if (dots > 1) {
    const int pitch = 8;
    const int x0 = kW - 3 - (dots - 1) * pitch;
    for (uint8_t i = 0; i < dots; i++) {
      if (i == cur) d.drawDisc(x0 + i * pitch, 6, 2);
      else d.drawCircle(x0 + i * pitch, 6, 1);
    }
  }
  d.sendBuffer();
}

void OledHome::drawMenu(const char* const* labels, uint8_t count, uint8_t selected, float holdProgress) {
  if (!u8g2_) return;
  U8G2& d = *u8g2_;
  d.clearBuffer();
  d.setFontMode(1);
  d.setFontPosTop();
  d.setFont(u8g2_font_7x13B_tr);
  const uint8_t start = wh::menuWindowStart(count, selected);
  for (uint8_t r = 0; r < wh::kMenuRows; r++) {
    const uint8_t idx = start + r;
    if (idx >= count) break;
    const int y = r * 16;
    const bool sel = idx == selected;
    d.setDrawColor(1);
    if (sel) {
      d.drawBox(0, y, kW - 6, 15);
      d.setDrawColor(0);
    }
    d.drawStr(4, y + 1, labels[idx]);
  }
  // Scroll marker on the right edge.
  if (count > wh::kMenuRows) {
    d.setDrawColor(1);
    const int trackH = wh::kMenuRows * 16 - 1;
    const int barH = trackH * wh::kMenuRows / count;
    const int barY = (trackH - barH) * start / (count - wh::kMenuRows);
    d.drawVLine(kW - 3, 0, trackH);
    d.drawBox(kW - 4, barY, 3, barH);
  }
  d.setDrawColor(1);
  if (holdProgress > 0.0f) {
    d.drawFrame(0, 52, kW, 12);
    const int fill = (int)(holdProgress * (kW - 4));
    if (fill > 0) d.drawBox(2, 54, fill, 8);
  } else {
    d.setFont(u8g2_font_6x12_tr);
    d.drawStr(0, 52, wh::menuHelp());
  }
  d.sendBuffer();
}

void OledHome::drawSetupCode(const char* code, uint32_t remainingMs) {
  if (!u8g2_) return;
  U8G2& d = *u8g2_;
  d.clearBuffer();
  d.setFontMode(1);
  d.setDrawColor(1);
  d.setFontPosTop();
  d.setFont(u8g2_font_7x13B_tr);
  const char* head = UI_TXT("Einrichten, Code:", "Setup, code:");
  d.drawStr(centerX(d.getStrWidth(head)), 4, head);
  d.setFont(u8g2_font_logisoso16_tr);
  d.drawStr(centerX(d.getStrWidth(code)), 24, code);
  char sub[24];
  snprintf(sub, sizeof sub, UI_TXT("noch %u s", "%u s left"), (unsigned)((remainingMs + 999) / 1000));
  d.setFont(u8g2_font_6x12_tr);
  d.drawStr(centerX(d.getStrWidth(sub)), 52, sub);
  d.sendBuffer();
}

void OledHome::drawOverlay(const wh::OledOverlay& o) {
  if (!u8g2_) return;
  U8G2& d = *u8g2_;
  d.clearBuffer();
  d.setFontMode(1);
  d.setDrawColor(1);
  const bool ok = o.kind == wh::OverlayKind::Ok;
  const bool fail = o.kind == wh::OverlayKind::Fail;
  if (fail) {  // inverted: the failure stands out
    d.drawBox(0, 0, kW, kH);
    d.setDrawColor(0);
  }
  if (ok) {  // check mark
    d.drawLine(52, 10, 59, 17);
    d.drawLine(53, 10, 60, 17);
    d.drawLine(59, 17, 74, 2);
    d.drawLine(60, 17, 75, 2);
  } else if (fail) {  // cross
    d.drawLine(55, 3, 71, 17);
    d.drawLine(56, 3, 72, 17);
    d.drawLine(71, 3, 55, 17);
    d.drawLine(72, 3, 56, 17);
  }
  d.setFontPosBaseline();
  d.setFont(u8g2_font_logisoso16_tr);
  if (d.getStrWidth(o.title) > kW) d.setFont(u8g2_font_7x13B_tr);
  d.drawStr(centerX(d.getStrWidth(o.title)), o.kind == wh::OverlayKind::Busy ? 34 : 42, o.title);
  d.setFontPosTop();
  if (o.sub[0]) drawLines(d, o.sub, 50);
  d.setDrawColor(1);
  d.sendBuffer();
}
