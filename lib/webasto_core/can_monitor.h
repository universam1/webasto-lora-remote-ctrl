#pragma once
// Collects decoded CAN frames into a HeaterSnapshot and decides when a wake frame is needed.
#include <stdint.h>

#include "can_frames.h"
#include "heater_types.h"

#ifndef CAN_WAKE_INTERVAL_MS
#define CAN_WAKE_INTERVAL_MS 60000
#endif
#ifndef CAN_WAKE_POLL
#define CAN_WAKE_POLL 1
#endif

namespace wh {

constexpr uint32_t kOutsideMaxAgeMs = 1800000;
constexpr uint32_t kOdometerMaxAgeMs = 1800000;
constexpr uint32_t kEngineMaxAgeMs = 120000;
constexpr uint32_t kIgnitionMaxAgeMs = 120000;
// Ignition on as the trip logger (vehicleOn) and the BLE status count it: only a 0x575 frame this young.
constexpr uint32_t kIgnitionFreshMs = 2000;
constexpr uint32_t kBusAwakeMs = 1500;
constexpr uint32_t kStatusValidMs = 3000;
constexpr uint32_t kAssumedMaxMs = 35u * 60u * 1000u;
// Water pump run-on after a stop: 60 s in the heat_2min capture. The bus sleeps right after the stop and nothing
// polls it (the roof unit's mode is off), so the last RunOn status must not stay "assumed" for 35 minutes.
constexpr uint32_t kRunOnAssumedMs = 5u * 60u * 1000u;
constexpr uint32_t kWakeBusAsleepMs = 2000;
constexpr uint32_t kPanelMaxAgeMs = 40u * 60u * 1000u;

// 0x470, 0x5E1 and the derived gear as BLE and MQTT report them. All of them stop when the bus
// sleeps, so they only count while fresh (kDriveMaxAgeMs). The blower bit is also clear with the
// key off, so it only counts with the ignition on.
struct BodyView {
  bool bodyKnown = false, driverDoorOpen = false, lowBeam = false, reverseGear = false;
  bool blowerKnown = false, cabinBlowerOn = false;
  uint8_t gear = kGearUnknown;  // kGearNone, 1..3, kGearHigher or kGearUnknown
};

inline BodyView bodyView(const HeaterSnapshot& h, uint32_t now) {
  BodyView b;
  if (h.driverDoorOpen.fresh(now, kDriveMaxAgeMs) && h.lowBeam.fresh(now, kDriveMaxAgeMs) &&
      h.reverseGear.fresh(now, kDriveMaxAgeMs)) {
    b.bodyKnown = true;
    b.driverDoorOpen = h.driverDoorOpen.v;
    b.lowBeam = h.lowBeam.v;
    b.reverseGear = h.reverseGear.v;
  }
  if (h.cabinBlowerOn.fresh(now, kDriveMaxAgeMs) && h.ignitionOn.fresh(now, kIgnitionMaxAgeMs) && h.ignitionOn.v) {
    b.blowerKnown = true;
    b.cabinBlowerOn = h.cabinBlowerOn.v;
  }
  if (h.engineRpm.fresh(now, kDriveMaxAgeMs) && h.speed_dKmh.fresh(now, kDriveMaxAgeMs) &&
      h.clutchPressed.fresh(now, kDriveMaxAgeMs))
    b.gear = (b.bodyKnown && b.reverseGear) ? kGearNone : deriveGear(h.engineRpm.v, h.speed_dKmh.v, h.clutchPressed.v);
  return b;
}

class CanMonitor {
 public:
  void onFrame(const Frame& f, uint32_t now);
  void tick(uint32_t now);
  const HeaterSnapshot& snapshot() const { return snap_; }
  void noteCommandResult(CmdKind k, CmdResult r, uint32_t now);
  bool wantWake(uint32_t now) const;
  void noteWake(uint32_t now) { lastWake_ = now; haveWake_ = true; }

  bool enableWakePoll = (CAN_WAKE_POLL != 0);

 private:
  HeaterPhase evalPhase(uint32_t now, bool& assumed) const;
  void markStart(uint32_t now) { lastStart_ = now; haveStart_ = true; }

  HeaterSnapshot snap_;
  HeaterPhase confirmed_ = HeaterPhase::Unknown;
  bool statusSeen_ = false, busSeen_ = false, haveStart_ = false, haveWake_ = false;
  uint32_t lastStart_ = 0, lastWake_ = 0;
};

}  // namespace wh
