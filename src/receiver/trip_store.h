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

// netTask: the oldest finished trip not yet acknowledged. Fills the JSON for <base>/trips/event, returns its id,
// or -1 if nothing is pending. Not thread safe against tripService: the call takes the lock itself.
int64_t tripNextJson(char* buf, size_t n);
// netTask: the broker side confirmed everything up to and including `id`.
void tripAck(uint32_t id);
// Number of trips waiting for an acknowledgement, and the last finished trip as JSON (for the state topic).
uint32_t tripPending();
size_t tripLastJson(char* buf, size_t n);

// Source for BleServer::setTripSource: the cached trips, oldest first.
wh::trip::TripSource* tripSource();

}  // namespace rx
