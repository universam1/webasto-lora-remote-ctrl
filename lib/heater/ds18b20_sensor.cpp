#include "ds18b20_sensor.h"

namespace {
constexpr uint8_t kSkipRom = 0xCC;
constexpr uint8_t kConvertT = 0x44;
constexpr uint8_t kReadScratchpad = 0xBE;
}  // namespace

Ds18b20::Ds18b20() : ow_(DS18B20_PIN) {}

void Ds18b20::begin() { began_ = true; }

// Single sensor on the bus: address it with SKIP ROM. The scratchpad CRC is ignored (clones).
bool Ds18b20::readScratchpad(float& c) {
  if (!ow_.reset()) return false;  // no presence pulse
  ow_.write(kSkipRom);
  ow_.write(kReadScratchpad);
  uint8_t sp[9];
  uint8_t ones = 0, zeros = 0;
  for (uint8_t& b : sp) {
    b = ow_.read();
    if (b == 0xFF) ones++;
    if (b == 0x00) zeros++;
  }
  if (ones == 9 || zeros == 9) return false;  // floating or shorted bus
  c = (int16_t)((sp[1] << 8) | sp[0]) / 16.0f;
  return true;
}

void Ds18b20::step(uint32_t now) {
  if (!began_) begin();

  if (state_ == State::Idle) {
    if (!everStarted_ || (uint32_t)(now - lastStart_) >= kPeriodMs) {
      lastStart_ = now;
      everStarted_ = true;
      if (ow_.reset()) {
        ow_.write(kSkipRom);
        ow_.write(kConvertT);  // returns at once, the conversion runs in the sensor
        state_ = State::Converting;
      } else {
        filter_.addFailure(now);
      }
    }
  } else if ((uint32_t)(now - lastStart_) >= kConversionMs) {
    float c;
    if (readScratchpad(c)) filter_.addSample(c, now);  // rejects 85 and out of range
    else filter_.addFailure(now);
    state_ = State::Idle;
  }

  valid_ = filter_.valid(now);
  temp_dC_ = valid_ ? filter_.temp_dC() : INT16_MIN;
}
