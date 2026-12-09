#pragma once
// Cell voltage of the remote control (sender) via the divider on VBAT_ADC_PIN. Not a car battery. Uses the calibrated Arduino reading
// (analogReadMilliVolts applies the eFuse calibration of the chip), smoothed by a low pass.
#include <Arduino.h>

#include "project_config.h"

class BatteryMonitor {
 public:
  void begin() {
    analogSetPinAttenuation(VBAT_ADC_PIN, ADC_11db);
    analogReadMilliVolts(VBAT_ADC_PIN);  // dummy read: the first sample after attach is off
  }

  // Call often; samples every VBAT_UPDATE_INTERVAL_MS.
  void update(uint32_t now) {
    if (sampled_ && (uint32_t)(now - lastMs_) < VBAT_UPDATE_INTERVAL_MS) return;
    sampled_ = true;
    lastMs_ = now;
    const float v = (float)analogReadMilliVolts(VBAT_ADC_PIN) * VBAT_DIVIDER_RATIO * VBAT_CALIBRATION;
    mV_ = (mV_ <= 0.0f) ? v : mV_ * 0.8f + v * 0.2f;
  }

  bool valid() const { return mV_ > 100.0f; }
  uint16_t mV() const { return (uint16_t)mV_; }
  float volts() const { return mV_ / 1000.0f; }

 private:
  float mV_ = 0.0f;
  uint32_t lastMs_ = 0;
  bool sampled_ = false;
};
