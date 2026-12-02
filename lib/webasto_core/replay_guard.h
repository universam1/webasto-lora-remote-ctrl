#pragma once
// Replay check for LoRa packets (docs/radio.md, Encryption). Header only, host-testable.
//
// Every packet carries a counter: epoch (the transmitter's boot counter, NVS) << 16 | seq. A packet with a
// valid MAC is accepted only when its counter is above the highest one accepted so far. The same counter
// again is a retransmission of one job (the sender keeps seq on every retry): it counts as a repeat, but
// only within this boot. After a reset the high-water mark comes from NVS and a repeat of it is stale,
// so a recorded last command cannot run a second time after a receiver reboot.
#include <stdint.h>

namespace wh {

class ReplayGuard {
 public:
  enum class Verdict : uint8_t { Fresh, Repeat, Stale };

  // Start value, e.g. the high-water mark stored in NVS (0 = nothing accepted yet).
  void load(uint32_t highWater) {
    hw_ = highWater;
    seenThisBoot_ = false;
  }

  Verdict check(uint32_t counter) const {
    if (counter > hw_) return Verdict::Fresh;
    if (counter == hw_ && seenThisBoot_) return Verdict::Repeat;
    return Verdict::Stale;
  }

  // Call for a Fresh packet that was accepted.
  void accept(uint32_t counter) {
    if (counter <= hw_) return;
    hw_ = counter;
    seenThisBoot_ = true;
  }

  uint32_t highWater() const { return hw_; }

 private:
  uint32_t hw_ = 0;
  bool seenThisBoot_ = false;
};

}  // namespace wh
