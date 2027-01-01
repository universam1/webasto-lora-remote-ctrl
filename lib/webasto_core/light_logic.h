#pragma once
// Pure logic of the ambient light (docs/light.md): door and button state machine, fades, timeouts, duty curve.
// No ESP includes, host testable. Levels are perceived brightness in 0.01 % (0 = off, 10000 = full).
#include <math.h>
#include <stddef.h>
#include <stdint.h>

namespace wh {
namespace light {

constexpr uint16_t kLevelMax = 10000;
constexpr uint32_t kDoorDebounceMs = 50;
constexpr uint32_t kButtonDebounceMs = 30;
constexpr uint32_t kHoldMs = 600;
constexpr uint32_t kStuckMs = 15000;  // a longer press is a fault (or a shorted input): ignored until released
constexpr uint32_t kDoubleClickMs = 400;  // from the release of the first click to the press of the second
constexpr uint8_t kPairClicks = 5;  // this many quick clicks open the setup window
constexpr uint32_t kBlinkMs = 1500, kBlinkStepMs = 250;
constexpr uint16_t kBlinkLevel = 3000;
constexpr uint32_t kDimStepMs = 50;
constexpr uint16_t kDimKnee = 3000;  // below this level the dim steps are fine
constexpr uint16_t kDimCoarse = 125;
constexpr uint16_t kDimFine = 25;

// Settings, in the order of their keys 1..kSettingCount (BLE CONFIG and status).
struct Settings {
  uint16_t v[14] = {3000, 3000, 2000, 2000, 28, 10, 120, 300, 120, 1, 22 * 60, 7 * 60, 1500, 1500};
};
enum Key : uint8_t {
  kDoorLevel = 1,   // 0.01 %
  kCampLevel,       // 0.01 %
  kDoorFadeMs,
  kCampFadeMs,
  kGammaX10,
  kDoorTimeoutMin,
  kManualTimeoutMin,
  kPulseHz,  // lowest pulse rate
  kAwakeS,  // stays awake this long after the last activity with the light off
  kMinPulse,  // pulse width of the lowest level in RMT ticks (50 ns), calibrates the lowest visible step
  kNightStartMin,  // local minute of the day; start == end switches the night window off
  kNightEndMin,
  kNightDoorLevel,
  kNightCampLevel
};
constexpr uint8_t kSettingCount = 14;
constexpr uint16_t kMin[kSettingCount] = {1, 1, 0, 0, 10, 1, 1, 100, 10, 1, 0, 0, 1, 1};
constexpr uint16_t kMax[kSettingCount] = {10000, 10000, 5000, 5000, 50, 120, 720, 1000, 600, 500, 1439, 1439, 10000, 10000};

inline uint16_t get(const Settings& s, Key k) { return s.v[k - 1]; }
inline bool set(Settings& s, uint8_t key, uint16_t value) {
  if (key < 1 || key > kSettingCount || value < kMin[key - 1] || value > kMax[key - 1]) return false;
  s.v[key - 1] = value;
  return true;
}
inline bool valid(const Settings& s) {
  for (uint8_t i = 0; i < kSettingCount; ++i)
    if (s.v[i] < kMin[i] || s.v[i] > kMax[i]) return false;
  return true;
}

// True inside the window [start, end), which may span midnight. minute < 0: the clock is not set.
inline bool inNight(const Settings& s, int32_t minute) {
  const int32_t from = get(s, kNightStartMin), to = get(s, kNightEndMin);
  if (minute < 0 || from == to) return false;
  return from < to ? minute >= from && minute < to : minute >= from || minute < to;
}

// Output as pulse frequency and width modulation, in RMT ticks. The duty follows the gamma curve; the pulse width is
// the whole number of ticks at the base period and the period is shortened to hit the duty exactly. So the rate is
// never below kPulseHz and at most twice it, and the low end is not limited to whole duty steps.
constexpr uint32_t kTickHz = 20000000;
struct Pulse {
  uint32_t high = 0, period = 0;  // high 0 = off, high == period = fully on
};
inline Pulse pulse(uint16_t level, const Settings& s) {
  const uint32_t base = kTickHz / get(s, kPulseHz);
  Pulse p;
  p.period = base;
  if (level == 0) return p;
  const float lo = (float)get(s, kMinPulse) / (float)base;
  const float x = (float)(level - 1) / (float)(kLevelMax - 1);
  const float d = lo + (1.0f - lo) * powf(x, get(s, kGammaX10) / 10.0f);
  if (d >= 1.0f) {
    p.high = base;
    return p;
  }
  p.high = (uint32_t)(d * (float)base);
  if (p.high < get(s, kMinPulse)) p.high = get(s, kMinPulse);
  p.period = (uint32_t)lroundf((float)p.high / d);
  if (p.period < p.high) p.period = p.high;
  return p;
}

// One period as RMT symbol words (duration0:15, level0:1, duration1:15, level1:1). No duration is 0, which would end
// the transmission. Returns the number of words.
constexpr size_t kMaxSymbols = 8;
inline size_t symbols(const Pulse& p, uint32_t out[kMaxSymbols]) {
  constexpr uint32_t kMaxDur = 32767;
  uint16_t seg[2 * kMaxSymbols];
  size_t n = 0;
  const auto add = [&](uint32_t ticks, uint16_t level) {
    while (ticks && n < 2 * kMaxSymbols) {
      const uint32_t d = ticks > kMaxDur ? kMaxDur : ticks;
      seg[n++] = (uint16_t)(d | (level << 15));
      ticks -= d;
    }
  };
  add(p.high, 1);
  add(p.period - p.high, 0);
  if (n & 1) {  // split the longest segment
    size_t m = 0;
    for (size_t i = 1; i < n; ++i)
      if ((seg[i] & kMaxDur) > (seg[m] & kMaxDur)) m = i;
    const uint16_t level = seg[m] & 0x8000, half = (seg[m] & kMaxDur) / 2;
    for (size_t i = n; i > m + 1; --i) seg[i] = seg[i - 1];
    seg[m + 1] = (uint16_t)(level | ((seg[m] & kMaxDur) - half));
    seg[m] = (uint16_t)(level | half);
    ++n;
  }
  for (size_t i = 0; i < n / 2; ++i) out[i] = (uint32_t)seg[2 * i] | ((uint32_t)seg[2 * i + 1] << 16);
  return n / 2;
}

enum class Mode : uint8_t { Off, Door, Manual };

class Controller {
 public:
  Settings settings;

