#pragma once
// Trip detector: departure and arrival from the vehicle CAN signals. Pure logic, host testable.
//
// A trip is armed when the engine runs (0x575), starts when the car moves (speed >= 5 km/h for 3 s, or the odometer
// changes) and ends when the ignition has been off for 2 s, when the ignition frames are gone for 20 s, or when the
// engine is off and the car stands for 10 min. The odometer (0x65D, 1 km) is read at the first fresh frame after the
// engine started (departure) and at the last one before the end (arrival). Trips without movement never reach the log.
#include <stdint.h>

namespace wh {
namespace trip {

constexpr uint16_t kMoveSpeedDKmh = 50;       // 5.0 km/h
constexpr uint32_t kMoveHoldMs = 3000;
constexpr uint32_t kIgnOffMs = 2000;
constexpr uint32_t kBusSilentMs = 20000;
constexpr uint32_t kStillEndMs = 10UL * 60000;
constexpr uint32_t kIgnOnlyCapMs = 10UL * 60000;  // ignition without engine keeps the receiver awake this long
constexpr uint32_t kMaxKmJump = 2000;
constexpr uint32_t kKmUnknown = 0xFFFFFF;

struct Input {
  uint32_t nowMs = 0;
  bool ignFresh = false;      // a 0x575 frame within the last 2 s
  bool ignitionOn = false;
  bool engineRunning = false;
  bool speedFresh = false;    // 0x359 within the last 2 s
  uint16_t speed_dKmh = 0;
  bool odoFresh = false;      // 0x65D within the last 3 s
  uint32_t odo_km = 0;
  bool homeWifi = false;      // connected to the first configured WiFi (the home network)
};

struct Event {
  enum Kind : uint8_t { None, Start, End } kind = None;
  uint32_t km = kKmUnknown;
  uint32_t atMs = 0;          // millis() of the departure / arrival
  bool recovered = false;     // closed after a restart, the arrival is a guess
  bool home = false;          // Start: the home WiFi was connected while the engine ran before the departure
};

class Detector {
 public:
  Event step(const Input& in) {
    const uint32_t now = in.nowMs;
    if (in.ignFresh) {
      lastIgnMs_ = now;
      haveIgn_ = true;
    }
    if (in.odoFresh && plausible(in.odo_km)) {
      lastKm_ = in.odo_km;
      haveKm_ = true;
      lastKmMs_ = now;
    }
    if (in.ignFresh && in.ignitionOn && !in.engineRunning) {
      if (!ignOnly_) {
        ignOnly_ = true;
        ignOnlyMs_ = now;
      }
    } else if (in.ignFresh) {
      ignOnly_ = false;
    }
    const bool ignOff = in.ignFresh && !in.ignitionOn;
    if (ignOff) {
      if (!offSeen_) {
        offSeen_ = true;
        offMs_ = now;
      }
    } else if (in.ignFresh) {
      offSeen_ = false;
    }
    const bool silent = haveIgn_ && (uint32_t)(now - lastIgnMs_) >= kBusSilentMs;
    vehicleOn_ = in.ignFresh && in.ignitionOn && (in.engineRunning || (uint32_t)(now - ignOnlyMs_) < kIgnOnlyCapMs);

    Event ev;
    switch (state_) {
      case Idle:
        if (in.ignFresh && in.engineRunning) {
          state_ = Armed;
          armedMs_ = now;
          homeAtStart_ = in.homeWifi;
          startKm_ = in.odoFresh ? lastKm_ : kKmUnknown;
          haveStartKm_ = in.odoFresh && haveKm_;
          moveSince_ = 0;
          moveSeen_ = false;
          engOffSeen_ = false;
        }
        break;
      case Armed: {
        homeAtStart_ = homeAtStart_ || in.homeWifi;
        if (!haveStartKm_ && in.odoFresh && haveKm_) {
          startKm_ = lastKm_;
          haveStartKm_ = true;
        }
        bool moving = false;
        if (in.speedFresh && in.speed_dKmh >= kMoveSpeedDKmh) {
          if (!moveSeen_) {
            moveSeen_ = true;
            moveSince_ = now;
          }
          moving = (uint32_t)(now - moveSince_) >= kMoveHoldMs;
        } else {
          moveSeen_ = false;
        }
        if (!moving && haveStartKm_ && in.odoFresh && lastKm_ > startKm_) {
          moving = true;
          moveSince_ = now;
        }
        if (moving) {
          state_ = Moving;
          ev.kind = Event::Start;
          ev.km = haveStartKm_ ? startKm_ : kKmUnknown;
          ev.home = homeAtStart_;
          ev.atMs = moveSeen_ ? moveSince_ : now;
          stillSeen_ = false;
          break;
        }
        if (in.ignFresh && !in.engineRunning) {
          if (!engOffSeen_) {
            engOffSeen_ = true;
            engOffMs_ = now;
          }
          if ((uint32_t)(now - engOffMs_) >= kIgnOffMs) state_ = Idle;
        } else if (in.ignFresh) {
          engOffSeen_ = false;
        }
        if (silent) state_ = Idle;
        break;
      }
      case Moving: {
        const bool stationary = in.speedFresh && in.speed_dKmh < 30;
        if (stationary && in.ignFresh && !in.engineRunning) {
          if (!stillSeen_) {
            stillSeen_ = true;
            stillMs_ = now;
          }
        } else {
          stillSeen_ = false;
        }
        if (offSeen_ && (uint32_t)(now - offMs_) >= kIgnOffMs) {
          ev = endEvent(offMs_);
        } else if (silent) {
          ev = endEvent(lastIgnMs_);
        } else if (stillSeen_ && (uint32_t)(now - stillMs_) >= kStillEndMs) {
          ev = endEvent(stillMs_);
        }
        break;
      }
    }
    return ev;
  }

