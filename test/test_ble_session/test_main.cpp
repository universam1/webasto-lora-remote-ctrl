#include <unity.h>
#include <string.h>

#include "../../lib/webasto_core/ble_session.h"

using namespace ble::auth;

void setUp() {}
void tearDown() {}

// Toy primitives: deterministic and key dependent, enough to test the protocol logic. The real
// HMAC / GCM come from mbedtls (firmware) and the Android app (checked against the same vectors).
static void fakeHmac(const uint8_t* key, size_t keyLen, const uint8_t* a, size_t aLen, const uint8_t* b,
                     size_t bLen, const uint8_t* c, size_t cLen, uint8_t out[32]) {
  uint32_t h = 2166136261u;
  auto mix = [&](const uint8_t* p, size_t n) {
    for (size_t i = 0; i < n; i++) h = (h ^ p[i]) * 16777619u;
  };
  mix(key, keyLen);
  mix(a, aLen);
  mix(b, bLen);
  mix(c, cLen);
  for (int i = 0; i < 32; i++) {
    h = (h ^ (uint32_t)i) * 16777619u;
    out[i] = (uint8_t)(h >> 24);
  }
}

static void tagOf(const uint8_t key[16], const uint8_t iv[12], uint8_t aad, const uint8_t* ct, size_t len,
                  uint8_t tag[16]) {
  uint8_t full[32];
  uint8_t ad[13];
  memcpy(ad, iv, 12);
  ad[12] = aad;
  fakeHmac(key, 16, ad, 13, ct, len, nullptr, 0, full);
  memcpy(tag, full, 16);
}

static void fakeSeal(const uint8_t key[16], const uint8_t iv[12], uint8_t aad, const uint8_t* pt, size_t len,
                     uint8_t* ct, uint8_t tag[16]) {
  for (size_t i = 0; i < len; i++) ct[i] = (uint8_t)(pt[i] ^ key[i % 16] ^ iv[11 - (i % 4)] ^ iv[0]);
  tagOf(key, iv, aad, ct, len, tag);
}

static bool fakeOpen(const uint8_t key[16], const uint8_t iv[12], uint8_t aad, const uint8_t* ct, size_t len,
                     const uint8_t tag[16], uint8_t* pt) {
  uint8_t t[16];
  tagOf(key, iv, aad, ct, len, t);
  if (memcmp(t, tag, 16) != 0) return false;
  for (size_t i = 0; i < len; i++) pt[i] = (uint8_t)(ct[i] ^ key[i % 16] ^ iv[11 - (i % 4)] ^ iv[0]);
  return true;
}

static const Crypto kC = {fakeHmac, fakeSeal, fakeOpen};

static uint8_t K[kKeyLen];
static uint8_t K2[kKeyLen];
static const uint8_t CN[kNonceLen] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
static const uint8_t SN[kNonceLen] = {0xa0, 0xa1, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
                                      0xa8, 0xa9, 0xaa, 0xab, 0xac, 0xad, 0xae, 0xaf};

// Runs a full handshake; returns true when both ends are ready.
static bool handshake(Session& srv, Session& cli, const uint8_t* ks, const uint8_t* kc) {
  uint8_t ch[kChallengeLen];
  srv.serverChallenge(kC, ks, CN, SN, ch);
  uint8_t pr[kProofLen];
  if (!cli.clientProof(kC, kc, CN, ch, sizeof(ch), pr)) return false;
  return srv.serverVerify(kC, ks, pr, sizeof(pr));
}

void test_counter_rule() {
  TEST_ASSERT_FALSE(acceptCounter(0, 0));
  TEST_ASSERT_TRUE(acceptCounter(0, 1));
  TEST_ASSERT_TRUE(acceptCounter(5, 9));   // gap
  TEST_ASSERT_FALSE(acceptCounter(5, 5));  // replay
  TEST_ASSERT_FALSE(acceptCounter(5, 4));
  TEST_ASSERT_FALSE(acceptCounter(0xFFFFFFFFu, 0xFFFFFFFFu));
}

void test_handshake_and_roundtrip() {
  Session srv, cli;
  TEST_ASSERT_TRUE(handshake(srv, cli, K, K));
  TEST_ASSERT_TRUE(srv.ready());
  TEST_ASSERT_TRUE(cli.ready());

  const uint8_t cmd[2] = {1, 7};
  uint8_t f[2 + kOverhead];
  TEST_ASSERT_EQUAL(2 + kOverhead, cli.seal(kC, ChrCommand, cmd, 2, f));
  uint8_t pt[8];
  TEST_ASSERT_EQUAL(2, srv.open(kC, ChrCommand, f, sizeof(f), pt));
  TEST_ASSERT_EQUAL_UINT8_ARRAY(cmd, pt, 2);

  const uint8_t res[4] = {7, 3, 1, 0};
  uint8_t g[4 + kOverhead];
  srv.seal(kC, ChrResult, res, 4, g);
  TEST_ASSERT_EQUAL(4, cli.open(kC, ChrResult, g, sizeof(g), pt));
  TEST_ASSERT_EQUAL_UINT8_ARRAY(res, pt, 4);
}

