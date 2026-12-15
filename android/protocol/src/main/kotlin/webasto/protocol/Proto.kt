package webasto.protocol

// Constants of the BLE application protocol (docs/ble-pwa.md, lib/webasto_core/ble_profile.h).
object Proto {
    const val SERVICE_UUID = "7e5a0001-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val INFO_UUID = "7e5a0002-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val STATUS_UUID = "7e5a0003-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val COMMAND_UUID = "7e5a0004-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val RESULT_UUID = "7e5a0005-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val HISTORY_UUID = "7e5a0006-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val AUTH_UUID = "7e5a0007-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val LOG_UUID = "7e5a0008-4b1d-4c5e-9a3f-2f6d0c1b8a10"

    const val KEY_LEN = 32
    const val SK_LEN = 16
    const val NONCE_LEN = 16
    const val MAC_LEN = 16
    const val TAG_LEN = 16
    const val CTR_LEN = 4
    const val OVERHEAD = CTR_LEN + TAG_LEN
    const val PBKDF2_ITER = 20000
    const val SALT = "webasto-ble-v2"
    const val MIN_PASSPHRASE = 12

    const val HELLO = 1
    const val CHALLENGE = 2
    const val PROOF = 3
    const val OK = 4
    const val FAIL = 5

    const val TO_CLIENT = 0x53
    const val TO_SERVER = 0x43

    // AAD byte of a sealed frame: the characteristic number
    const val CHR_INFO = 2
    const val CHR_STATUS = 3
    const val CHR_COMMAND = 4
    const val CHR_RESULT = 5
    const val CHR_HISTORY = 6
    const val CHR_LOG = 8

    const val OP_TIME_SET = 8
    const val OP_TRIPS_GET = 0x20
}
