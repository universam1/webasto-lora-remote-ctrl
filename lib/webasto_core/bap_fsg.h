#pragma once
// Test FSG for the BAP LSG 0x2B (UHV_SecondaryDisplay, "phone text on the cluster"). Pure logic,
// no Arduino includes. EXPERIMENT: every message is built from the BAP_RE documentation
// (github.com/MIGINC/BAP_RE, docs/lsg/0x2b-secondary-display), which was tested on a Passat B7
// cluster on a bench. Nothing here was ever run against a T5.2 cluster. Bench use only: see
// docs/can-t5-komfort-can.md, "Experiment: display in the cluster through BAP".
//
// The FSG owns the content (this class), the cluster draws it. CAN IDs (PQ): FSG -> cluster 0x66F,
// cluster -> FSG 0x67C, steering wheel keys on plain CAN 0x5C1. All three are public members
// because the T5 may differ.
//
// Usage: begin(now), then call onFrame() for every received frame and poll() in a fast loop; every
// frame poll() returns has to be sent on txId. poll() spaces frames by frameGapMs.
#include <stdint.h>
#include <string.h>

#include "bap_reassembly.h"

namespace wh {

struct BapCan {
  uint32_t id = 0;
  uint8_t d[8] = {0};
  uint8_t dlc = 0;
};

namespace bap {

constexpr uint8_t kLsg = 0x2B;

// Property opcodes (arrays use the same numbers: 1 = GetArray, 4 = StatusArray).
enum Op : uint8_t { OpSet = 0, OpGet = 1, OpSetGet = 2, OpHeartbeat = 3, OpStatus = 4 };

enum Fct : uint8_t {
  FctGetAll = 0x01,
  FctConfig = 0x02,
  FctFunctionList = 0x03,
  FctHeartbeat = 0x04,
  FctOperationState = 0x0F,
  FctAsgCapabilities = 0x10,
  FctAsgConfig = 0x11,
  FctMflBlocks = 0x12,
  FctFrameStatus = 0x13,
  FctFrameData = 0x14,
  FctFrameDataAck = 0x15,
  FctScrollBar = 0x16,
  FctLsgStatus = 0x17,
};

enum Key : uint8_t { KeyNone = 0, KeyUp, KeyDown, KeyLeft, KeyRight, KeyOk, KeyBack };

// Steering wheel codes on 0x5C1 (Passat B7 log). The T5 stalk / cruise control keys are unknown.
inline Key keyFromCode(uint8_t c) {
  switch (c) {
    case 0x22: return KeyUp;
    case 0x23: return KeyDown;
    case 0x09: return KeyLeft;
    case 0x0A: return KeyRight;
    case 0x28: return KeyOk;
    case 0x29: return KeyBack;
    default: return KeyNone;
  }
}

// Cell types and attribute bits (constants.md of the 0x2B page).
constexpr uint8_t kTypeString = 0x00;
constexpr uint8_t kTypeMenuItem = 0x04;
constexpr uint8_t kTypeCheckBox = 0x05;
constexpr uint8_t kTypeRadio = 0x06;
constexpr uint8_t kTypeSubMenu = 0x08;
constexpr uint8_t kAttrVisible = 0x80;
constexpr uint8_t kAttrActivated = 0x08;
constexpr uint8_t kAttrSelected = 0x04;
constexpr uint8_t kAttrFocused = 0x02;
constexpr uint8_t kAttrSelectable = 0x01;

}  // namespace bap

struct BapCell {
  uint8_t type = bap::kTypeString;
  uint8_t attr = bap::kAttrVisible;
  char text[32] = {0};  // ASCII; the cluster takes UTF-8, up to 93 bytes
  void set(uint8_t t, uint8_t a, const char* s) {
    type = t;
    attr = a;
    strncpy(text, s, sizeof(text) - 1);
    text[sizeof(text) - 1] = 0;
  }
};

class BapFsg {
 public:
  static constexpr uint8_t kMaxCells = 12;     // per frame
  static constexpr uint8_t kCellsPerMsg = 7;   // most seen in a car log
  typedef void (*EventFn)(const char* what, uint32_t a, uint32_t b);

