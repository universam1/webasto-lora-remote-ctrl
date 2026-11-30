#pragma once
// Reassembly of VW BAP messages from CAN frames (passive listener, no Arduino includes).
// Frame format after MIGINC/BAP_RE docs/protocol/frames.md, verified on one logged RDK message
// only; nothing from a T5. See docs/can-t5-komfort-can.md ("The multi-frame IDs are BAP").
//
//  byte 0 bit 7 clear: single frame, header = d0..d1, data = d2..dlc-1
//  byte 0 = 10CC NNNN, byte 1 = NNNNNNNN: start frame of channel C, 12-bit payload length;
//           d2..d3 BAP header, d4..d7 first payload bytes (length <= 4: the message is complete)
//  byte 0 = 11CC SSSS: continuation, sequence S (0..15), d1..d7 payload (7 bytes)
//  header: byte 0 = 0 OOO LLLL (opcode, LSG high), byte 1 = LL FFFFFF (LSG low, function)
// A passive listener accepts both single and segmented forms. Errors drop the transfer silently.
#include <stdint.h>
#include <string.h>

namespace wh {

struct BapMessage {
  uint32_t canId = 0;
  uint8_t channel = 0;     // 0..3 (single frames: 0)
  uint8_t opcode = 0;      // 0 Set, 1 Get, 2 SetGet, 3 HeartbeatStatus, 4 Status, 5 StatusAck, 6 Ack, 7 Error
  uint8_t lsg = 0;         // logical function group, 6 bits
  uint8_t fct = 0;         // function id, 6 bits
  uint16_t len = 0;        // payload bytes
  uint8_t data[64] = {0};
};

class BapReassembler {
 public:
  static constexpr uint16_t kMaxPayload = 64;  // longer messages are dropped
  static constexpr uint32_t kTimeoutMs = 500;
  static constexpr uint8_t kSlots = 8;          // concurrent (CAN ID, channel) transfers

  // Feeds one frame. Returns true and fills `out` when a message is complete.
  bool feed(uint32_t canId, const uint8_t* d, uint8_t dlc, uint32_t nowMs, BapMessage& out) {
    if (dlc < 2) return false;
    if ((d[0] & 0x80) == 0) {  // single frame
      out = BapMessage();
      out.canId = canId;
      fillHeader(out, d[0], d[1]);
      out.len = (uint16_t)(dlc - 2);
      if (out.len > kMaxPayload) return false;
      memcpy(out.data, d + 2, out.len);
      return true;
    }
    const uint8_t ch = (d[0] >> 4) & 0x03;
    if ((d[0] & 0x40) == 0) return start(canId, ch, d, dlc, nowMs, out);
    return cont(canId, ch, d, dlc, nowMs, out);
  }

  void reset() {
    for (auto& s : slots_) s.active = false;
  }

 private:
  struct Slot {
    bool active = false;
    uint32_t canId = 0;
    uint8_t ch = 0;
    uint8_t seq = 0;
    uint16_t want = 0, have = 0;
    uint8_t h0 = 0, h1 = 0;
    uint32_t lastMs = 0;
    uint8_t buf[kMaxPayload];
  };

  static void fillHeader(BapMessage& m, uint8_t h0, uint8_t h1) {
    m.opcode = (h0 >> 4) & 0x07;
    m.lsg = (uint8_t)(((h0 & 0x0F) << 2) | (h1 >> 6));
    m.fct = h1 & 0x3F;
  }

  Slot* find(uint32_t canId, uint8_t ch) {
    for (auto& s : slots_)
      if (s.active && s.canId == canId && s.ch == ch) return &s;
    return nullptr;
  }

  Slot* acquire(uint32_t canId, uint8_t ch, uint32_t nowMs) {
    if (Slot* s = find(canId, ch)) return s;
    Slot* oldest = &slots_[0];
    for (auto& s : slots_) {
      if (!s.active) return &s;
      if ((uint32_t)(nowMs - s.lastMs) > (uint32_t)(nowMs - oldest->lastMs)) oldest = &s;
    }
    return oldest;
  }

  void emit(const Slot& s, BapMessage& out) {
    out = BapMessage();
    out.canId = s.canId;
    out.channel = s.ch;
    fillHeader(out, s.h0, s.h1);
    out.len = s.want;
    memcpy(out.data, s.buf, s.want);
  }

  bool start(uint32_t canId, uint8_t ch, const uint8_t* d, uint8_t dlc, uint32_t nowMs, BapMessage& out) {
    if (dlc < 4) {  // header missing: drop what was in flight on this channel
      if (Slot* s = find(canId, ch)) s->active = false;
      return false;
    }
    const uint16_t len = (uint16_t)(((d[0] & 0x0F) << 8) | d[1]);
    Slot* s = acquire(canId, ch, nowMs);
    s->active = false;
    if (len > kMaxPayload) return false;
    s->canId = canId;
    s->ch = ch;
    s->h0 = d[2];
    s->h1 = d[3];
    s->want = len;
    s->have = 0;
    s->seq = 0;
    s->lastMs = nowMs;
    const uint8_t avail = (uint8_t)(dlc - 4);
    const uint16_t take = avail < len ? avail : len;
    memcpy(s->buf, d + 4, take);
    s->have = take;
    if (s->have == s->want) {
      emit(*s, out);
      return true;
    }
    if (avail < 4) return false;  // a truncated start frame: reject
    s->active = true;
    return false;
  }

  bool cont(uint32_t canId, uint8_t ch, const uint8_t* d, uint8_t dlc, uint32_t nowMs, BapMessage& out) {
    Slot* s = find(canId, ch);
    if (!s) return false;  // continuation without a start: ignored
    if ((uint32_t)(nowMs - s->lastMs) > kTimeoutMs || (d[0] & 0x0F) != s->seq || dlc < 2) {
      s->active = false;  // timeout or wrong sequence: abandon, no resync
      return false;
    }
    s->lastMs = nowMs;
    s->seq = (uint8_t)((s->seq + 1) & 0x0F);
    const uint16_t need = (uint16_t)(s->want - s->have);
    const uint8_t avail = (uint8_t)(dlc - 1);
    if (avail < need && avail < 7) {  // truncated frame in the middle: reject
      s->active = false;
      return false;
    }
    const uint16_t take = avail < need ? avail : need;
    memcpy(s->buf + s->have, d + 1, take);
    s->have = (uint16_t)(s->have + take);
    if (s->have < s->want) return false;
    s->active = false;
    emit(*s, out);
    return true;
  }

  Slot slots_[kSlots];
};

}  // namespace wh
