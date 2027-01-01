#pragma once
// BLE application-level authentication, profile v2 (docs/ble.md). Pure: no NimBLE, no
// mbedtls; the primitives come in through Crypto so native tests can run it. android/protocol/src/main/kotlin/webasto/protocol/Handshake.kt
// mirrors these layouts.
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace ble {
namespace auth {

constexpr size_t kKeyLen = 32;      // K, PBKDF2 output
constexpr size_t kSessKeyLen = 16;  // SK, AES-128
constexpr size_t kNonceLen = 16;
constexpr size_t kMacLen = 16;      // truncated HMAC-SHA256
constexpr size_t kTagLen = 16;
constexpr size_t kCtrLen = 4;
constexpr size_t kOverhead = kCtrLen + kTagLen;
constexpr uint32_t kPbkdf2Iter = 20000;
constexpr const char* kSalt = "webasto-ble-v2";
constexpr size_t kMinPassphrase = 12;
constexpr uint32_t kAuthTimeoutMs = 5000;

enum Msg : uint8_t { MsgHello = 1, MsgChallenge = 2, MsgProof = 3, MsgOk = 4, MsgFail = 5, MsgKeyx = 6 };
constexpr size_t kHelloLen = 1 + kNonceLen;
constexpr size_t kChallengeLen = 1 + kNonceLen + kMacLen;
constexpr size_t kProofLen = 1 + kMacLen;
// Setup of the light without a code (docs/ble.md): both sides send [MsgKeyx][P-256 public key, uncompressed].
constexpr size_t kPubLen = 65;
constexpr size_t kKeyxLen = 1 + kPubLen;
constexpr const char* kKeyxSalt = "webasto-prov-ecdh-v1";

enum Dir : uint8_t { ToClient = 0x53, ToServer = 0x43 };
// AAD byte per characteristic (matches the last UUID digit).
enum Chr : uint8_t { ChrInfo = 2, ChrStatus = 3, ChrCommand = 4, ChrResult = 5, ChrHistory = 6, ChrLog = 8 };

struct Crypto {
  // out = HMAC-SHA256(key, a || b || c), full 32 bytes.
  void (*hmac)(const uint8_t* key, size_t keyLen, const uint8_t* a, size_t aLen, const uint8_t* b,
               size_t bLen, const uint8_t* c, size_t cLen, uint8_t out[32]);
  // AES-128-GCM. seal writes ct (len bytes) and tag; open returns false on a bad tag.
  void (*seal)(const uint8_t key[16], const uint8_t iv[12], uint8_t aad, const uint8_t* pt,
               size_t len, uint8_t* ct, uint8_t tag[16]);
  bool (*open)(const uint8_t key[16], const uint8_t iv[12], uint8_t aad, const uint8_t* ct,
               size_t len, const uint8_t tag[16], uint8_t* pt);
};

inline void label(const Crypto& c, const uint8_t k[kKeyLen], const char* lbl, const uint8_t cn[kNonceLen],
                  const uint8_t sn[kNonceLen], uint8_t out[32]) {
  c.hmac(k, kKeyLen, (const uint8_t*)lbl, 4, cn, kNonceLen, sn, kNonceLen, out);
}

// Constant time compare.
inline bool equal(const uint8_t* a, const uint8_t* b, size_t n) {
  uint8_t d = 0;
  for (size_t i = 0; i < n; i++) d |= (uint8_t)(a[i] ^ b[i]);
  return d == 0;
}

inline void buildIv(uint8_t iv[12], uint8_t dir, uint32_t ctr) {
  memset(iv, 0, 12);
  iv[0] = dir;
  iv[8] = (uint8_t)ctr;
  iv[9] = (uint8_t)(ctr >> 8);
  iv[10] = (uint8_t)(ctr >> 16);
  iv[11] = (uint8_t)(ctr >> 24);
}

// Replay check for an incoming frame. `last` is the highest counter accepted so far on this
// direction (0 = none yet). Returns true if `ctr` may be accepted; the caller then stores it.
// Strictly increasing; gaps are fine (a write the client gave up on). A fresh SK per connection
// keeps the counter far from wrapping, so 0xFFFFFFFF simply ends the session.
inline bool acceptCounter(uint32_t last, uint32_t ctr) { return ctr != 0 && ctr > last; }

// One end of a session. Server: tx = ToClient, rx = ToServer; client the other way round.
class Session {
 public:
  // Server side: from HELLO (cn) and the own nonce sn. Fills the CHALLENGE message.
  void serverChallenge(const Crypto& c, const uint8_t k[kKeyLen], const uint8_t cn[kNonceLen],
                       const uint8_t sn[kNonceLen], uint8_t msg[kChallengeLen]) {
    memcpy(cn_, cn, kNonceLen);
    memcpy(sn_, sn, kNonceLen);
    uint8_t m[32];
    label(c, k, "WBS2", cn_, sn_, m);
    msg[0] = MsgChallenge;
    memcpy(msg + 1, sn_, kNonceLen);
    memcpy(msg + 1 + kNonceLen, m, kMacLen);
    challenged_ = true;
  }

  // Server side: checks PROOF. On success the session is authenticated.
  bool serverVerify(const Crypto& c, const uint8_t k[kKeyLen], const uint8_t* msg, size_t len) {
    if (!challenged_ || len != kProofLen || msg[0] != MsgProof) return false;
    uint8_t m[32];
    label(c, k, "WBC2", cn_, sn_, m);
    if (!equal(m, msg + 1, kMacLen)) return false;
    start(c, k, ToClient, ToServer);
    return true;
  }

  // Client side: checks CHALLENGE against the own cn and fills PROOF. False = fake server.
  bool clientProof(const Crypto& c, const uint8_t k[kKeyLen], const uint8_t cn[kNonceLen],
                   const uint8_t* msg, size_t len, uint8_t proof[kProofLen]) {
    if (len != kChallengeLen || msg[0] != MsgChallenge) return false;
    memcpy(cn_, cn, kNonceLen);
    memcpy(sn_, msg + 1, kNonceLen);
    uint8_t m[32];
    label(c, k, "WBS2", cn_, sn_, m);
    if (!equal(m, msg + 1 + kNonceLen, kMacLen)) return false;
    label(c, k, "WBC2", cn_, sn_, m);
    proof[0] = MsgProof;
    memcpy(proof + 1, m, kMacLen);
    start(c, k, ToServer, ToClient);
    return true;
  }

  bool ready() const { return ready_; }

  // Writes [ctr][ct][tag] (len + kOverhead bytes) into out. Returns the frame length.
  size_t seal(const Crypto& c, uint8_t chr, const uint8_t* pt, size_t len, uint8_t* out) {
    const uint32_t ctr = ++txCtr_;
    out[0] = (uint8_t)ctr;
    out[1] = (uint8_t)(ctr >> 8);
    out[2] = (uint8_t)(ctr >> 16);
    out[3] = (uint8_t)(ctr >> 24);
    uint8_t iv[12];
    buildIv(iv, txDir_, ctr);
    c.seal(sk_, iv, chr, pt, len, out + kCtrLen, out + kCtrLen + len);
    return len + kOverhead;
  }

  // Opens a frame into pt (frameLen - kOverhead bytes). Returns the plaintext length or -1.
  int open(const Crypto& c, uint8_t chr, const uint8_t* frame, size_t frameLen, uint8_t* pt) {
    if (!ready_ || frameLen < kOverhead) return -1;
    const uint32_t ctr = (uint32_t)frame[0] | ((uint32_t)frame[1] << 8) | ((uint32_t)frame[2] << 16) |
                         ((uint32_t)frame[3] << 24);
    if (!acceptCounter(rxCtr_, ctr)) return -1;
    const size_t n = frameLen - kOverhead;
    uint8_t iv[12];
    buildIv(iv, rxDir_, ctr);
    if (!c.open(sk_, iv, chr, frame + kCtrLen, n, frame + kCtrLen + n, pt)) return -1;
    rxCtr_ = ctr;
    return (int)n;
  }

  void reset() { *this = Session(); }

 private:
  void start(const Crypto& c, const uint8_t k[kKeyLen], uint8_t tx, uint8_t rx) {
    uint8_t m[32];
    label(c, k, "WBK2", cn_, sn_, m);
    memcpy(sk_, m, kSessKeyLen);
    txDir_ = tx;
    rxDir_ = rx;
    txCtr_ = 0;
    rxCtr_ = 0;
    ready_ = true;
  }

  uint8_t cn_[kNonceLen] = {0};
  uint8_t sn_[kNonceLen] = {0};
  uint8_t sk_[kSessKeyLen] = {0};
  uint32_t txCtr_ = 0;
  uint32_t rxCtr_ = 0;
  uint8_t txDir_ = 0;
  uint8_t rxDir_ = 0;
  bool challenged_ = false;
  bool ready_ = false;
};

}  // namespace auth
}  // namespace ble