  uint32_t txId = 0x66F;   // FSG -> cluster
  uint32_t rxId = 0x67C;   // cluster -> FSG
  uint32_t keyId = 0x5C1;  // steering wheel keys, plain CAN (T5: stalk / cruise control keys unknown)
  uint8_t keyByte = 0;     // data byte that holds the key code
  // Codes for up, down, left, right, ok, back (Passat B7 steering wheel; set them for the T5 keys).
  uint8_t keyCodes[6] = {0x22, 0x23, 0x09, 0x0A, 0x28, 0x29};
  uint8_t pageFrame = 7;   // frame the cluster shows as the phone page
  uint8_t statusAllTail = 4;   // bytes after the known properties: the car log has 44 in total
  uint32_t heartbeatMs = 1000;
  uint32_t frameGapMs = 25;
  EventFn onEvent = nullptr;

  struct Stats {
    uint32_t rxMsgs = 0, txFrames = 0, dropped = 0, acks = 0, keys = 0, unknownFrameStatus = 0;
  } stats;

  void begin(uint32_t now) {
    now_ = now;
    reset();
    running_ = true;
    queueConfigReset();
    dirty_ = true;  // screens are pushed right after start-up, also before the page is opened
  }

  void stop() {
    running_ = false;
    head_ = tail_ = 0;
  }
  bool running() const { return running_; }
  bool pageVisible() const { return visible_; }
  uint8_t lastAckedFrame() const { return ackFrame_; }
  uint8_t clusterLsgStatus() const { return asgLsgStatus_; }

  // Replaces the content of the page frame; the screen is sent again.
  void setCells(const BapCell* c, uint8_t n) {
    if (n > kMaxCells) n = kMaxCells;
    for (uint8_t i = 0; i < n; i++) cells_[i] = c[i];
    nCells_ = n;
    dirty_ = true;
  }
  void setListTop(uint8_t t) { listTop_ = t; }
  void resend() { dirty_ = true; }
  // Test input without a physical key (text console).
  void injectKey(bap::Key k) {
    pendingKey_ = k;
    stats.keys++;
  }

  bap::Key takeKey() {
    const bap::Key k = pendingKey_;
    pendingKey_ = bap::KeyNone;
    return k;
  }

  // Feed every received CAN frame (11 bit IDs).
  void onFrame(uint32_t id, const uint8_t* d, uint8_t dlc, uint32_t now) {
    now_ = now;
    if (id == keyId) {
      keyFrame(d, dlc);
      return;
    }
    if (!running_ || id != rxId) return;
    BapMessage m;
    if (!rx_.feed(id, d, dlc, now, m)) return;
    if (m.lsg != bap::kLsg) return;
    handle(m);
  }

  // Returns true when `out` has to be sent now. Call often (every loop).
  bool poll(uint32_t now, BapCan& out) {
    now_ = now;
    if (running_) service();
    if (head_ == tail_) return false;
    if (everTx_ && (uint32_t)(now - lastFrameMs_) < frameGapMs) return false;
    const Item& it = q_[head_];
    out.id = txId;
    out.dlc = it.dlc;
    memcpy(out.d, it.d, 8);
    head_ = (uint8_t)((head_ + 1) % kQ);
    lastFrameMs_ = now;
    everTx_ = true;
    stats.txFrames++;
    return true;
  }

  uint8_t queued() const { return (uint8_t)((tail_ + kQ - head_) % kQ); }

  // Answer to a FrameStatus write of the cluster (6 bytes in, 6 bytes out). Rules inferred from
  // six transitions of one car log; everything else is answered with "no frame" and counted.
  void frameStatusReply(const uint8_t c[6], uint8_t out[6]) {
    const uint8_t frame = c[0], asg = c[4];
    memset(out, 0, 6);
    out[0] = 0xFF;
    if (frame == 0x00 && c[2] == 0xFF) {  // connect
      out[0] = 0x00;
      out[2] = 0xFF;
    } else if (asg == 0x03) {  // cluster asks for a frame to be visible: accept, our page
      out[0] = pageFrame;
      out[4] = 0x03;
      out[5] = 0x02;
    } else if (asg == 0x01) {  // made visible: it has the focus
      out[0] = frame;
      out[2] = frame;
      out[3] = c[3];
      out[4] = 0x01;
      out[5] = 0x01;
    } else if (asg == 0x00) {  // made invisible
      if (frame == pageFrame) out[0] = frame;
    } else {
      stats.unknownFrameStatus++;
      event("unknown-frame-status", c[0], c[4]);
    }
  }

 private:
  struct Item {
    uint8_t d[8];
    uint8_t dlc;
  };
  static constexpr uint8_t kQ = 96;

