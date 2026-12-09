#pragma once
// Pure receiver power state machine (docs/power.md, "Power states"). No Arduino
// includes. The caller feeds events and levels every control cycle and applies the outputs.
//
//  Sleep:   BLE off, so automatic light sleep can run (no 32 kHz crystal). WiFi stays
//           associated by the power manager. LoRa RX, button, CAN RX and the timer wake.
//  Passive: a timer or CAN-RX wake. WiFi must be up within wifiWaitMs, else back to Sleep
//           without waking the bus and retry after wifiRetryDelayMs(). With WiFi: request one
//           bus wake (not for CAN RX, the bus is already awake), listen listenMs, then request a
//           publish, wait for it (at most publishWaitMs) and go back to Sleep. With a Victron key
//           (solarWanted) BLE runs for the scan (scanOn) during the listen phase, and the listen
//           phase lasts until a record arrived (solarReceived) or solarWaitMs passed.
//  Peek:    a CAN RX wake inside the hold-off. Passive state without WiFi and publish: the bus is
//           listened to for peekMs. If the vehicle is on (vehicleOn) the receiver goes Active, else it
//           sleeps again and the next peek waits 10 s, doubling up to 60 s.
//  Active:  LoRa, button, MQTT or BLE. BLE on. Back to Sleep after activeIdleMs without
//           activity; heater running/run-on, climate start and a BLE connection count as activity.
// Times are wrap-safe 32 bit milliseconds; all intervals must stay below 2^31 ms.
#include <stdint.h>

namespace wh {

enum class PowerState : uint8_t { Sleep, Passive, Active };

struct PowerParams {
  uint32_t passiveIntervalMs = 12UL * 3600000UL;
  uint32_t wifiWaitMs = 30000;
  uint32_t wifiRetryMinMs = 10UL * 60000UL;
  uint32_t listenMs = 6000;
  uint32_t publishWaitMs = 10000;
  // With a Victron key: the listen phase ends at the first record, at the latest after this time (BLE start,
  // scan, the charger advertises about once a second). No record is no failure: the window publishes without it.
  uint32_t solarWaitMs = 20000;
  uint32_t activeIdleMs = 10UL * 60000UL;
  // A CAN RX wake is ignored this long after a passive window ended, so a bus kept awake by
  // another unit does not start one window after the other.
  uint32_t canWakeHoldoffMs = 30UL * 60000UL;
  // Inside the hold-off a CAN RX wake only listens for peekMs to see whether the vehicle is on (trip logger).
  uint32_t peekMs = 1500;
  uint32_t peekBackoffMinMs = 10000;
  uint32_t peekBackoffMaxMs = 60000;
};

struct PowerInputs {
  uint32_t now = 0;
  // Edge events since the last call.
  bool wakeLora = false;    // valid sender packet
  bool wakeButton = false;
  bool wakeMqtt = false;    // MQTT command received
  bool wakeCanRx = false;   // another unit woke the bus
  bool forceSleep = false;  // bench: leave Active now instead of after activeIdleMs (ignored while the heater is busy)
  // Levels.
  bool heaterBusy = false;  // Heating, RunOn or a pending start
  // Engine running, or ignition on for less than 10 min, from fresh 0x575 frames only (never from an old value).
  // Brings the receiver to Active and holds it there like heaterBusy.
  bool vehicleOn = false;
  bool bleConnected = false;
  bool wifiConnected = false;
  bool published = false;   // a snapshot was published since the last requestPublish
  bool solarWanted = false;   // level: a Victron key is stored
  bool solarReceived = false; // level: a record arrived since this passive window started
};

struct PowerOutputs {
  PowerState state = PowerState::Active;
  bool bleOn = true;
  bool requestBusWake = false;   // one shot
  bool requestPublish = false;   // one shot: listen ended, publish the snapshot now
  bool passiveDone = false;      // one shot: a passive window ended (ok or not)
  bool peek = false;             // level: the Passive state is only a short look at the bus (no WiFi, no publish)
  bool scanOn = false;           // level: BLE on for the Victron scan (listen phase of a passive window)
  uint32_t nextTimerMs = 0;      // absolute time of the next passive wake
};

// Delay before the next passive try after `fails` (>= 1) consecutive WiFi failures.
// Must be > 0 and not longer than passiveIntervalMs.
inline uint32_t wifiRetryDelayMs(uint8_t fails, const PowerParams& p) {
  // Doubling from wifiRetryMinMs (10, 20, 40 min ...), capped at the passive interval, so a car
  // parked away from home settles into the normal 12 h rhythm after a few tries.
  uint32_t d = p.wifiRetryMinMs ? p.wifiRetryMinMs : 1;
  for (uint8_t i = 1; i < fails && d < p.passiveIntervalMs; i++) d = d > p.passiveIntervalMs / 2 ? p.passiveIntervalMs : d * 2;
  return d < p.passiveIntervalMs ? d : p.passiveIntervalMs;
}

class PowerPolicy {
 public:
  explicit PowerPolicy(const PowerParams& p = PowerParams()) : p_(p) {}

  // Boot counts as activity: start Active, first passive window one interval later.
  void begin(uint32_t now) {
    state_ = PowerState::Active;
    lastActivity_ = now;
    nextPassive_ = now + p_.passiveIntervalMs;
    wifiFails_ = 0;
    peekBackoffMs_ = p_.peekBackoffMinMs;
    nextPeek_ = now;
    peeking_ = false;
  }

