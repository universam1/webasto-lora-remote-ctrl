// History store of the receiver: one allocation after the first WiFi connect (see history_store.h), sampling
// from ctrlTask, reading from bleTask.
// The ring is shared by those two tasks: a mutex protects advance() / makePlan() / read(); every critical
// section is a few microseconds (one slot, or at most 30 records of a chunk).
#include "history_store.h"

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>

#include <atomic>

#include "history_ring.h"
#ifdef ENABLE_MQTT_CONTROL
#include "net_task.h"
#endif

namespace rx {
namespace {

using namespace wh::hist;

Ring g_ring;
Record* g_mem = nullptr;
SemaphoreHandle_t g_mutex = nullptr;
std::atomic<bool> g_on{false};  // written by ctrlTask after the ring is ready, read by bleTask
bool g_allocDone = false;     // allocation attempted (ctrlTask only)
AllocTrigger g_trigger(kAllocWaitMs, kAllocSettleMs);
HeapGate g_gate(kHeapLowBytes, kHeapRecoverBytes);
uint32_t g_unhealthySince = 0;
bool g_unhealthy = false;
uint32_t g_lastLogMs = 0;
bool g_lowWarned = false;
constexpr uint32_t kHeapLogPeriodMs = 60000;
constexpr uint32_t kUnhealthyMs = 30000;  // heater transport silent for longer: slots are invalid

struct Lock {
  Lock() { xSemaphoreTake(g_mutex, portMAX_DELAY); }
  ~Lock() { xSemaphoreGive(g_mutex); }
};

class RingSource : public Source {
 public:
  bool allowed() override { return g_on.load() && !g_gate.refusing(); }
  Plan plan(uint32_t nowMs, uint32_t maxAgeMs) override {
    Lock l;
    return g_ring.makePlan(nowMs, maxAgeMs);
  }
  uint8_t read(const Plan& p, uint16_t from, Record* out, uint8_t max) override {
    Lock l;
    uint8_t n = 0;
    for (; n < max && (uint32_t)from + n < p.total(); n++) {
      if (!g_ring.read(p, (uint16_t)(from + n), out[n])) out[n] = makeInvalid();  // aged out meanwhile
    }
    return n;
  }
};
RingSource g_source;

uint8_t linkState() {
#ifdef ENABLE_MQTT_CONTROL
  return netTaskLinkState();
#else
  return 0;
#endif
}

const char* reasonText(AllocTrigger::Reason r) {
  switch (r) {
    case AllocTrigger::Mqtt: return "MQTT connected";
    case AllocTrigger::WifiOnly: return "WiFi connected, no MQTT";
    case AllocTrigger::NoWifi: return "no WiFi";
    default: return "?";
  }
}

// ctrlTask. One attempt, the decision is logged either way.
void allocate(AllocTrigger::Reason why) {
  g_allocDone = true;
  const size_t freeB = esp_get_free_heap_size();
  const size_t minB = esp_get_minimum_free_heap_size();
  const size_t largest = heap_caps_get_largest_free_block(MALLOC_CAP_8BIT);
  const size_t base = minB < freeB ? minB : freeB;
  const Sizes sz = chooseSizes(base, largest, kHeapAllocMarginBytes);
  if (!g_mutex || sz.t1 == 0) {
    Serial.printf("[hist] DISABLED (%s): min free heap %u, free %u, largest block %u, margin %u\n", reasonText(why),
                  (unsigned)minB, (unsigned)freeB, (unsigned)largest, (unsigned)kHeapAllocMarginBytes);
    return;
  }
  g_mem = static_cast<Record*>(heap_caps_malloc(sz.bytes(), MALLOC_CAP_8BIT));
  bool ok = false;
  if (g_mem) {
    Lock l;
    ok = g_ring.init(g_mem, sz.t1, g_mem + sz.t1, sz.t2);
  }
  if (!ok) {
    Serial.println("[hist] DISABLED: allocation failed");
    return;
  }
  g_on.store(true);
  Serial.printf("[hist] buffers %u B (tier1 %u x %u s, tier2 %u x %u s)%s after %s at %u s: min free heap %u, "
                "margin %u, free heap now %u, largest block %u\n",
                (unsigned)sz.bytes(), (unsigned)sz.t1, (unsigned)(kPeriodMs / 1000), (unsigned)sz.t2,
                (unsigned)(kBucketPeriodMs / 1000), sz.t1 < kT1Slots ? " REDUCED" : "", reasonText(why),
                (unsigned)(millis() / 1000), (unsigned)minB, (unsigned)kHeapAllocMarginBytes,
                (unsigned)esp_get_free_heap_size(), (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_8BIT));
}

}  // namespace

void historyBegin() {
#if defined(HISTORY_DISABLE) && HISTORY_DISABLE
  Serial.println("[hist] DISABLED by build flag HISTORY_DISABLE");
#else
  g_mutex = xSemaphoreCreateMutex();
  Serial.printf("[hist] allocation deferred until WiFi/MQTT is up (or %u s without WiFi): free heap %u, min free %u\n",
                (unsigned)(kAllocWaitMs / 1000), (unsigned)esp_get_free_heap_size(),
                (unsigned)esp_get_minimum_free_heap_size());
#endif
}

void historyService(uint32_t nowMs, const wh::SystemSnapshot& s) {
  const size_t freeB = esp_get_free_heap_size();
  if (g_gate.update(freeB)) {
    Serial.printf("[hist] downloads %s: free heap %u\n",
                  g_gate.refusing() ? "REFUSED (low heap)" : "allowed again", (unsigned)freeB);
  }
  if ((uint32_t)(nowMs - g_lastLogMs) >= kHeapLogPeriodMs) {
    g_lastLogMs = nowMs;
    Serial.printf("[diag] heap free=%u min=%u largest=%u\n", (unsigned)freeB,
                  (unsigned)esp_get_minimum_free_heap_size(),
                  (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_8BIT));
    if (esp_get_minimum_free_heap_size() < kHeapAllocMarginBytes && !g_lowWarned) {
      g_lowWarned = true;
      Serial.printf("[diag] WARNING minimum free heap %u is under the margin %u\n",
                    (unsigned)esp_get_minimum_free_heap_size(), (unsigned)kHeapAllocMarginBytes);
    }
  }
#if !(defined(HISTORY_DISABLE) && HISTORY_DISABLE)
  if (!g_allocDone) {
    const AllocTrigger::Reason why = g_trigger.update(nowMs, linkState());
    if (why != AllocTrigger::NotYet) allocate(why);
  }
#endif
  if (!g_on.load()) return;

  const wh::HeaterSnapshot& h = s.heater;
  if (h.healthy) g_unhealthy = false;
  else if (!g_unhealthy) {
    g_unhealthy = true;
    g_unhealthySince = nowMs;
  }
  Sample smp;
  smp.valid = !(g_unhealthy && (uint32_t)(nowMs - g_unhealthySince) > kUnhealthyMs);
  smp.phase = (uint8_t)h.phase;
  smp.powerRaw = h.powerRaw;
  smp.fuelUsedMl = h.fuelUsedMl;
  smp.interior_dC = s.interiorValid ? s.interior_dC : wh::kUnknownDC;
  smp.outside_dC = h.outside_dC.seen ? h.outside_dC.v : wh::kUnknownDC;
  Lock l;
  g_ring.advance(nowMs, smp);
}

wh::hist::Source* historySource() {
#if defined(HISTORY_DISABLE) && HISTORY_DISABLE
  return nullptr;
#else
  return &g_source;
#endif
}

}  // namespace rx