  void event(const char* w, uint32_t a, uint32_t b) {
    if (onEvent) onEvent(w, a, b);
  }

  void reset() {
    head_ = tail_ = 0;
    rx_.reset();
    memset(asgCap_, 0, sizeof(asgCap_));
    asgCfg_[0] = 1;
    asgCfg_[1] = 1;
    memset(mfl_, 0, sizeof(mfl_));
    memset(frameStatus_, 0, sizeof(frameStatus_));
    frameStatus_[0] = 0xFF;
    ackFrame_ = 0;
    asgLsgStatus_ = 0;
    visible_ = false;
    hbIdx_ = 0;
    screenPos_ = 0;
    sending_ = false;
    pendingKey_ = bap::KeyNone;
    pressed_ = 0;
    everTx_ = false;
    lastMsgMs_ = now_;
  }

  // ---- queue ----
  uint8_t freeSlots() const { return (uint8_t)((head_ + kQ - tail_ - 1) % kQ); }

  void qpush(const uint8_t* d, uint8_t dlc) {
    Item& it = q_[tail_];
    memset(it.d, 0, 8);
    memcpy(it.d, d, dlc);
    it.dlc = dlc;
    tail_ = (uint8_t)((tail_ + 1) % kQ);
  }

  uint8_t framesFor(uint16_t len, bool seg) const {
    if (!seg) return 1;
    const uint16_t rest = len > 4 ? (uint16_t)(len - 4) : 0;
    return (uint8_t)(1 + (rest + 6) / 7);
  }

  // One BAP message. Segmentation is a property of the function, not of the length.
  bool send(uint8_t op, uint8_t fct, const uint8_t* p, uint16_t len, bool seg) {
    const uint8_t h0 = (uint8_t)((op << 4) | (bap::kLsg >> 2));
    const uint8_t h1 = (uint8_t)(((bap::kLsg & 3) << 6) | fct);
    uint8_t f[8] = {0};
    if (!seg) {
      if (len > 6 || freeSlots() < 1) {
        stats.dropped++;
        return false;
      }
      f[0] = h0;
      f[1] = h1;
      if (len) memcpy(f + 2, p, len);
      qpush(f, (uint8_t)(2 + len));
    } else {
      if (len > 4095 || freeSlots() < framesFor(len, true)) {
        stats.dropped++;
        return false;
      }
      f[0] = (uint8_t)(0x80 | ((len >> 8) & 0x0F));  // channel 0
      f[1] = (uint8_t)(len & 0xFF);
      f[2] = h0;
      f[3] = h1;
      const uint8_t first = len < 4 ? (uint8_t)len : 4;
      if (first) memcpy(f + 4, p, first);
      qpush(f, (uint8_t)(4 + first));
      uint16_t off = first;
      uint8_t seq = 0;
      while (off < len) {
        const uint8_t n = (uint8_t)((len - off) < 7 ? (len - off) : 7);
        f[0] = (uint8_t)(0xC0 | (seq & 0x0F));
        memcpy(f + 1, p + off, n);
        qpush(f, (uint8_t)(1 + n));
        off = (uint16_t)(off + n);
        seq++;
      }
    }
    lastMsgMs_ = now_;
    return true;
  }

  // ---- properties ----
  uint8_t propLen(uint8_t fct) const {
    switch (fct) {
      case bap::FctConfig: return 6;
      case bap::FctFunctionList: return 8;
      case bap::FctHeartbeat: return 1;
      case bap::FctOperationState: return 1;
      case bap::FctAsgCapabilities: return 2;
      case bap::FctAsgConfig: return 2;
      case bap::FctMflBlocks: return 8;
      case bap::FctFrameStatus: return 6;
      case bap::FctFrameDataAck: return 1;
      case bap::FctScrollBar: return 4;
      case bap::FctLsgStatus: return 1;
      default: return 0;
    }
  }
  uint8_t* propPtr(uint8_t fct) {
    switch (fct) {
      case bap::FctConfig: return cfg_;
      case bap::FctFunctionList: return funcList_;
      case bap::FctHeartbeat: return &hb_;
      case bap::FctOperationState: return &opState_;
      case bap::FctAsgCapabilities: return asgCap_;
      case bap::FctAsgConfig: return asgCfg_;
      case bap::FctMflBlocks: return mfl_;
      case bap::FctFrameStatus: return frameStatus_;
      case bap::FctFrameDataAck: return &ackOut_;
      case bap::FctScrollBar: return scroll_;
      case bap::FctLsgStatus: return &lsgOut_;
      default: return nullptr;
    }
  }
  static bool segmented(uint8_t fct) {
    return fct == bap::FctGetAll || fct == bap::FctFunctionList || fct == bap::FctMflBlocks ||
           fct == bap::FctFrameData;
  }

