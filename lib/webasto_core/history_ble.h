#pragma once
// BLE wire format of the receiver history (pure, no Arduino, host testable). The transport is described
// in ble_profile.h (characteristic BLE_CHR_HISTORY_UUID). All numbers little endian.
//
// Request (Command characteristic): [OP_HISTORY_GET u8][cmdId u8][maxAgeMin u16], 0 = everything.
//
// Every notification on the history characteristic is [kind u8][seq u8][payload]. seq starts at 0 with the
// header and counts up by one per notification (wraps at 256). Oldest sample first.
//   kind 0 header : [ver u8][cmdId u8][total u16][n1min u16][ageT1 u32][ageT2 u32][periodT1 s u8][periodT2 s u8][recBytes u8]
//                   total = records that follow, the first n1min of them come from the flash log (buckets of periodT2,
//                   120 s, and markers, see history_ring.h), the rest are 10 s samples (tier 1). ageT1 = ms since the
//                   newest tier-1 sample was taken. ageT2 = ms since the newest flash bucket of the current run began,
//                   0xFFFFFFFF if the stream has none.
//   kind 1 data   : [Record * k], records as in history_ring.h packRecord (16 bytes), k <= (MTU - 3 - 2) / 16
//   kind 2 end    : [chunks u16 (header and data notifications before this one)][records u16][status u8: 0 ok, 1 cut short]
//
// Timestamps (age relative to the moment the header was built, the PWA subtracts it from its receive time; BLE
// latency of a few hundred ms is ignored):
//   tier 1 record j (0 = oldest of tier 1): age = ageT1 + (n1 - 1 - j) * periodT1
//   flash part: walk backwards from the end. Non-marker records of the current run are buckets, the newest one
//   has age ageT2, each earlier one periodT2 more, until a RunStart marker. Earlier runs are dated by their
//   Anchor markers (epoch of the start of the next bucket of that run); a run without an anchor is undated.
#include <stddef.h>
#include <stdint.h>

#include "history_ring.h"

namespace wh {
namespace hist {

constexpr uint8_t kKindHeader = 0;
constexpr uint8_t kKindData = 1;
constexpr uint8_t kKindEnd = 2;
constexpr size_t kHeaderLen = 2 + 1 + 1 + 2 + 2 + 4 + 4 + 3;  // 19
constexpr size_t kEndLen = 2 + 2 + 2 + 1;                      // 7
constexpr size_t kChunkOverhead = 2;
constexpr size_t kMaxChunk = 244;  // MTU 247 - 3

// Request: returns false for a wrong length / op. cmdId must not be 0.
inline bool decodeHistoryRequest(const uint8_t* d, size_t len, uint8_t opCode, uint8_t& cmdId, uint16_t& maxAgeMin) {
  if (!d || len != 4 || d[0] != opCode || d[1] == 0) return false;
  cmdId = d[1];
  maxAgeMin = (uint16_t)(d[2] | (d[3] << 8));
  return true;
}

inline void put16(uint8_t* o, uint16_t v) { o[0] = (uint8_t)v; o[1] = (uint8_t)(v >> 8); }
inline void put32(uint8_t* o, uint32_t v) { for (int i = 0; i < 4; i++) o[i] = (uint8_t)(v >> (8 * i)); }
inline uint16_t get16(const uint8_t* i) { return (uint16_t)(i[0] | (i[1] << 8)); }
inline uint32_t get32(const uint8_t* i) { return (uint32_t)i[0] | ((uint32_t)i[1] << 8) | ((uint32_t)i[2] << 16) | ((uint32_t)i[3] << 24); }

inline size_t encodeHeader(uint8_t seq, uint8_t cmdId, const Plan& p, uint8_t* o) {
  o[0] = kKindHeader;
  o[1] = seq;
  o[2] = kFormatVersion;
  o[3] = cmdId;
  put16(o + 4, p.total());
  put16(o + 6, p.n2);
  put32(o + 8, p.ageT1Ms);
  put32(o + 12, p.ageT2Ms);
  o[16] = (uint8_t)(kPeriodMs / 1000);
  o[17] = (uint8_t)(kBucketPeriodMs / 1000);
  o[18] = (uint8_t)kRecordBytes;
  return kHeaderLen;
}

// Records that fit into one notification of at most `mtuPayload` bytes (ATT MTU - 3).
inline uint8_t recordsPerChunk(size_t mtuPayload) {
  if (mtuPayload > kMaxChunk) mtuPayload = kMaxChunk;
  if (mtuPayload < kChunkOverhead + kRecordBytes) return 1;
  return (uint8_t)((mtuPayload - kChunkOverhead) / kRecordBytes);
}

inline size_t encodeData(uint8_t seq, const Record* r, uint8_t count, uint8_t* o) {
  o[0] = kKindData;
  o[1] = seq;
  for (uint8_t i = 0; i < count; i++) packRecord(r[i], o + kChunkOverhead + (size_t)i * kRecordBytes);
  return kChunkOverhead + (size_t)count * kRecordBytes;
}

inline size_t encodeEnd(uint8_t seq, uint16_t chunks, uint16_t records, uint8_t status, uint8_t* o) {
  o[0] = kKindEnd;
  o[1] = seq;
  put16(o + 2, chunks);
  put16(o + 4, records);
  o[6] = status;
  return kEndLen;
}

}  // namespace hist
}  // namespace wh
