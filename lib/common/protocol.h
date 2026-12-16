#pragma once

#if __has_include(<Arduino.h>)
#include <Arduino.h>
#include "encryption.h"
#define PROTO_HAS_CRYPTO 1
#else
// Host build (native unit tests): packet layout and the replay counter only, no AES.
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#define PROTO_HAS_CRYPTO 0
#endif

namespace proto {

// Protocol v7 magic byte (fused magic + version)
// 0x37 = ASCII '7' = Protocol v7 (v6 -> v7: header epoch, 4 byte AES-CMAC instead of the CRC-16). A board
// with the other version rejects every packet, so sender and receiver must be flashed together.
static constexpr uint8_t kMagicVersion = 0x37;  // 'WLR7'
// Truncated AES-CMAC at the end of every packet (docs/radio.md, Encryption).
static constexpr size_t kMacLen = 4;

enum class MsgType : uint8_t {
  Command = 1,
  Status = 2,
  Ack = 3,
  Ping = 4,  // Range test, sender -> receiver, no payload (header seq: sender counter, shared with commands)
  Pong = 5,  // Range test, receiver -> sender, answers a Ping (header seq: receiver counter, shared with status)
};

enum class CommandKind : uint8_t {
  Stop = 1,
  Start = 2,
  RunMinutes = 3,
  QueryStatus = 4,  // Request a status poll without starting the heater
  ClimateSet = 5,   // Enable climate control: targetC (10..24), minutes = session duration (10..480)
  ClimateOff = 6,   // Disable climate control (does not stop the heater)
  QueryWake = 7,    // Like QueryStatus, and the receiver wakes the vehicle bus for fresh values (a person asked)
};

enum class HeaterState : uint8_t {
  Unknown = 0,
  Off = 1,
  Running = 2,
  Error = 3,
};

#pragma pack(push, 1)
struct PacketHeader {
  uint8_t magic_version;  // kMagicVersion (fused magic + version)
  MsgType type;
  uint8_t src;
  uint8_t dst;
  uint16_t seq;
  uint16_t epoch;  // boot counter of the transmitter (NVS), set by LoRaLink::send()
  // Total: 8 bytes
};

struct CommandPayload {
  CommandKind kind;
  uint8_t targetC;   // ClimateSet: 10..24, otherwise 0
  uint16_t minutes;  // ClimateSet: session duration 10..480; RunMinutes/Start: 1..480 (CAN ignores); else 0
  uint8_t txDbm;     // LoRa TX power the sender used for THIS transmission (2..20); 0 = unknown / fixed legacy.
                     // The receiver answers at this level (TX power Auto, lib/webasto_core/tx_auto.h).
};

// Status v5, 19 bytes, little endian. Field encoding and the golden vectors live in
// lib/webasto_core/status_codec.h and android/protocol/src/test/resources/vectors.json.
struct StatusPayload {
  uint8_t flags;         // b0-2 phase, b3 bus awake, b4 climate active, b5 interior valid, b6 transport healthy, b7 ignition on
  uint8_t errClimate;    // b0-3 error code (0..6 heater, 8 not adopted, 9 unsupported, 10 no bus), b4 error stored, b5 state assumed,
                         // b6 auxiliary heater (Zuheizer) run, not started by us or the roof unit; older receivers send 0
  uint8_t climateStatus; // wh::ClimateStatus
  int8_t lastRssiDbm;    // overwritten by the sender with its own receive value
  int8_t lastSnrDb;
  uint16_t lastCmdSeq;   // ACK correlation: a status whose lastCmdSeq equals the command seq is the ACK
  uint8_t powerRaw;      // W = raw * 20.7, l/h = raw * 2.41 / 1000
  uint16_t fuelUsedMl;
  uint8_t coolantRaw;    // 0.75 * x - 48 degC, 0xFF unknown
  int16_t interior_dC;   // 0.1 degC, INT16_MIN unknown
  uint8_t outsideRaw;    // x / 2 - 50 degC, 0xFF unknown
  uint8_t starterRaw;    // starter battery, x * 0.05 + 5 V, 0 unknown
  uint8_t odometer_km[3];  // u24 little endian, 0xFFFFFF unknown
  uint8_t climateTargetC;  // 10..24, 0 unknown
};

// Range test answer. The header seq of a Pong comes from the receiver's own counter (shared with the
// status packets), so the AES-CTR nonce (seq, src, dst) is never reused; the ping seq travels inside.
struct PongPayload {
  uint16_t pingSeq;  // header seq of the ping that is answered
  int8_t rssiDbm;    // RSSI of that ping as seen by the receiver (uplink)
  int8_t snrDb;      // SNR of that ping as seen by the receiver (uplink)
};

static_assert(sizeof(StatusPayload) == 19, "StatusPayload v5 must be 19 bytes");
static_assert(sizeof(PongPayload) == 4, "PongPayload must be 4 bytes");
static_assert(sizeof(CommandPayload) == 5, "CommandPayload v6 must be 5 bytes");

// Packet structure with variable-length payload support
// Actual wire format: header (8 bytes) + payload (N bytes) + mac (4 bytes)
// The union below is used for in-memory representation only.
// For serialization, use getPayloadSize() and serialize manually.
struct Packet {
  PacketHeader h;
  union {
    CommandPayload cmd;
    StatusPayload status;
    PongPayload pong;
    uint8_t raw[32];  // Max payload size
  } p;
  uint8_t mac[kMacLen];
};
#pragma pack(pop)

// Get actual payload size in bytes based on message type
inline size_t getPayloadSize(const Packet& pkt) {
  switch (pkt.h.type) {
    case MsgType::Command:
      return sizeof(CommandPayload);  // 5 bytes, 17 bytes on air
    case MsgType::Status:
      return sizeof(StatusPayload);   // 19 bytes
    case MsgType::Ack:
      return 0;  // No payload
    case MsgType::Ping:
      return 0;  // 12 bytes on air
    case MsgType::Pong:
      return sizeof(PongPayload);  // 4 bytes, 16 bytes on air
    default:
      return 0;
  }
}

// Get total wire packet size (header + payload + mac)
inline size_t getWirePacketSize(const Packet& pkt) {
  return sizeof(PacketHeader) + getPayloadSize(pkt) + kMacLen;
}

// Wire size for a payload size, for the airtime helpers.
constexpr size_t wireSizeFor(size_t payloadBytes) { return sizeof(PacketHeader) + payloadBytes + kMacLen; }

// Replay counter of a packet: epoch (boot counter) in the upper half, seq in the lower one.
inline uint32_t counterOf(const PacketHeader& h) { return ((uint32_t)h.epoch << 16) | h.seq; }

#if PROTO_HAS_CRYPTO
// Encrypt the payload (AES-128-CTR, nonce from epoch, seq, src, dst), then append the MAC over header and
// ciphertext (encrypt-then-MAC). Call after h.epoch is set. false = mbedTLS error, do not send.
inline bool sealPacket(Packet& pkt) {
  uint8_t ct[32];
  crypto::AES128CTR::encryptPayload(pkt.p.raw, ct, counterOf(pkt.h), pkt.h.src, pkt.h.dst);
  memcpy(pkt.p.raw, ct, sizeof(ct));
  return crypto::AES128CTR::mac(reinterpret_cast<const uint8_t*>(&pkt.h), sizeof(pkt.h), pkt.p.raw,
                                getPayloadSize(pkt), pkt.mac);
}

// Check magic and MAC, then decrypt in place. false = wrong version, wrong key or tampered: drop it.
inline bool openPacket(Packet& pkt) {
  if (pkt.h.magic_version != kMagicVersion) return false;
  uint8_t want[kMacLen];
  if (!crypto::AES128CTR::mac(reinterpret_cast<const uint8_t*>(&pkt.h), sizeof(pkt.h), pkt.p.raw,
                              getPayloadSize(pkt), want))
    return false;
  uint8_t diff = 0;
  for (size_t i = 0; i < kMacLen; i++) diff |= want[i] ^ pkt.mac[i];
  if (diff) return false;
  uint8_t pt[32];
  crypto::AES128CTR::decryptPayload(pkt.p.raw, pt, counterOf(pkt.h), pkt.h.src, pkt.h.dst);
  memcpy(pkt.p.raw, pt, sizeof(pt));
  return true;
}
#endif  // PROTO_HAS_CRYPTO

} // namespace proto