  // After a restart in the middle of a trip: the log has an open Start and the engine runs.
  void resume(uint32_t startKm, uint32_t nowMs) {
    state_ = Moving;
    lastKm_ = startKm;
    haveKm_ = startKm != kKmUnknown;
    lastKmMs_ = nowMs;
    lastIgnMs_ = nowMs;
    haveIgn_ = true;
    offSeen_ = false;
    stillSeen_ = false;
    recovered_ = true;
  }

  bool moving() const { return state_ == Moving; }
  bool armed() const { return state_ != Idle; }
  // The receiver must stay awake: engine running, or ignition on for less than kIgnOnlyCapMs.
  bool vehicleOn() const { return vehicleOn_; }
  uint32_t lastKm() const { return haveKm_ ? lastKm_ : kKmUnknown; }

 private:
  enum State : uint8_t { Idle, Armed, Moving };

  bool plausible(uint32_t km) const {
    if (km == 0 || km >= kKmUnknown) return false;
    if (!haveKm_) return true;
    return km >= lastKm_ ? km - lastKm_ <= kMaxKmJump : lastKm_ - km <= 1;  // the odometer never goes back
  }
  Event endEvent(uint32_t atMs) {
    Event e;
    e.kind = Event::End;
    e.km = haveKm_ ? lastKm_ : kKmUnknown;
    e.atMs = atMs;
    e.recovered = recovered_;
    state_ = Idle;
    recovered_ = false;
    offSeen_ = false;
    return e;
  }

  State state_ = Idle;
  bool homeAtStart_ = false;
  bool haveIgn_ = false, haveKm_ = false, haveStartKm_ = false, ignOnly_ = false, vehicleOn_ = false;
  bool offSeen_ = false, moveSeen_ = false, engOffSeen_ = false, stillSeen_ = false, recovered_ = false;
  uint32_t lastIgnMs_ = 0, lastKmMs_ = 0, ignOnlyMs_ = 0, offMs_ = 0, armedMs_ = 0, moveSince_ = 0, engOffMs_ = 0,
           stillMs_ = 0;
  uint32_t lastKm_ = 0, startKm_ = kKmUnknown;
};

}  // namespace trip
}  // namespace wh