  // doorBlocked: an open door must close before it switches the light again (kept across deep sleep).
  void begin(uint32_t now, bool doorBlocked) {
    blocked_ = doorBlocked;
    activity_ = now;
  }

  // Local minute of the day, -1 while the clock is not set.
  void setClock(int32_t minute) { minute_ = minute; }
  bool night() const { return inNight(settings, minute_); }

  // Raw inputs, true = door open / button pressed. Call every few ms.
  void tick(uint32_t now, bool doorRaw, bool buttonRaw) {
    now_ = now;
    if (blinking_ && now - blinkStart_ >= kBlinkMs) blinking_ = false;
    if (door_.update(now, doorRaw, kDoorDebounceMs)) onDoor(now, door_.state);
    if (!door_.state && !doorRaw) blocked_ = false;
    if (button_.update(now, buttonRaw, kButtonDebounceMs)) onButton(now, button_.state);
    if (button_.state && !ignore_ && now - pressedAt_ >= kStuckMs) release();
    if (button_.state && !ignore_) {
      activity_ = now;
      if (!holding_ && now - pressedAt_ >= kHoldMs) startDim(now);
      if (holding_) dim(now);
    }
    if (mode_ != Mode::Off) {
      const Key k = mode_ == Mode::Door ? kDoorTimeoutMin : kManualTimeoutMin;
      if (now - since_ >= (uint32_t)get(settings, k) * 60000u) off(now);
    }
    fade(now);
  }

  // A command from the app: a running press no longer dims over it.
  void release() {
    if (!button_.state) return;
    ignore_ = true;
    holding_ = clicked_ = false;
    clicks_ = 0;
    target_ = level_;
  }

  // Button input that counts as pressed (not a stuck one).
  bool pressed() const { return button_.state && !ignore_; }

