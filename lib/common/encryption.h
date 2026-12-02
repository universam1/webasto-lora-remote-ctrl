#pragma once

#include <Arduino.h>
#include <cstring>

namespace crypto {

// AES-128-CTR encryption/decryption (symmetric - same operation for both) and a truncated AES-CMAC.
// Nonce is implicitly derived from the packet counter (epoch << 16 | seq) + src + dst (no IV transmitted).
class AES128CTR {
 public:
  // PSK must be exactly 16 bytes
  static constexpr size_t KEY_SIZE = 16;
  static constexpr size_t NONCE_SIZE = 16;
  static constexpr size_t PAYLOAD_SIZE = 32;  // size of proto::Packet union

  static constexpr size_t MAC_SIZE = 4;

  // Set the pre-shared key (call once at setup). key must be 16 bytes. The MAC key is derived from it:
  // AES_K("webasto-lora-mac"), so the CTR key itself never keys the CMAC.
  static void setKey(const uint8_t key[KEY_SIZE]);

  // First MAC_SIZE bytes of AES-CMAC(macKey, a || b). false = mbedTLS error, out is not valid.
  static bool mac(const uint8_t* a, size_t aLen, const uint8_t* b, size_t bLen, uint8_t out[MAC_SIZE]);

  // Encrypt/decrypt payload (CTR is symmetric, same operation for both)
  // nonce is derived from: counter (4 bytes, epoch << 16 | seq) + src (1 byte) + dst (1 byte) + zeros (10 bytes)
  static void encryptPayload(const uint8_t* plaintext, uint8_t* ciphertext,
                              uint32_t seq, uint8_t src, uint8_t dst);

  static void decryptPayload(const uint8_t* ciphertext, uint8_t* plaintext,
                              uint32_t seq, uint8_t src, uint8_t dst);

 private:
  static uint8_t psk[KEY_SIZE];
  static uint8_t macKey[KEY_SIZE];

  // Build 16-byte nonce from seq + src + dst
  static void buildNonce(uint8_t nonce[NONCE_SIZE], uint32_t seq, uint8_t src, uint8_t dst);
};

}  // namespace crypto
