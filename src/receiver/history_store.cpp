// History store of the receiver: one allocation at boot, sampling from ctrlTask, reading from bleTask.
// The ring is shared by those two tasks: a mutex protects advance() / makePlan() / read(); every critical
// section is a few microseconds (one slot, or at most 30 records of a chunk).
#include "history_store.h"

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>

#include "history_ring.h"

namespace rx {
namespace {

using namespace wh::hist;

Ring g_ring;
Record* g_mem = nullptr;
SemaphoreHandle_t g_mutex = nullptr;
bool g_on = false;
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
  bool allowed() override { return g_on && !g_gate.refusing(); }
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

}  // namespace

void historyBegin() {
  g_mutex = xSemaphoreCreateMutex();
  const size_t freeB = esp_get_free_heap_size();
  const size_t largest = heap_caps_get_largest_free_block(MALLOC_CAP_8BIT);
  const Sizes sz = chooseSizes(freeB, largest, kHeapMarginBytes);
  if (!g_mutex || sz.t1 == 0) {
    Serial.printf("[hist] DISABLED: free heap %u, largest block %u, margin %u\n", (unsigned)freeB,
                  (unsigned)largest, (unsigned)kHeapMarginBytes);
    return;
  }
  g_mem = static_cast<Record*>(heap_caps_malloc(sz.bytes(), MALLOC_CAP_8BIT));
  if (!g_mem || !g_ring.init(g_mem, sz.t1, g_mem + sz.t1, sz.t2)) {
    Serial.println("[hist] DISABLED: allocation failed");
    return;
  }
  g_on = true;
  Serial.printf("[hist] buffers %u B (tier1 %u x 10 s, tier2 %u x 60 s)%s, free heap %u, min free %u\n",
                (unsigned)sz.bytes(), (unsigned)sz.t1, (unsigned)sz.t2,
                sz.t1 < kT1Slots ? " REDUCED" : "", (unsigned)esp_get_free_heap_size(),
                (unsigned)esp_get_minimum_free_heap_size());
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
    if (esp_get_minimum_free_heap_size() < kHeapMarginBytes && !g_lowWarned) {
      g_lowWarned = true;
      Serial.printf("[diag] WARNING minimum free heap %u is under the margin %u\n",
                    (unsigned)esp_get_minimum_free_heap_size(), (unsigned)kHeapMarginBytes);
    }
  }
  if (!g_on) return;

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

wh::hist::Source* historySource() { return &g_source; }

}  // namespace rx
