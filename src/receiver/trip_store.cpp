// Trip logger glue: CAN signals -> detector -> flash log.
#include "trip_store.h"

#include <Arduino.h>
#include <esp_timer.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>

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
uint32_t g_lastClock = 0;
bool g_started = false;

struct Lock {
  Lock() { xSemaphoreTake(g_mutex, portMAX_DELAY); }
  ~Lock() { xSemaphoreGive(g_mutex); }
};

uint32_t uptimeS() { return (uint32_t)(esp_timer_get_time() / 1000000LL) & 0xFFFFFF; }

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
  const uint32_t t0 = millis();
  const bool ok = g_log.begin(tripFlashIo(), uptimeS());
  g_rec.begin(millis());
  g_started = true;
  Serial.printf("[trip] log %s: %u trips in the cache, opened in %u ms\\n", ok ? "on flash" : "in RAM only",
                (unsigned)g_log.count(), (unsigned)(millis() - t0));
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

}  // namespace rx
