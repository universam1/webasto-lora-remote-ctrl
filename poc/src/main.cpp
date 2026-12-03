#include <Arduino.h>
#include <LoRa.h>
#include <U8g2lib.h>
#include <WiFi.h>
#include <Preferences.h>
#include <PubSubClient.h>
#include <ArduinoJson.h>
#include <driver/twai.h>
#include <esp_pm.h>
#include <mbedtls/private/gcm.h>
#include <mbedtls/md.h>
#include <mbedtls/private/pkcs5.h>

void setup() {
  Serial.begin(115200);
  Preferences p; p.begin("poc");
  twai_general_config_t g = TWAI_GENERAL_CONFIG_DEFAULT(GPIO_NUM_32, GPIO_NUM_33, TWAI_MODE_NORMAL);
  twai_driver_install(&g, nullptr, nullptr);
  esp_pm_config_t pm = {240, 40, true};
  esp_pm_configure(&pm);
  LoRa.begin(433175000);
  Serial.println(ESP.getSdkVersion());
}
void loop() { delay(1000); }
