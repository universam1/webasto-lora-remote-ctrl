// Webasto LoRa receiver, Phase D task architecture.
//
// setup() only initialises hardware and starts the tasks, then deletes the loopTask. The receiver has no
// deep sleep. It uses automatic light sleep (power_task.cpp, docs/power.md), because the LoRa,
// CAN and BLE tasks have to run continuously.
//
// Task        Core Prio Stack  Owns
// canTask     1    5    3072   TWAI (HeaterCan)      [CAN build, lib/heater]
// wbusTask    1    4    6144   Serial2 (HeaterWBus)  [W-BUS build, lib/heater]
// loraTask    1    4    5120   SX1276 / SPI
// ctrlTask    1    3    6144   OneWire (DS18B20), NVS, climate controller, command router
// bleTask     0    2    4096   NimBLE server API (BleServer::service/notifyResult)
// netTask     0    2    7168   WiFi, PubSubClient (lib/common/net_task)
// uiTask      1    1    4096   OLED (I2C), button, LED
// powerTask   0    2    3072   Power state, light sleep, wake sources (power_task.cpp)
// Stack sizes: lib/rt/task_stacks.h.
//
// Flow: sources (menu, LoRa, MQTT, BLE) -> cmdQueue -> ctrlTask -> heater::submit().
//       heater events -> ctrlTask -> per source event queue (loraEvents, bleEvents, netEvents).
//       ctrlTask -> SnapshotBuffer<SystemSnapshot> -> all other tasks (wait-free read).
#include <Arduino.h>
#include <esp_log.h>

#include "boot_id.h"
#include "fw_update.h"
#include "heater_iface.h"
#include "history_store.h"
#include "trip_store.h"
#include "project_config.h"
#include "receiver_ctx.h"
#include "task_utils.h"
#if defined(ENABLE_BLE) && ENABLE_BLE
#include "prov_control.h"
#endif
#ifndef CONFIG_PM_ENABLE
#error "the receiver needs the IDF build with CONFIG_PM_ENABLE (sdkconfig.defaults)"
#endif

#ifdef ENABLE_MQTT_CONTROL
#include "net_task.h"
#endif

namespace rx {
Ctx& ctx() {
  static Ctx c;
  return c;
}

// An update must not start while the heater runs or a request is in flight, or while a setup window is open.
bool updateBlocked() {
  wh::SystemSnapshot s;
  if (ctx().snapshot.read(s)) {
    const wh::HeaterPhase p = s.heater.phase;
    if (heater::instance().busy() || p == wh::HeaterPhase::Heating || p == wh::HeaterPhase::RunOn ||
        p == wh::HeaterPhase::Ventilating || s.climateActive)
      return true;
  }
#if defined(ENABLE_BLE) && ENABLE_BLE
  return prov::active();
#else
  return false;
#endif
}
}  // namespace rx

void setup() {
  // First: install the heater transport so the TWAI TX pin is recessive as early as possible.
  heater::instance().begin();

  Serial.begin(115200);
  // analogReadMilliVolts() (battery, every second) reconfigures GPIO35 and the IDF gpio driver logs
  // each call at INFO: one UART line per second (log noise; measured cost in Sleep below 1 mA).
  esp_log_level_set("gpio", ESP_LOG_WARN);
  // NimBLE logs one INFO line per notify every 5 s while a phone is connected; it buries the CAN lines.
  esp_log_level_set("NimBLE", ESP_LOG_WARN);
  Serial.println("\n==================================");
  Serial.println("  WEBASTO LORA RECEIVER (Phase D)");
  printBootId(ble::RoleReceiver);
  Serial.printf("  heater transport: %s\n", heater::instance().transport());
  Serial.println("==================================");
  rt::logHeap("boot (heater/CAN started)");

  rx::Ctx& c = rx::ctx();
  if (!c.cmdQueue.valid() || !c.loraEvents.valid() || !c.bleEvents.valid() || !c.netEvents.valid()) {
    Serial.println("[setup] queue creation failed");
  }

  rt::logHeap("queues");
  rx::startUiTask();       // OLED, LED, button
  rt::logHeap("uiTask");
  fwu::begin(rx::updateBlocked, &rx::ctx().bleEvents);
  rx::startLoraTask();     // radio + task (continues without the task if the radio is missing)
  rt::logHeap("LoRa + loraTask");
  rx::historyBegin();      // opens the flash windows (history and trip log) before ctrlTask uses them
  rx::startControlTask();  // snapshot producer: start before the readers matter
  rt::logHeap("ctrlTask");
#if defined(ENABLE_BLE) && ENABLE_BLE
  rx::startBleTask();      // logs its own stages (init, advertising)
#endif
#ifdef ENABLE_MQTT_CONTROL
  {
    NetTripHooks th;
    th.next = rx::tripNextJson;
    th.ack = rx::tripAck;
    th.pending = rx::tripPending;
    th.last = rx::tripLastJson;
    netTaskSetTripHooks(th);
  }
  netTaskStart(c.cmdQueue, c.netEvents, c.snapshot);
  rt::logHeap("netTask (WiFi/MQTT objects)");
#endif
  rx::startPowerTask();  // after BLE and the net task: it switches them
  Serial.println("[setup] tasks started. Serial: txpower <2..20>|min|std|power|auto | sleep | update");
  // The Arduino loopTask (8 KB stack, CONFIG_ARDUINO_LOOP_STACK_SIZE) only ran setup(): loop() has no work, the
  // serial console is read by uiTask and serialEvent() is not used. Deleting it returns its stack and TCB to the
  // heap before the WPA2-Enterprise connect peak. The idle task frees the memory.
  rt::logHeap("setup done (loopTask still alive)");
  vTaskDelete(nullptr);
}

void loop() {
  vTaskDelay(pdMS_TO_TICKS(1000));  // never reached: setup() deletes the loopTask
}
