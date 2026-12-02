#if defined(ENABLE_BLE) && ENABLE_BLE

#include "ble_crypto.h"

#include <esp_system.h>
#include <mbedtls/gcm.h>
#include <mbedtls/md.h>
#include <mbedtls/pkcs5.h>
#include <string.h>

namespace ble {
namespace auth {

namespace {

const mbedtls_md_info_t* sha256() { return mbedtls_md_info_from_type(MBEDTLS_MD_SHA256); }

void hmac3(const uint8_t* key, size_t keyLen, const uint8_t* a, size_t aLen, const uint8_t* b, size_t bLen,
           const uint8_t* c, size_t cLen, uint8_t out[32]) {
  mbedtls_md_context_t ctx;
  mbedtls_md_init(&ctx);
  if (mbedtls_md_setup(&ctx, sha256(), 1) == 0 && mbedtls_md_hmac_starts(&ctx, key, keyLen) == 0) {
    if (aLen) mbedtls_md_hmac_update(&ctx, a, aLen);
    if (bLen) mbedtls_md_hmac_update(&ctx, b, bLen);
    if (cLen) mbedtls_md_hmac_update(&ctx, c, cLen);
    if (mbedtls_md_hmac_finish(&ctx, out) == 0) {
      mbedtls_md_free(&ctx);
      return;
    }
  }
  mbedtls_md_free(&ctx);
  memset(out, 0, 32);  // never matches a real MAC: the handshake fails closed
}

void gcmSeal(const uint8_t key[16], const uint8_t iv[12], uint8_t aad, const uint8_t* pt, size_t len,
             uint8_t* ct, uint8_t tag[16]) {
  mbedtls_gcm_context g;
  mbedtls_gcm_init(&g);
  if (mbedtls_gcm_setkey(&g, MBEDTLS_CIPHER_ID_AES, key, 128) != 0 ||
      mbedtls_gcm_crypt_and_tag(&g, MBEDTLS_GCM_ENCRYPT, len, iv, 12, &aad, 1, pt, ct, 16, tag) != 0) {
    memset(tag, 0, 16);
  }
  mbedtls_gcm_free(&g);
}

bool gcmOpen(const uint8_t key[16], const uint8_t iv[12], uint8_t aad, const uint8_t* ct, size_t len,
             const uint8_t tag[16], uint8_t* pt) {
  mbedtls_gcm_context g;
  mbedtls_gcm_init(&g);
  bool ok = mbedtls_gcm_setkey(&g, MBEDTLS_CIPHER_ID_AES, key, 128) == 0 &&
            mbedtls_gcm_auth_decrypt(&g, len, iv, 12, &aad, 1, tag, 16, ct, pt) == 0;
  mbedtls_gcm_free(&g);
  return ok;
}

const Crypto kMbed = {hmac3, gcmSeal, gcmOpen};

}  // namespace

const Crypto& mbedCrypto() { return kMbed; }

bool deriveProvKey(const char* code, uint8_t out[kKeyLen]) {
  if (!code) return false;
  mbedtls_md_context_t ctx;
  mbedtls_md_init(&ctx);
  bool ok = mbedtls_md_setup(&ctx, sha256(), 1) == 0 &&
            mbedtls_pkcs5_pbkdf2_hmac(&ctx, (const unsigned char*)code, strlen(code),
                                      (const unsigned char*)wprov::kProvSalt, strlen(wprov::kProvSalt),
                                      wprov::kProvIter, kKeyLen, out) == 0;
  mbedtls_md_free(&ctx);
  if (!ok) memset(out, 0, kKeyLen);
  return ok;
}

void randomNonce(uint8_t out[kNonceLen]) { esp_fill_random(out, kNonceLen); }

}  // namespace auth
}  // namespace ble

#endif  // ENABLE_BLE