  bool sendProp(uint8_t op, uint8_t fct) {
    const uint8_t n = propLen(fct);
    uint8_t* p = propPtr(fct);
    if (!p) return false;
    return send(op, fct, p, n, segmented(fct));
  }

  static const uint8_t* order(uint8_t& n) {
    static const uint8_t kOrder[] = {bap::FctConfig,        bap::FctFunctionList, bap::FctHeartbeat,
                                     bap::FctOperationState, bap::FctAsgCapabilities,
                                     bap::FctAsgConfig,     bap::FctMflBlocks,    bap::FctFrameStatus,
                                     bap::FctFrameDataAck,  bap::FctScrollBar,    bap::FctLsgStatus};
    n = (uint8_t)sizeof(kOrder);
    return kOrder;
  }

  void queueConfigReset() { send(bap::OpSet, bap::FctConfig, cfg_, 6, false); }

  void sendStatusAll() {
    uint8_t buf[64];
    uint8_t len = 0, n = 0;
    const uint8_t* o = order(n);
    for (uint8_t i = 0; i < n; i++) {
      const uint8_t l = propLen(o[i]);
      memcpy(buf + len, propPtr(o[i]), l);
      len = (uint8_t)(len + l);
    }
    const uint8_t tail = statusAllTail > 16 ? 16 : statusAllTail;
    memset(buf + len, 0, tail);
    len = (uint8_t)(len + tail);
    send(bap::OpStatus, bap::FctGetAll, buf, len, true);
    event("status-all", len, 0);
  }

  // ---- screen ----
  bool sendChunk(uint8_t start, uint8_t count) {
    uint8_t buf[6 + kCellsPerMsg * (4 + 31)];
    uint16_t len = 0;
    buf[len++] = pageFrame;
    buf[len++] = listTop_;
    buf[len++] = 0;     // no list operation
    buf[len++] = 0x47;  // transmitPos, name + type + attr
    buf[len++] = start;
    buf[len++] = count;
    for (uint8_t i = 0; i < count; i++) {
      const BapCell& c = cells_[start + i];
      const uint8_t tl = (uint8_t)strlen(c.text);
      buf[len++] = (uint8_t)(start + i);
      buf[len++] = c.type;
      buf[len++] = c.attr;
      buf[len++] = tl;
      memcpy(buf + len, c.text, tl);
      len = (uint16_t)(len + tl);
    }
    return send(bap::OpStatus, bap::FctFrameData, buf, len, true);
  }

  void serviceScreen() {
    if (!dirty_ && !sending_) return;
    if (!sending_) {
      sending_ = true;
      screenPos_ = 0;
      dirty_ = false;
    }
    if (freeSlots() < 40) return;  // one chunk is at most 37 frames
    uint8_t count = (uint8_t)(nCells_ - screenPos_);
    if (count > kCellsPerMsg) count = kCellsPerMsg;
    if (!sendChunk(screenPos_, count)) return;
    screenPos_ = (uint8_t)(screenPos_ + count);
    if (screenPos_ >= nCells_) sending_ = false;
    event("frame-data", pageFrame, nCells_);
  }

  void service() {
    serviceScreen();
    if (queued() == 0 && (uint32_t)(now_ - lastMsgMs_) >= heartbeatMs) {
      uint8_t n = 0;
      const uint8_t* o = order(n);
      sendProp(bap::OpHeartbeat, o[hbIdx_ % n]);
      hbIdx_ = (uint8_t)((hbIdx_ + 1) % n);
    }
  }

  // ---- incoming ----
  void keyFrame(const uint8_t* d, uint8_t dlc) {
    if (dlc <= keyByte) return;
    const uint8_t code = d[keyByte];
    if (code == 0) {
      pressed_ = 0;
      return;
    }
    if (code == pressed_) return;  // held: the key repeats the frame
    pressed_ = code;
    for (uint8_t i = 0; i < 6; i++) {
      if (keyCodes[i] == code) {
        pendingKey_ = (bap::Key)(i + 1);
        stats.keys++;
        event("key", code, pendingKey_);
        return;
      }
    }
    event("unmapped-key", code, 0);
  }