  PowerOutputs step(const PowerInputs& in) {
    PowerOutputs out;
    const bool userWake = in.wakeLora || in.wakeButton || in.wakeMqtt || in.bleConnected;
    if (userWake || in.heaterBusy || in.vehicleOn) lastActivity_ = in.now;

    if (userWake && state_ != PowerState::Active) state_ = PowerState::Active;
    if (in.vehicleOn && state_ != PowerState::Active) {
      state_ = PowerState::Active;
      peekBackoffMs_ = p_.peekBackoffMinMs;
    }
    if (in.forceSleep && !userWake && !in.heaterBusy && state_ == PowerState::Active) state_ = PowerState::Sleep;

    switch (state_) {
      case PowerState::Active:
        if (!in.heaterBusy && !in.vehicleOn && !in.bleConnected && since(in.now, lastActivity_) >= p_.activeIdleMs)
          state_ = PowerState::Sleep;
        break;
      case PowerState::Sleep:
        if (in.wakeCanRx && (!everPassive_ || since(in.now, lastPassiveEnd_) >= p_.canWakeHoldoffMs))
          enterPassive(in.now, true);
        else if (in.wakeCanRx && reached(in.now, nextPeek_)) enterPeek(in.now);
        else if (reached(in.now, nextPassive_)) enterPassive(in.now, false);
        break;
      case PowerState::Passive:
        break;
    }

    if (state_ == PowerState::Passive) {
      if (peeking_) stepPeek(in);
      else stepPassive(in, out);
    }
    out.peek = state_ == PowerState::Passive && peeking_;
    out.scanOn = state_ == PowerState::Passive && !peeking_ && phase_ == Phase::Listen && in.solarWanted;
    out.state = state_;
    out.bleOn = state_ == PowerState::Active;
    out.nextTimerMs = nextPassive_;
    return out;
  }

  PowerState state() const { return state_; }
  bool peeking() const { return peeking_; }
  // The CAN RX level wake may be armed: outside the hold-off a CAN wake opens a window, inside it only when the
  // next peek is due. Armed otherwise the CPU would leave light sleep at every dominant bit of a busy bus.
  bool canWakeArmed(uint32_t now) const {
    if (state_ != PowerState::Sleep) return false;
    return !everPassive_ || since(now, lastPassiveEnd_) >= p_.canWakeHoldoffMs || reached(now, nextPeek_);
  }
  uint8_t wifiFails() const { return wifiFails_; }

 private:
  enum class Phase : uint8_t { WaitWifi, Listen, Publish };

  static uint32_t since(uint32_t now, uint32_t t) { return (uint32_t)(now - t); }
  static bool reached(uint32_t now, uint32_t t) { return (int32_t)(now - t) >= 0; }

  void enterPeek(uint32_t now) {
    state_ = PowerState::Passive;
    peeking_ = true;
    phaseStart_ = now;
  }

  void stepPeek(const PowerInputs& in) {
    if (since(in.now, phaseStart_) < p_.peekMs) return;
    peeking_ = false;
    state_ = PowerState::Sleep;
    nextPeek_ = in.now + peekBackoffMs_;
    peekBackoffMs_ = peekBackoffMs_ > p_.peekBackoffMaxMs / 2 ? p_.peekBackoffMaxMs : peekBackoffMs_ * 2;
  }

  void enterPassive(uint32_t now, bool busAwake) {
    peeking_ = false;
    state_ = PowerState::Passive;
    phase_ = Phase::WaitWifi;
    phaseStart_ = now;
    busAwake_ = busAwake;
  }

  void endPassive(uint32_t now, bool ok, PowerOutputs& out) {
    if (ok) {
      wifiFails_ = 0;
      nextPassive_ = now + p_.passiveIntervalMs;
    } else {
      if (wifiFails_ < 255) wifiFails_++;
      nextPassive_ = now + wifiRetryDelayMs(wifiFails_, p_);
    }
    state_ = PowerState::Sleep;
    out.passiveDone = true;
    lastPassiveEnd_ = now;
    everPassive_ = true;
  }

  void stepPassive(const PowerInputs& in, PowerOutputs& out) {
    switch (phase_) {
      case Phase::WaitWifi:
        if (in.wifiConnected) {
          out.requestBusWake = !busAwake_;
          phase_ = Phase::Listen;
          phaseStart_ = in.now;
        } else if (since(in.now, phaseStart_) >= p_.wifiWaitMs) {
          endPassive(in.now, false, out);
        }
        break;
      case Phase::Listen:
        if (since(in.now, phaseStart_) >= p_.listenMs &&
            (!in.solarWanted || in.solarReceived || since(in.now, phaseStart_) >= p_.solarWaitMs)) {
          phase_ = Phase::Publish;
          phaseStart_ = in.now;
          out.requestPublish = true;
        }
        break;
      case Phase::Publish:
        if (in.published) endPassive(in.now, true, out);
        else if (since(in.now, phaseStart_) >= p_.publishWaitMs) endPassive(in.now, false, out);
        break;
    }
  }

  PowerParams p_;
  PowerState state_ = PowerState::Active;
  Phase phase_ = Phase::WaitWifi;
  uint32_t phaseStart_ = 0;
  uint32_t lastActivity_ = 0;
  uint32_t nextPassive_ = 0;
  uint32_t lastPassiveEnd_ = 0;
  uint8_t wifiFails_ = 0;
  bool busAwake_ = false;
  bool everPassive_ = false;
  bool peeking_ = false;
  uint32_t nextPeek_ = 0;
  uint32_t peekBackoffMs_ = 10000;
};

}  // namespace wh
