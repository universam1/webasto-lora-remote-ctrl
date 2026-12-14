// POC beacon: advertises a test service UUID for ON_MS, then stays silent for OFF_MS, repeatedly.
// This models the receiver, which advertises only while the ignition is on (docs/power.md).
#include <Arduino.h>
#include <NimBLEDevice.h>

static const char* kServiceUuid = "7a1c0001-5b2e-4c1a-9d3f-0a1b2c3d4e5f";
static const uint32_t ON_MS = 30000;
static const uint32_t OFF_MS = 30000;

static NimBLEAdvertising* adv;
static bool on = false;
static uint32_t since = 0;

static void setAdvertising(bool enable) {
  on = enable;
  since = millis();
  if (enable) {
    adv->start();
  } else {
    adv->stop();
  }
  Serial.printf("[beacon] advertising %s at %lu ms\n", enable ? "ON" : "OFF", (unsigned long)millis());
}

void setup() {
  Serial.begin(115200);
  NimBLEDevice::init("POC-Beacon");
  NimBLEDevice::setPower(ESP_PWR_LVL_P3);
  adv = NimBLEDevice::getAdvertising();
  adv->addServiceUUID(kServiceUuid);
  adv->setScanResponse(true);
  adv->setMinInterval(1600);  // 1.0 s, as the receiver
  adv->setMaxInterval(1680);
  Serial.printf("[beacon] MAC %s\n", NimBLEDevice::getAddress().toString().c_str());
  setAdvertising(true);
}

void loop() {
  const uint32_t limit = on ? ON_MS : OFF_MS;
  if (millis() - since >= limit) setAdvertising(!on);
  delay(100);
}
