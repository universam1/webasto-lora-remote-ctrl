#define MBEDTLS_DECLARE_PRIVATE_IDENTIFIERS
#if defined(ENABLE_BLE) && ENABLE_BLE

#include "ble_crypto.h"

#include <esp_system.h>
#include <esp_random.h>
#include <mbedtls/private/gcm.h>
#include <psa/crypto.h>
#include <mbedtls/private/pkcs5.h>
#include <string.h>

namespace ble {
namespace auth {

namespace {

// HMAC-SHA-256 through PSA: Mbed TLS 4 no longer does HMAC through mbedtls_md_*. psa_crypto_init() runs in BleServer::startStack().
void hmac3(const uint8_t* key, size_t keyLen, const uint8_t* a, size_t aLen, const uint8_t* b, size_t bLen,
           const uint8_t* c, size_t cLen, uint8_t out[32]) {
  psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;
  psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_SIGN_MESSAGE);
  psa_set_key_algorithm(&attr, PSA_ALG_HMAC(PSA_ALG_SHA_256));
  psa_set_key_type(&attr, PSA_KEY_TYPE_HMAC);
  psa_key_id_t id = 0;
  psa_mac_operation_t op = PSA_MAC_OPERATION_INIT;
  size_t n = 0;
  bool ok = psa_import_key(&attr, key, keyLen, &id) == PSA_SUCCESS;
  if (ok) {
    ok = psa_mac_sign_setup(&op, id, PSA_ALG_HMAC(PSA_ALG_SHA_256)) == PSA_SUCCESS &&
         (!aLen || psa_mac_update(&op, a, aLen) == PSA_SUCCESS) &&
         (!bLen || psa_mac_update(&op, b, bLen) == PSA_SUCCESS) &&
         (!cLen || psa_mac_update(&op, c, cLen) == PSA_SUCCESS) &&
         psa_mac_sign_finish(&op, out, 32, &n) == PSA_SUCCESS && n == 32;
    if (!ok) psa_mac_abort(&op);
    psa_destroy_key(id);
  }
  if (!ok) memset(out, 0, 32);  // never matches a real MAC: the handshake fails closed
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
  bool ok = mbedtls_pkcs5_pbkdf2_hmac_ext(MBEDTLS_MD_SHA256, (const unsigned char*)code, strlen(code),
                                          (const unsigned char*)wprov::kProvSalt, strlen(wprov::kProvSalt),
                                          wprov::kProvIter, kKeyLen, out) == 0;
  if (!ok) memset(out, 0, kKeyLen);
  return ok;
}

bool deriveEcdhKey(const uint8_t clientPub[kPubLen], uint8_t devPub[kPubLen], uint8_t kp[kKeyLen]) {
  psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;
  psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_DERIVE);
  psa_set_key_algorithm(&attr, PSA_ALG_ECDH);
  psa_set_key_type(&attr, PSA_KEY_TYPE_ECC_KEY_PAIR(PSA_ECC_FAMILY_SECP_R1));
  psa_set_key_bits(&attr, 256);
  psa_key_id_t id = 0;
  if (psa_generate_key(&attr, &id) != PSA_SUCCESS) return false;
  uint8_t z[32];
  size_t n = 0, zn = 0, hn = 0;
  bool ok = psa_export_public_key(id, devPub, kPubLen, &n) == PSA_SUCCESS && n == kPubLen &&
            psa_raw_key_agreement(PSA_ALG_ECDH, id, clientPub, kPubLen, z, sizeof z, &zn) == PSA_SUCCESS && zn == sizeof z;
  psa_destroy_key(id);
  if (ok) {
    psa_hash_operation_t h = PSA_HASH_OPERATION_INIT;
    ok = psa_hash_setup(&h, PSA_ALG_SHA_256) == PSA_SUCCESS &&
         psa_hash_update(&h, (const uint8_t*)kKeyxSalt, strlen(kKeyxSalt)) == PSA_SUCCESS &&
         psa_hash_update(&h, z, sizeof z) == PSA_SUCCESS && psa_hash_update(&h, clientPub, kPubLen) == PSA_SUCCESS &&
         psa_hash_update(&h, devPub, kPubLen) == PSA_SUCCESS && psa_hash_finish(&h, kp, kKeyLen, &hn) == PSA_SUCCESS &&
         hn == kKeyLen;
    if (!ok) psa_hash_abort(&h);
  }
  memset(z, 0, sizeof z);
  return ok;
}

void randomNonce(uint8_t out[kNonceLen]) { esp_fill_random(out, kNonceLen); }

}  // namespace auth
}  // namespace ble

#endif  // ENABLE_BLE