  void handle(const BapMessage& m) {
    stats.rxMsgs++;
    event("rx", (uint32_t)((m.opcode << 8) | m.fct), m.len);
    const uint8_t op = m.opcode, fct = m.fct;
    const bool write = op == bap::OpSet || op == bap::OpSetGet;
    switch (fct) {
      case bap::FctGetAll:
        if (op == bap::OpGet) sendStatusAll();
        break;
      case bap::FctConfig:
      case bap::FctFunctionList:
      case bap::FctHeartbeat:
      case bap::FctOperationState:
      case bap::FctScrollBar:
        if (op == bap::OpGet) sendProp(bap::OpStatus, fct);
        break;
      case bap::FctAsgCapabilities:
      case bap::FctAsgConfig:
      case bap::FctMflBlocks: {
        const uint8_t n = propLen(fct);
        if (write && m.len >= n) {
          memcpy(propPtr(fct), m.data, n);
          sendProp(bap::OpStatus, fct);  // echoed
        } else if (op == bap::OpGet) {
          sendProp(bap::OpStatus, fct);
        }
        break;
      }
      case bap::FctFrameStatus:
        if (write && m.len >= 6) {
          uint8_t reply[6];
          frameStatusReply(m.data, reply);
          const uint8_t frame = m.data[0], asg = m.data[4];
          if (asg == 0x03 || (asg == 0x01 && frame == pageFrame)) {
            visible_ = asg == 0x01;
            dirty_ = true;  // (re)send the page, it is cheap
          } else if (asg == 0x00 && frame == pageFrame) {
            visible_ = false;
          }
          memcpy(frameStatus_, reply, 6);
          sendProp(bap::OpStatus, fct);  // not an echo
        } else if (op == bap::OpGet) {
          sendProp(bap::OpStatus, fct);
        }
        break;
      case bap::FctFrameData:
        if (op == bap::OpGet) {
          const uint8_t frame = m.len > 0 ? m.data[0] : pageFrame;
          if (frame == pageFrame) {
            dirty_ = true;
          } else {  // not ours: an empty array is accepted by the cluster
            const uint8_t empty[6] = {frame, 0, 0, 0x47, 0, 0};
            send(bap::OpStatus, bap::FctFrameData, empty, 6, true);
          }
        }
        break;
      case bap::FctFrameDataAck:
        if (op == bap::OpSet && m.len >= 1) {
          ackFrame_ = m.data[0];
          stats.acks++;
        }
        break;
      case bap::FctLsgStatus:
        if (op == bap::OpSet && m.len >= 1) asgLsgStatus_ = m.data[0];
        else if (op == bap::OpGet) sendProp(bap::OpStatus, fct);
        break;
      default:
        break;
    }
  }

  // state
  bool running_ = false;
  bool everTx_ = false;
  uint32_t now_ = 0, lastFrameMs_ = 0, lastMsgMs_ = 0;
  Item q_[kQ];
  uint8_t head_ = 0, tail_ = 0;
  BapReassembler rx_;

  // our properties
  uint8_t cfg_[6] = {0x03, 0x00, 0x2B, 0x00, 0x03, 0x01};        // BAP 3.0, DF 3.1 (car log)
  uint8_t funcList_[8] = {0x78, 0x01, 0xFF, 0, 0, 0, 0, 0};       // 0x01-0x04, 0x0F, 0x10-0x17
  uint8_t hb_ = 0x0A;          // from the rear view camera log (1 s); not logged for 0x2B
  uint8_t opState_ = 0x02;     // from the rear view camera log; guess
  uint8_t asgCap_[2];
  uint8_t asgCfg_[2];
  uint8_t mfl_[8];
  uint8_t frameStatus_[6];
  uint8_t ackOut_ = 0;
  uint8_t scroll_[4] = {0, 0, 0, 0};
  uint8_t lsgOut_ = 1;

  // cluster side
  uint8_t ackFrame_ = 0, asgLsgStatus_ = 0;
  bool visible_ = false;
  bap::Key pendingKey_ = bap::KeyNone;
  uint8_t pressed_ = 0;

  // screen
  BapCell cells_[kMaxCells];
  uint8_t nCells_ = 0, listTop_ = 0, screenPos_ = 0;
  bool dirty_ = false, sending_ = false;
  uint8_t hbIdx_ = 0;
};

}  // namespace wh
