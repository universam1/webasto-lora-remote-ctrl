#include "task_utils.h"
#if defined(ARDUINO) || defined(ESP_PLATFORM)
#include <Arduino.h>
#include <esp_heap_caps.h>

#include <atomic>

namespace rt {

namespace {
constexpr int kMaxTasks = 12;
struct Entry { const char* name; TaskHandle_t h; uint32_t stack; };
Entry g_tasks[kMaxTasks];
int g_count = 0;
std::atomic<uint32_t> g_floorTicks{0};
}  // namespace

void setLoopFloorMs(uint32_t ms) { g_floorTicks.store(pdMS_TO_TICKS(ms)); }

TaskHandle_t startTask(const TaskSpec& s) {
  TaskHandle_t h = nullptr;
  BaseType_t ok = xTaskCreatePinnedToCore(s.fn, s.name, s.stackWords, s.arg, s.prio, &h,
                                          s.core);
  if (ok != pdPASS) {
    Serial.printf("[rt] task %s FAILED (stack %u)\n", s.name, (unsigned)s.stackWords);
    return nullptr;
  }
  Serial.printf("[rt] task %s started: stack %u, prio %u, core %d\n", s.name,
                (unsigned)s.stackWords, (unsigned)s.prio, s.core);
  if (g_count < kMaxTasks) g_tasks[g_count++] = {s.name, h, s.stackWords};
  return h;
}

void logStackWatermarks() {
  for (int i = 0; i < g_count; i++) {
    Serial.printf("[rt] stack %s: min free %u of %u\n", g_tasks[i].name,
                  (unsigned)uxTaskGetStackHighWaterMark(g_tasks[i].h),
                  (unsigned)g_tasks[i].stack);
  }
}

void logHeap(const char* stage) {
  Serial.printf("[heap] %s: free=%u min=%u largest=%u\n", stage, (unsigned)heap_caps_get_free_size(MALLOC_CAP_8BIT),
                (unsigned)esp_get_minimum_free_heap_size(),
                (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_8BIT));
}

LoopTimer::LoopTimer(uint32_t periodMs)
    : period_(pdMS_TO_TICKS(periodMs) ? pdMS_TO_TICKS(periodMs) : 1),
      last_(xTaskGetTickCount()),
      expected_(last_),
      maxJitterMs_(0) {}

void LoopTimer::waitNext() {
  const TickType_t floor = g_floorTicks.load();
  const TickType_t period = period_ < floor ? floor : period_;
  expected_ = last_ + period;
  vTaskDelayUntil(&last_, period);
  const TickType_t late = xTaskGetTickCount() - expected_;  // unsigned, wrap safe
  if (late < (TickType_t)0x80000000u) {
    const uint32_t ms = (uint32_t)late * portTICK_PERIOD_MS;
    if (ms > maxJitterMs_) maxJitterMs_ = ms;
  }
}

}  // namespace rt
#endif
