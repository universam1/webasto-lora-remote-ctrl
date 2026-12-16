package webasto.protocol

// Constants of the BLE application protocol (docs/ble.md, lib/webasto_core/ble_profile.h).
object Proto {
    const val SERVICE_UUID = "7e5a0001-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val INFO_UUID = "7e5a0002-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val STATUS_UUID = "7e5a0003-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val COMMAND_UUID = "7e5a0004-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val RESULT_UUID = "7e5a0005-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val HISTORY_UUID = "7e5a0006-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val AUTH_UUID = "7e5a0007-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val LOG_UUID = "7e5a0008-4b1d-4c5e-9a3f-2f6d0c1b8a10"
    const val BULK_UUID = "7e5a0009-4b1d-4c5e-9a3f-2f6d0c1b8a10"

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

    // Plain Info value (profile version); the sealed Info frame inside OK has version 1.
    const val PROFILE_VERSION = 2
    const val INFO_VERSION = 1

    const val OP_HEAT = 1
    const val OP_STOP = 2
    const val OP_CLIMATE_SET = 3
    const val OP_CLIMATE_OFF = 4
    const val OP_QUERY = 5
    const val OP_TX_POWER = 6
    const val OP_HISTORY_GET = 7
    const val OP_TIME_SET = 8
    const val OP_TRIPS_GET = 0x20
    const val OP_PROV_SET = 0x30
    const val OP_PROV_CLEAR = 0x31
    const val OP_PROV_COMMIT = 0x32
    const val OP_UPDATE = 0x33
    const val OP_NET_SET = 0x34
    const val OP_NET_COMMIT = 0x35
    const val OP_VICTRON_SET = 0x36
    const val OP_CONSOLE = 0x37
    const val OP_BULK = 0x38

    // Provisioning (lib/webasto_core/prov.h)
    const val PROV_SALT = "webasto-prov-v1"
    const val PROV_ITER = 4000
    const val LORA_SALT = "webasto-lora-v1"
    const val LORA_ITER = 600000
    const val LORA_KEY_LEN = 16
    const val VICTRON_KEY_LEN = 16
    const val PASSPHRASE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    const val PASSPHRASE_LEN = 24
}

// Info role and transport bytes (lib/webasto_core/ble_profile.h)
object Role { const val RECEIVER = 0; const val SENDER = 1 }
object Transport { const val CAN = 0; const val WBUS = 1; const val NONE = 2 }

// Timings of the connection, commands and history download, in ms unless noted.
object Timing {
    const val AUTH_TIMEOUT_MS = 4000L
    const val CMD_TIMEOUT_MS = 25000L
    const val UPDATE_TIMEOUT_MS = 300000L
    const val HISTORY_IDLE_MS = 6000L
    const val WATCH_TIMEOUT_MS = 8000L
    const val TRIPS_RETRY_MS = 1500L
    val BACKOFF_S = intArrayOf(1, 2, 4, 8, 15)
    const val MAX_ATTEMPTS = 8
}