  void toggle(uint32_t now) {
    if (mode_ == Mode::Off)
      manual(now, get(settings, night() ? kNightCampLevel : kCampLevel), get(settings, kCampFadeMs));
    else
      off(now);
  }
  void full(uint32_t now) { manual(now, kLevelMax, get(settings, kCampFadeMs)); }
  void setLevel(uint32_t now, uint16_t level) {
    if (level == 0)
      off(now);
    else
      manual(now, level > kLevelMax ? kLevelMax : level, get(settings, kCampFadeMs));
  }

  // What the output shows: the level, or the blinking that confirms the pairing gesture.
  uint16_t level() const {
    if (blinking_) return ((now_ - blinkStart_) / kBlinkStepMs) % 2 ? 0 : kBlinkLevel;
    return level_;
  }
  // True once after kPairClicks quick clicks.
  bool takePairRequest() {
    const bool r = pair_;
    pair_ = false;
    return r;
  }
  Mode mode() const { return mode_; }
  bool doorOpen() const { return door_.state; }
  // Open door that will not switch the light on before it was closed.
  bool doorBlocked() const { return blocked_; }
  bool busy() const { return mode_ != Mode::Off || level_ != target_ || pressed() || blinking_; }
  uint32_t lastActivityMs() const { return activity_; }

 private:
  struct Input {
    bool state = false, raw = false;
    uint32_t since = 0;
    bool update(uint32_t now, bool in, uint32_t debounce) {
      if (in != raw) {
        raw = in;
        since = now;
      }
      if (raw == state || now - since < debounce) return false;
      state = raw;
      return true;
    }
  };

  void onDoor(uint32_t now, bool open) {
    activity_ = now;
    if (open) {
      if (mode_ == Mode::Off && !blocked_) {
        mode_ = Mode::Door;
        since_ = now;
        fadeMs_ = get(settings, kDoorFadeMs);
        fadeTo(now, get(settings, night() ? kNightDoorLevel : kDoorLevel), fadeMs_);
      }
    } else {
      blocked_ = false;
      if (mode_ == Mode::Door) off(now);
    }
  }

  void onButton(uint32_t now, bool down) {
    activity_ = now;
    if (ignore_) {  // the release of a press that was given up
      if (!down) ignore_ = false;
      return;
    }
    if (down) {
      pressedAt_ = now;
      second_ = clicked_ && now - clickAt_ <= kDoubleClickMs;
      if (now - releaseAt_ > kDoubleClickMs) clicks_ = 0;
      return;
    }
    if (holding_) {
      holding_ = false;
      clicked_ = false;
      clicks_ = 0;
      return;
    }
    releaseAt_ = now;
    if (++clicks_ >= kPairClicks) {
      clicks_ = 0;
      clicked_ = false;
      off(now);
      level_ = target_ = 0;
      pair_ = blinking_ = true;
      blinkStart_ = now;
      return;
    }
    if (second_) {
      full(now);
      clicked_ = false;
    } else {
      toggle(now);
      clicked_ = true;
      clickAt_ = now;
    }
  }

  void startDim(uint32_t now) {
    holding_ = true;
    up_ = mode_ == Mode::Off;
    if (up_) level_ = target_ = 1;
    else target_ = level_ ? level_ : 1;
    level_ = target_;
    mode_ = Mode::Manual;
    since_ = now;
    fadeMs_ = get(settings, kCampFadeMs);
    stepAt_ = now;
  }

  void dim(uint32_t now) {
    since_ = now;
    while (now - stepAt_ >= kDimStepMs) {
      stepAt_ += kDimStepMs;
      const uint16_t step = level_ < kDimKnee ? kDimFine : kDimCoarse;
      int32_t l = (int32_t)level_ + (up_ ? step : -(int32_t)step);
      if (l < 1) l = 1;  // stops at the lowest step, a short press switches off
      if (l > kLevelMax) l = kLevelMax;
      level_ = target_ = (uint16_t)l;
    }
  }

  void manual(uint32_t now, uint16_t level, uint32_t fadeMs) {
    mode_ = Mode::Manual;
    since_ = activity_ = now;
    fadeMs_ = fadeMs;
    fadeTo(now, level, fadeMs);
  }

  void off(uint32_t now) {
    if (door_.state) blocked_ = true;
    mode_ = Mode::Off;
    activity_ = now;
    fadeTo(now, 0, fadeMs_);
  }

