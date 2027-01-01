package dev.webasto.app

import webasto.protocol.BulkFailure
import webasto.protocol.BulkResult
import webasto.protocol.Ota

// The image as it goes over the link: wire is what the frames carry (zlib stream unless flags is 0), imageSize and
// sha256 describe the decompressed image. role is the OTA role byte (Ota.ROLE_RECEIVER, Ota.ROLE_SENDER, Ota.ROLE_LIGHT).
class OtaRequest(val role: Int, val wire: ByteArray, val imageSize: Long, val sha256: ByteArray, val flags: Int = Ota.FLAG_ZLIB)

enum class OtaPhase { SENDING, FINISHING }

// Where an OTA ended: START = the device refused the OtaStart or no frame was accepted, SEND = while streaming,
// FINISH = at OtaFinish (hash check, image validation).
enum class OtaStage { START, SEND, FINISH }

// failure and code (the CmdResult of the device when it answered FAILED) tell why. unconfirmed: the link dropped or
// the answer to Finish did not arrive, so the device may have installed the image anyway.
class OtaResult(
    val ok: Boolean,
    val stage: OtaStage,
    val failure: BulkFailure?,
    val code: Int?,
    val detail: String?,
    val unconfirmed: Boolean = false,
    val bulk: BulkResult? = null,
)
