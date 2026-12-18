#include "oled_home.h"

#include "oled_flush.h"

#include <stdlib.h>
#include <string.h>

// Fonts: 7x13B_tr (state, labels), 6x12_tr (help; 21 characters per line, see wh::kOledCols),
// logisoso38 / 32 / 24 / 22 / 20 / 16_tn (numbers), logisoso16_tr (short words in large type).
namespace {
constexpr int kW = 128;
constexpr int kH = 64;
constexpr int kValueBase = 47;  // baseline of the big number on the extra pages (sentence line below)
constexpr int kSubY = 51;       // top of the sentence line on the extra pages
// Width of the status text before it drops from 7x13B to 6x12: what remains beside four icons (48 px, x = 83..127).
// It depends on the text only, so the size does not change when an icon appears or goes.
constexpr int kStatusMaxW = 81;
constexpr int kHomeBase = 62;   // baseline of the big numbers on the home screen, which has no sentence line

int centerX(int w) { return (kW - w) / 2 > 0 ? (kW - w) / 2 : 0; }

bool isNumber(const char* s) {
  for (; *s; s++)
    if (!((*s >= '0' && *s <= '9') || *s == '-' || *s == ',' || *s == '.' || *s == ':')) return false;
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

// Font pairs of the two-tile home screen (whole degrees, decimal), large to small. The size must not depend on the
// digits shown (the glyph widths differ: "19" is 45 px, "21" 37 px at size 32). Size 30 holds every value from -9 to
// 99 with a 16 px decimal (42 + 2 + 17 = 61 of 62 px); "-10" and below (59 px at size 30) takes the second pair.
struct TilePair {
  const uint8_t* main;
  const uint8_t* dec;
  int digitH;
};
const TilePair kTilePairs[] = {
    {u8g2_font_logisoso30_tn, u8g2_font_logisoso16_tn, 30},
    {u8g2_font_logisoso22_tn, u8g2_font_7x13B_tr, 22},  // "-39": 45 + 2 + 14 = 61
};
constexpr int kTilePairCount = sizeof(kTilePairs) / sizeof(kTilePairs[0]);
constexpr int kTileW = kW / 2;

// Safety net: first pair in which value, decimal and unit fit a tile of tileW px. For -39 to 99 this is the sign
// rule's pair.
int tilePairFor(U8G2& d, const char* value, const char* dec, const char* unit, int tileW) {
  d.setFont(u8g2_font_7x13B_tr);
  const int unitW = d.getStrWidth(unit);
  int i = 0;
  for (; i < kTilePairCount - 1; i++) {
    d.setFont(kTilePairs[i].dec);
    const int decW = d.getStrWidth(dec);
    d.setFont(kTilePairs[i].main);
    if (d.getStrWidth(value) + 2 + (decW > unitW ? decW : unitW) <= tileW - 2) break;
  }
  return i;
}

// Pair of two tiles, home screen and extra pages alike: the large one, and the small one from a whole value of -10 or
// less or 100 or more until both are back above -8 and below 98, so a value at a boundary does not make the numbers
// jump between two sizes. The rule applies to temperature tiles; the other extra pages format their values to fit
// their tiles (kW, l, V, the Solar page with a wider PV tile). The fit check only catches what the rule does not cover.
int tilePairIdx(U8G2& d, const char* const v[2], const char* const dec[2], const char* const unit[2], const int w[2],
                bool& small) {
  const char* v0 = v[0];
  const char* v1 = v[1];
  if (strcmp(unit[0], "C") == 0 && strcmp(unit[1], "C") == 0) {  // the rule is for temperatures
    const int a = atoi(v0), b = atoi(v1);
    const int lo = a < b ? a : b, hi = a > b ? a : b;
    if (lo <= -10 || hi >= 100) small = true;
    else if (lo > -8 && hi < 98) small = false;
  } else {
    small = false;  // kW, l, V, W and A are formatted to fit their tiles
  }
  int idx = small ? 1 : 0;
  const int fa = tilePairFor(d, v0, dec[0], unit[0], w[0]), fb = tilePairFor(d, v1, dec[1], unit[1], w[1]);
  if (fa > idx) idx = fa;
  if (fb > idx) idx = fb;
  return idx;
}

// One tile: small label on top, the value large, the small part at the baseline to its right and the unit above
// the small part.
void drawTile(U8G2& d, int x0, int tileW, const char* label, const char* value, const char* dec, const char* unit,
              const TilePair& p) {
  d.setFontPosTop();
  d.setFont(u8g2_font_6x12_tr);
  d.drawStr(x0 + (tileW - d.getStrWidth(label)) / 2, 16, label);  // glyphs 16..27
  d.setFontPosBaseline();
  d.setFont(u8g2_font_7x13B_tr);
  const int unitW = d.getStrWidth(unit);
  d.setFont(p.dec);
  const int decW = d.getStrWidth(dec);
  d.setFont(p.main);
  const int w = d.getStrWidth(value);
  const int x = x0 + (tileW - (w + 2 + (decW > unitW ? decW : unitW))) / 2;
  d.drawStr(x, kHomeBase, value);
  d.setFont(p.dec);
  d.drawStr(x + w + 2, kHomeBase, dec);
  d.setFont(u8g2_font_7x13B_tr);
  d.drawStr(x + w + 2, kHomeBase - p.digitH + 11, unit);  // top of the digits, above the small part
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
    oled::flush(d);
    return;
  }

  d.setDrawColor(1);
  drawIcons(d, t.icons, t.radioBars, t.wifiArcs);
  d.setFont(u8g2_font_7x13B_tr);
  if (d.getStrWidth(t.status) > kStatusMaxW) d.setFont(u8g2_font_6x12_tr);
  d.drawStr(0, 0, t.status);

  if (t.tiles) {  // interior left, outside right, 64 px each
    const char* const v[2] = {t.tileValue[0], t.tileValue[1]};
    const char* const dec[2] = {t.tileDec[0], t.tileDec[1]};
    const char* const unit[2] = {"C", "C"};
    const int w[2] = {kTileW, kTileW};
    const TilePair& pair = kTilePairs[tilePairIdx(d, v, dec, unit, w, tileSmall_)];
    drawTile(d, 0, kTileW, t.tileLabel[0], t.tileValue[0], t.tileDec[0], "C", pair);
    drawTile(d, kTileW, kTileW, t.tileLabel[1], t.tileValue[1], t.tileDec[1], "C", pair);
  } else {  // One big value: label on top, the number at a fixed size
    d.setFontPosTop();
    d.setFont(u8g2_font_6x12_tr);
    if (t.side1[0]) d.drawStr(centerX(d.getStrWidth(t.side1)), 11, t.side1);  // glyphs 11..22, digits start at 24
    d.setFontPosBaseline();
    d.setFont(u8g2_font_7x13B_tr);
    const int unitW = t.unit[0] ? d.getStrWidth(t.unit) + 2 : 0;
    // 38 px holds the widest value ("-12,3": 115 px plus the unit). The size does not depend on the digits; 32 only
    // catches a longer text.
    int digitH = 38;
    d.setFont(u8g2_font_logisoso38_tn);
    int w = d.getStrWidth(t.value);
    if (w + unitW > kW) {
      digitH = 32;
      d.setFont(u8g2_font_logisoso32_tn);
      w = d.getStrWidth(t.value);
    }
    const int x = centerX(w + unitW);
    d.drawStr(x, kHomeBase, t.value);
    if (t.unit[0]) {
      d.setFont(u8g2_font_7x13B_tr);
      d.drawStr(x + w + 2, kHomeBase - digitH + 11, t.unit);
    }
  }

  oled::flush(d);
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

  if (t.tiles) {  // two values, 64 px each, as the home tiles
    const int split = t.tileSplit ? t.tileSplit : kTileW;  // the Solar page moves it right for the 3 digit watts
    const char* const v[2] = {t.tileValue[0], t.tileValue[1]};
    const char* const dec[2] = {t.tileDec[0], t.tileDec[1]};
    const char* const unit[2] = {t.tileUnit[0], t.tileUnit[1]};
    const int w[2] = {split, kW - split};
    const TilePair& pair = kTilePairs[tilePairIdx(d, v, dec, unit, w, pageSmall_)];
    drawTile(d, 0, split, t.tileLabel[0], t.tileValue[0], t.tileDec[0], t.tileUnit[0], pair);
    drawTile(d, split, kW - split, t.tileLabel[1], t.tileValue[1], t.tileDec[1], t.tileUnit[1], pair);
  } else {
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
  }

  d.setFontPosTop();
  if (dots > 1) {
    const int pitch = 8;
    const int x0 = kW - 3 - (dots - 1) * pitch;
    for (uint8_t i = 0; i < dots; i++) {
      if (i == cur) d.drawDisc(x0 + i * pitch, 6, 2);
      else d.drawCircle(x0 + i * pitch, 6, 1);
    }
  }
  oled::flush(d);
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
  oled::flush(d);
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
  oled::flush(d);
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
  oled::flush(d);
}