  void fadeTo(uint32_t now, uint16_t level, uint32_t ms) {
    from_ = level_;
    target_ = level;
    fadeStart_ = now;
    fadeLen_ = ms;
  }

  void fade(uint32_t now) {
    if (level_ == target_) return;
    const uint32_t t = now - fadeStart_;
    if (t >= fadeLen_) {
      level_ = target_;
      return;
    }
    level_ = (uint16_t)((int32_t)from_ + ((int32_t)target_ - (int32_t)from_) * (int32_t)t / (int32_t)fadeLen_);
  }

  Input door_, button_;
  uint32_t now_ = 0, releaseAt_ = 0, blinkStart_ = 0;
  uint8_t clicks_ = 0;
  int32_t minute_ = -1;
  bool pair_ = false, blinking_ = false;
  Mode mode_ = Mode::Off;
  uint16_t level_ = 0, target_ = 0, from_ = 0;
  uint32_t fadeStart_ = 0, fadeLen_ = 0, fadeMs_ = 0;
  uint32_t since_ = 0, activity_ = 0, pressedAt_ = 0, clickAt_ = 0, stepAt_ = 0;
  bool blocked_ = false, holding_ = false, up_ = false, clicked_ = false, second_ = false, ignore_ = false;
};

// OP_LIGHT args: [sub u8][...]
enum Sub : uint8_t { kSubSet = 1, kSubToggle = 2, kSubFull = 3, kSubConfig = 4, kSubClock = 5 };
constexpr uint32_t kMinClock = 1700000000u;  // an earlier system time means the clock was never set

// [kSubClock][local time u32 LE, seconds since 1970 in the phone's time zone]
inline bool parseClock(const uint8_t* a, size_t n, uint32_t& localS) {
  if (!a || n != 5 || a[0] != kSubClock) return false;
  localS = (uint32_t)a[1] | ((uint32_t)a[2] << 8) | ((uint32_t)a[3] << 16) | ((uint32_t)a[4] << 24);
  return localS >= kMinClock;
}

// true when the command was valid. configChanged: the settings must be stored.
inline bool command(Controller& c, uint32_t now, const uint8_t* a, size_t n, bool& configChanged) {
  configChanged = false;
  if (!a || n < 1) return false;
  if (a[0] != kSubConfig) c.release();
  switch (a[0]) {
    case kSubSet: {
      if (n != 3) return false;
      const uint16_t l = (uint16_t)(a[1] | (a[2] << 8));
      if (l > kLevelMax) return false;
      c.setLevel(now, l);
      return true;
    }
    case kSubToggle:
      if (n != 1) return false;
      c.toggle(now);
      return true;
    case kSubFull:
      if (n != 1) return false;
      c.full(now);
      return true;
    case kSubConfig:
      if (n != 4 || !set(c.settings, a[1], (uint16_t)(a[2] | (a[3] << 8)))) return false;
      configChanged = true;
      return true;
    default:
      return false;
  }
}

// Status frame of the light (replaces the heater layout for ble::RoleLight):
// [0] version 1, [1] b0 light on, b1 door open, b2 manual, b3 door blocked, b4 night, [2..3] level u16 LE,
// [4..31] the settings as u16 LE in key order, rest 0.
inline void buildStatus(const Controller& c, uint8_t* out, size_t n) {
  for (size_t i = 0; i < n; ++i) out[i] = 0;
  if (n < 4 + 2u * kSettingCount) return;
  out[0] = 1;
  out[1] = (uint8_t)((c.mode() != Mode::Off ? 1 : 0) | (c.doorOpen() ? 2 : 0) | (c.mode() == Mode::Manual ? 4 : 0) |
                     (c.doorBlocked() ? 8 : 0) | (c.night() ? 16 : 0));
  out[2] = (uint8_t)c.level();
  out[3] = (uint8_t)(c.level() >> 8);
  for (uint8_t i = 0; i < kSettingCount; ++i) {
    out[4 + 2 * i] = (uint8_t)c.settings.v[i];
    out[5 + 2 * i] = (uint8_t)(c.settings.v[i] >> 8);
  }
}

}  // namespace light
}  // namespace wh
