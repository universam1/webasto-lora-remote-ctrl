#include <Arduino.h>
#include <WiFi.h>
#if defined(V_NIMBLECPP)
#include <NimBLEDevice.h>
class CB : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo&) override { Serial.println(c->getValue().c_str()); }
};
static CB cb;
static NimBLECharacteristic* st;
static void bleStart() {
  NimBLEDevice::init("poc");
  NimBLEDevice::setMTU(247);
  NimBLEServer* s = NimBLEDevice::createServer();
  NimBLEService* v = s->createService("4fafc201-1fb5-459e-8fcc-c5c9c331914b");
  st = v->createCharacteristic("beb5483e-36e1-4688-b7f5-ea07361b26a8", NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  NimBLECharacteristic* cmd = v->createCharacteristic("beb5483e-36e1-4688-b7f5-ea07361b26a9", NIMBLE_PROPERTY::WRITE);
  cmd->setCallbacks(&cb);
  v->start();
  NimBLEAdvertising* a = NimBLEDevice::getAdvertising();
  a->addServiceUUID("4fafc201-1fb5-459e-8fcc-c5c9c331914b");
  a->start();
}
static void bleTick() { st->setValue("x"); st->notify(); }
#elif defined(V_ARD)
#include <BLE.h>
static BLECharacteristic st;
static void bleStart() {
  BLE.begin("poc");
  BLE.setMTU(247);
  BLEServer s = BLE.createServer();
  BLEService v = s.createService(BLEUUID("4fafc201-1fb5-459e-8fcc-c5c9c331914b"));
  st = v.createCharacteristic(BLEUUID("beb5483e-36e1-4688-b7f5-ea07361b26a8"), BLEProperty::Read | BLEProperty::Notify, BLEPermission::ReadOpen);
  BLECharacteristic cmd = v.createCharacteristic(BLEUUID("beb5483e-36e1-4688-b7f5-ea07361b26a9"), BLEProperty::Write, BLEPermission::WriteOpen);
  cmd.onWrite([](BLECharacteristic c, const BLEConnInfo&) { Serial.println(c.getStringValue().c_str()); });
  s.start();
  BLEAdvertising a = BLE.getAdvertising();
  a.addServiceUUID(BLEUUID("4fafc201-1fb5-459e-8fcc-c5c9c331914b"));
  a.start();
}
static void bleTick() { st.setValue("x"); st.notify(); }
#else
static void bleStart() {}
static void bleTick() {}
#endif
void setup() { Serial.begin(115200); WiFi.begin("a", "b"); bleStart(); }
void loop() { bleTick(); delay(1000); }
