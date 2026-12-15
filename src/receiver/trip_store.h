#pragma once
// Trip logger of the receiver: departure and arrival with odometer and time (lib/webasto_core/trip_log.h).
#include <stddef.h>
#include <stdint.h>

#include "heater_types.h"
#include "trip_ble.h"

namespace rx {

// Opens the trip log on its flash window and starts a run. Call once from ctrlTask before the loop.
void tripBegin();

// ctrlTask, every loop. Feeds the detector with the fresh CAN signals, writes Start and End records, takes the
// system clock as time source, and sets Ctx::vehicleOn.
void tripService(uint32_t nowMs, const wh::SystemSnapshot& s);

// Source for BleServer::setTripSource: the cached trips, oldest first.
wh::trip::TripSource* tripSource();

}  // namespace rx
