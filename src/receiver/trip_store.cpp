// Trip logger glue: CAN signals -> detector -> flash log, publish cursor in NVS.
#include "trip_store.h"

#include <Arduino.h>
#include <Preferences.h>
#include <esp_timer.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>

#include <stdio.h>

#include "history_store.h"
#include "receiver_ctx.h"
#include "trip_log.h"
#ifdef ENABLE_MQTT_CONTROL
#include "net_task.h"
#endif

namespace rx {
namespace {

using namespace wh::trip;

constexpr uint32_t kFreshIgnMs = 2000;
constexpr uint32_t kFreshSpeedMs = 2000;
constexpr uint32_t kFreshOdoMs = 3000;
constexpr uint32_t kClockPollMs = 30000;

TripLog g_log;
Recorder g_rec(g_log);
SemaphoreHandle_t g_mutex = nullptr;
Preferences g_prefs;
bool g_hasCursor = false;
uint32_t g_cursor = 0;
uint32_t g_lastClock = 0;
bool g_started = false;

struct Lock {
  Lock() { xSemaphoreTake(g_mutex, portMAX_DELAY); }
  ~Lock() { xSemaphoreGive(g_mutex); }
};

uint32_t uptimeS() { return (uint32_t)(esp_timer_get_time() / 1000000LL) & 0xFFFFFF; }

void loadCursor() {
  if (!g_prefs.begin("trips", true)) return;
  g_hasCursor = g_prefs.isKey("cur");
  g_cursor = g_prefs.getUInt("cur", 0);
  g_prefs.end();
}

void saveCursor() {
  if (!g_prefs.begin("trips", false)) return;
  g_prefs.putUInt("cur", g_cursor);
  g_prefs.end();
}

void kmText(char* o, size_t n, uint32_t km) {
  if (km == kKmUnknown) snprintf(o, n, "null");
  else snprintf(o, n, "%u", (unsigned)km);
}

// {"id":12,"start_km":296314,"end_km":296356,"km":42,"start":1750000000,"end":1750002400,"dated":true,"recovered":false,
//  "start_home":true,"end_home":true}
// start and end are epoch seconds, 0 and "dated":false when the run never had a time.
size_t tripJson(const Trip& t, char* buf, size_t n) {
  char a[12], b[12];
  kmText(a, sizeof a, t.startKm);
  kmText(b, sizeof b, t.endKm);
  return (size_t)snprintf(buf, n,
                          "{\"id\":%u,\"start_km\":%s,\"end_km\":%s,\"km\":%u,\"start\":%u,\"end\":%u,"
                          "\"dated\":%s,\"recovered\":%s,\"start_home\":%s,\"end_home\":%s}",
                          (unsigned)t.id, a, b, (unsigned)t.distanceKm(), (unsigned)t.startEpoch,
                          (unsigned)t.endEpoch, t.startEpoch ? "true" : "false",
                          (t.flags & (Trip::Recovered | Trip::EndLost)) ? "true" : "false",
                          (t.flags & Trip::StartHome) ? "true" : "false", (t.flags & Trip::EndHome) ? "true" : "false");
}

class CacheSource : public TripSource {
 public:
  uint16_t count() override {
    if (!g_started) return 0;
    Lock l;
    return (uint16_t)g_log.count();
  }
  bool get(uint16_t i, Trip& out) override {
    if (!g_started) return false;
    Lock l;
    if (i >= g_log.count()) return false;
    out = g_log.trip(i);
    return true;
  }
};
CacheSource g_source;

}  // namespace

wh::trip::TripSource* tripSource() { return &g_source; }  // ctrlTask may not have run tripBegin() yet: count() is 0 then

void tripBegin() {
  g_mutex = xSemaphoreCreateMutex();
  if (!g_mutex) return;
  loadCursor();
  const uint32_t t0 = millis();
  const bool ok = g_log.begin(tripFlashIo(), uptimeS());
  g_rec.begin(millis());
  g_started = true;
  Serial.printf("[trip] log %s: %u trips in the cache, cursor %s%u, opened in %u ms\\n", ok ? "on flash" : "in RAM only",
                (unsigned)g_log.count(), g_hasCursor ? "" : "none ", (unsigned)g_cursor, (unsigned)(millis() - t0));
}

void tripService(uint32_t nowMs, const wh::SystemSnapshot& s) {
  if (!g_started) return;
  const wh::HeaterSnapshot& h = s.heater;
  Input in;
  in.nowMs = nowMs;
  in.ignFresh = h.ignitionOn.fresh(nowMs, kFreshIgnMs);
  in.ignitionOn = h.ignitionOn.v;
  in.engineRunning = h.engineRunning.v;
  in.speedFresh = h.speed_dKmh.fresh(nowMs, kFreshSpeedMs);
  in.speed_dKmh = h.speed_dKmh.v;
  in.odoFresh = h.odometer_km.fresh(nowMs, kFreshOdoMs);
  in.odo_km = h.odometer_km.v;
#ifdef ENABLE_MQTT_CONTROL
  in.homeWifi = netTaskHomeWifi();
#endif
  Lock l;
  if ((uint32_t)(nowMs - g_lastClock) >= kClockPollMs) {
    g_lastClock = nowMs;
    uint32_t e;
    if (clockEpoch(&e)) g_rec.setTime(e, uptimeS());
  }
  g_rec.step(in, uptimeS());
  ctx().vehicleOn.store(g_rec.vehicleOn());
}

int64_t tripNextJson(char* buf, size_t n) {
  if (!g_started) return -1;
  Lock l;
  const Trip* t = g_log.nextToPublish(g_hasCursor, g_cursor);
  if (!t) return -1;
  tripJson(*t, buf, n);
  return (int64_t)t->id;
}

void tripAck(uint32_t id) {
  if (!g_started) return;
  Lock l;
  if (g_hasCursor && id <= g_cursor) return;
  g_cursor = id;
  g_hasCursor = true;
  saveCursor();
}

uint32_t tripPending() {
  if (!g_started) return 0;
  Lock l;
  return (uint32_t)g_log.pendingCount(g_hasCursor, g_cursor);
}

size_t tripLastJson(char* buf, size_t n) {
  if (!g_started) return 0;
  Lock l;
  for (size_t i = g_log.count(); i > 0; i--) {
    const Trip& t = g_log.trip(i - 1);
    if (!t.open()) return tripJson(t, buf, n);
  }
  return 0;
}

}  // namespace rx
