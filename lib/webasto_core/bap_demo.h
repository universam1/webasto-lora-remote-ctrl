#pragma once
// Demo screens for the BAP test FSG (bap_fsg.h): what could be shown in the cluster. Pure logic.
// Page 0 "status": climate values in the four cells the cluster draws on frame 7.
// Page 1 "menu":   menu items, check box, radio buttons and a sub menu, driven by the keys.
// Page 2 "types":  one cell of each type, to see on the bench how the cluster draws them.
// Keys: left/right change the page, up/down move the focus, OK activates, back returns to page 0.
// EXPERIMENT, see docs/can-t5-komfort-can.md.
#include <stdio.h>
#include <string.h>

#include "bap_fsg.h"

namespace wh {

struct DemoValues {
  int16_t interior_dC = 215;
  int16_t target_dC = 220;
  int16_t coolant_dC = 540;
  uint8_t phase = 0;  // 0 off, 1 heating, 2 run-on
  uint16_t remainingMin = 0;
};

class BapDemo {
 public:
  static constexpr uint8_t kPages = 3;

  DemoValues v;
  bool climateOn = false;
  uint8_t mode = 0;  // radio buttons: 0 eco, 1 normal, 2 boost
  const char* lastAction = "";

  uint8_t page() const { return page_; }
  uint8_t focus() const { return focus_; }

  // Builds the cells of the current page into `c`; returns the count.
  uint8_t build(BapCell* c) const {
    switch (page_) {
      case 0: return buildStatus(c);
      case 1: return buildMenu(c);
      default: return buildTypes(c);
    }
  }

  // Returns true when the screen has to be sent again.
  bool onKey(bap::Key k) {
    switch (k) {
      case bap::KeyLeft:
        page_ = (uint8_t)((page_ + kPages - 1) % kPages);
        focus_ = 0;
        return true;
      case bap::KeyRight:
        page_ = (uint8_t)((page_ + 1) % kPages);
        focus_ = 0;
        return true;
      case bap::KeyUp:
        if (page_ == 0) return false;
        focus_ = (uint8_t)(focus_ == 0 ? count() - 1 : focus_ - 1);
        return true;
      case bap::KeyDown:
        if (page_ == 0) return false;
        focus_ = (uint8_t)((focus_ + 1) % count());
        return true;
      case bap::KeyBack:
        page_ = 0;
        focus_ = 0;
        return true;
      case bap::KeyOk:
        return activate();
      default:
        return false;
    }
  }

 private:
  uint8_t count() const { return page_ == 1 ? 6 : (page_ == 2 ? 6 : 4); }

  static void fmtTemp(char* out, size_t n, const char* label, int16_t dC) {
    const int a = dC < 0 ? -dC : dC;
    snprintf(out, n, "%s%s%d.%d", label, dC < 0 ? "-" : "", a / 10, a % 10);
  }

  uint8_t buildStatus(BapCell* c) const {
    char b[32];
    const char* ph = v.phase == 1 ? "Heizt" : (v.phase == 2 ? "Nachlauf" : "Aus");
    c[0].set(bap::kTypeString, bap::kAttrVisible, ph);
    fmtTemp(b, sizeof b, "", v.interior_dC);
    strncat(b, " C", sizeof b - strlen(b) - 1);
    c[1].set(bap::kTypeString, bap::kAttrVisible, b);
    fmtTemp(b, sizeof b, "Soll ", v.target_dC);
    c[2].set(bap::kTypeString, bap::kAttrVisible, b);
    if (v.phase != 0 && v.remainingMin) snprintf(b, sizeof b, "%u min", (unsigned)v.remainingMin);
    else fmtTemp(b, sizeof b, "KW ", v.coolant_dC);
    c[3].set(bap::kTypeString, bap::kAttrVisible, b);
    return 4;
  }

  uint8_t attrFor(uint8_t idx, uint8_t base) const {
    return (uint8_t)(base | (idx == focus_ ? bap::kAttrFocused : 0));
  }

  uint8_t buildMenu(BapCell* c) const {
    c[0].set(bap::kTypeMenuItem, attrFor(0, bap::kAttrVisible | bap::kAttrSelectable), "Heizen");
    c[1].set(bap::kTypeMenuItem, attrFor(1, bap::kAttrVisible | bap::kAttrSelectable), "Aus");
    c[2].set(bap::kTypeCheckBox,
             attrFor(2, bap::kAttrVisible | bap::kAttrSelectable | (climateOn ? bap::kAttrActivated : 0)),
             "Klima");
    c[3].set(bap::kTypeRadio, attrFor(3, bap::kAttrVisible | bap::kAttrSelectable | (mode == 0 ? bap::kAttrActivated : 0)), "Eco");
    c[4].set(bap::kTypeRadio, attrFor(4, bap::kAttrVisible | bap::kAttrSelectable | (mode == 1 ? bap::kAttrActivated : 0)), "Normal");
    c[5].set(bap::kTypeSubMenu, attrFor(5, bap::kAttrVisible | bap::kAttrSelectable), "Einstellungen");
    return 6;
  }

  uint8_t buildTypes(BapCell* c) const {
    c[0].set(bap::kTypeString, attrFor(0, bap::kAttrVisible), "string");
    c[1].set(0x01, attrFor(1, bap::kAttrVisible | bap::kAttrSelectable), "directory");
    c[2].set(0x02, attrFor(2, bap::kAttrVisible | bap::kAttrSelectable), "file name");
    c[3].set(0x03, attrFor(3, bap::kAttrVisible | bap::kAttrSelectable), "0123456789");
    c[4].set(bap::kTypeMenuItem, attrFor(4, bap::kAttrVisible | bap::kAttrSelectable), "menu item");
    c[5].set(0x07, attrFor(5, bap::kAttrVisible | bap::kAttrSelectable), "speller");
    return 6;
  }

  bool activate() {
    if (page_ != 1) {
      lastAction = "ok (no action)";
      return false;
    }
    switch (focus_) {
      case 0: lastAction = "Heizen"; break;
      case 1: lastAction = "Aus"; break;
      case 2: climateOn = !climateOn; lastAction = climateOn ? "Klima an" : "Klima aus"; break;
      case 3: mode = 0; lastAction = "Eco"; break;
      case 4: mode = 1; lastAction = "Normal"; break;
      default: lastAction = "Einstellungen"; break;
    }
    return true;
  }

  uint8_t page_ = 0;
  uint8_t focus_ = 0;
};

}  // namespace wh
