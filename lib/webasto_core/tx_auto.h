#pragma once
// Adaptive LoRa TX power ("Auto"). Pure logic, header only, no Arduino includes.
//
// Sender: every command job starts at a remembered level and goes up one step (+5 dB) with every
// retransmission that got no ACK, 5 -> 10 -> 15 -> 20 dBm, never above the ceiling (build flag
// LORA_TX_POWER_AUTO_MAX). A job that was ACKed at level L makes L the start level of the next job.
// After kAutoStepDownAfter jobs in a row that were ACKed on their first transmission the start level
// drops one step (not below 5 dBm). A job that failed (timeout) sets the start level to the ceiling.
//
// Receiver: follows the level the sender reported in its command (CommandPayload::txDbm), at least
// 5 dBm. Without a sender window (nothing received since boot, or LORA_SENDER_ACTIVE_MS expired) or
// with an unknown level (0) it uses the base level LORA_TX_POWER_DBM.
#include <stdint.h>

#include "tx_power.h"

namespace wh {

constexpr int kAutoStartDbm = 5;
constexpr int kAutoStepDb = 5;
constexpr int kAutoMaxDbmDefault = 20;
constexpr uint8_t kAutoStepDownAfter = 5;  // first-try ACKs in a row before the start level drops a step

// Ceiling from the build flag LORA_TX_POWER_AUTO_MAX, clamped to 5..20.
constexpr int autoCeilingFromFlag(int flagDbm) {
  return flagDbm < kAutoStartDbm ? kAutoStartDbm : (flagDbm > kTxDbmMax ? kTxDbmMax : flagDbm);
}

class TxAutoSender {
 public:
  explicit TxAutoSender(int ceilingDbm = kAutoMaxDbmDefault)
      : ceiling_(autoCeilingFromFlag(ceilingDbm)), start_(kAutoStartDbm) {}

  int ceiling() const { return ceiling_; }
  int startDbm() const { return start_; }
  uint8_t firstTryStreak() const { return streak_; }

  // Level of the transmission with the 0-based index txIndex of the current job (0 = first).
  int levelForTx(uint8_t txIndex) const {
    const int l = start_ + (int)txIndex * kAutoStepDb;
    return l > ceiling_ ? ceiling_ : l;
  }

  // Escalation step of the next transmission of a job. step = step of the previous transmission,
  // heardSincePrevTx = a valid packet from the receiver arrived since it. Silence escalates one step,
  // anything heard keeps the level (the link works, the receiver is only slow).
  static uint8_t nextStep(uint8_t step, bool heardSincePrevTx) {
    return heardSincePrevTx || step == 255 ? step : (uint8_t)(step + 1);
  }

  // The job was ACKed after txCount transmissions, the last one at escalation step `step`.
  void onAckedAtStep(uint8_t txCount, uint8_t step) {
    if (txCount == 0) return;
    if (txCount == 1) {
      onAcked(1);
    } else {
      start_ = levelForTx(step);
      streak_ = 0;
    }
  }

  // The job was ACKed after txCount transmissions (>= 1).
  void onAcked(uint8_t txCount) {
    if (txCount == 0) return;
    if (txCount == 1) {
      if (++streak_ >= kAutoStepDownAfter) {
        start_ = start_ - kAutoStepDb < kAutoStartDbm ? kAutoStartDbm : start_ - kAutoStepDb;
        streak_ = 0;
      }
    } else {
      start_ = levelForTx((uint8_t)(txCount - 1));  // the level that finally got through
      streak_ = 0;
    }
  }

  // The job timed out: the next one starts at the ceiling.
  void onFailed() {
    start_ = ceiling_;
    streak_ = 0;
  }

 private:
  int ceiling_;
  int start_;
  uint8_t streak_ = 0;
};

// Receiver: TX level for the next answer. senderDbm = level from the last valid command (0 = unknown).
inline int receiverFollowDbm(bool senderWindowActive, uint8_t senderDbm, int baseDbm) {
  if (!senderWindowActive || senderDbm == 0 || senderDbm > kTxDbmMax) return clampTxDbm(baseDbm);
  return clampTxDbm(senderDbm < kAutoStartDbm ? kAutoStartDbm : senderDbm);
}

}  // namespace wh