void test_wrong_key_fails_both_ways() {
  Session srv, cli;
  TEST_ASSERT_FALSE(handshake(srv, cli, K, K2));  // client rejects the server MAC
  TEST_ASSERT_FALSE(cli.ready());

  // A client that skips the server check still cannot produce the proof.
  Session srv2;
  uint8_t ch[kChallengeLen];
  srv2.serverChallenge(kC, K, CN, SN, ch);
  uint8_t pr[kProofLen];
  uint8_t m[32];
  label(kC, K2, "WBC2", CN, SN, m);
  pr[0] = MsgProof;
  memcpy(pr + 1, m, kMacLen);
  TEST_ASSERT_FALSE(srv2.serverVerify(kC, K, pr, sizeof(pr)));
  TEST_ASSERT_FALSE(srv2.ready());
}

void test_proof_before_challenge_rejected() {
  Session srv;
  uint8_t pr[kProofLen] = {MsgProof};
  TEST_ASSERT_FALSE(srv.serverVerify(kC, K, pr, sizeof(pr)));
}

void test_replay_tamper_and_wrong_chr() {
  Session srv, cli;
  TEST_ASSERT_TRUE(handshake(srv, cli, K, K));
  const uint8_t cmd[2] = {2, 9};
  uint8_t f[2 + kOverhead];
  cli.seal(kC, ChrCommand, cmd, 2, f);
  uint8_t pt[8];

  uint8_t moved[sizeof(f)];
  memcpy(moved, f, sizeof(f));
  TEST_ASSERT_EQUAL(-1, srv.open(kC, ChrStatus, moved, sizeof(moved), pt));  // other characteristic

  uint8_t bad[sizeof(f)];
  memcpy(bad, f, sizeof(f));
  bad[kCtrLen] ^= 1;
  TEST_ASSERT_EQUAL(-1, srv.open(kC, ChrCommand, bad, sizeof(bad), pt));

  // A forged frame with a high counter must not block later frames.
  uint8_t forged[sizeof(f)];
  memcpy(forged, f, sizeof(f));
  forged[0] = forged[1] = forged[2] = forged[3] = 0xFF;
  TEST_ASSERT_EQUAL(-1, srv.open(kC, ChrCommand, forged, sizeof(forged), pt));

  TEST_ASSERT_EQUAL(2, srv.open(kC, ChrCommand, f, sizeof(f), pt));
  TEST_ASSERT_EQUAL(-1, srv.open(kC, ChrCommand, f, sizeof(f), pt));  // replay
}

void test_directions_differ() {
  Session srv, cli;
  TEST_ASSERT_TRUE(handshake(srv, cli, K, K));
  const uint8_t p[4] = {9, 9, 9, 9};
  uint8_t a[4 + kOverhead], b[4 + kOverhead];
  srv.seal(kC, ChrResult, p, 4, a);
  cli.seal(kC, ChrResult, p, 4, b);
  TEST_ASSERT_EQUAL_UINT8_ARRAY(a, b, kCtrLen);  // both counter 1
  TEST_ASSERT_TRUE(memcmp(a + kCtrLen, b + kCtrLen, 4) != 0);
  uint8_t pt[8];
  TEST_ASSERT_EQUAL(-1, srv.open(kC, ChrResult, a, sizeof(a), pt));  // own frame reflected back
}

void test_not_ready_rejects() {
  Session s;
  uint8_t f[kOverhead + 1] = {1};
  uint8_t pt[4];
  TEST_ASSERT_EQUAL(-1, s.open(kC, ChrCommand, f, sizeof(f), pt));
  TEST_ASSERT_EQUAL(-1, s.open(kC, ChrCommand, f, kOverhead - 1, pt));
}

int main() {
  for (size_t i = 0; i < kKeyLen; i++) {
    K[i] = (uint8_t)i;
    K2[i] = (uint8_t)(i + 1);
  }
  UNITY_BEGIN();
  RUN_TEST(test_counter_rule);
  RUN_TEST(test_handshake_and_roundtrip);
  RUN_TEST(test_wrong_key_fails_both_ways);
  RUN_TEST(test_proof_before_challenge_rejected);
  RUN_TEST(test_replay_tamper_and_wrong_chr);
  RUN_TEST(test_directions_differ);
  RUN_TEST(test_not_ready_rejects);
  return UNITY_END();
}
