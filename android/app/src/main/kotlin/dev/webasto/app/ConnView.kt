package dev.webasto.app

import webasto.protocol.Info
import webasto.protocol.Role

enum class ChipKind { OFF, BUSY, OK, ERR }

// What the connection card shows for a session state: the chip and the buttons.
class ConnView(
    val kind: ChipKind,
    val text: Phrase,
    val showConnect: Boolean,
    val showRetry: Boolean,
    val showDisconnect: Boolean,
    // a failure with its advice, shown below the device line
    val message: Phrase?,
    // the pairing guide opens by itself after a failed connect
    val openGuide: Boolean,
) {
    val connected: Boolean get() = kind == ChipKind.OK
}

// state is null without a session (no key, no address, no permission); why says which.
enum class NoSession { NO_KEY, NO_DEVICE, NO_PERMISSION, NONE }

fun connView(state: ConnState?, demo: Boolean, noSession: NoSession = NoSession.NONE): ConnView {
    fun view(kind: ChipKind, text: Phrase, message: Phrase? = null, retry: Boolean = false, guide: Boolean = false): ConnView {
        val live = kind == ChipKind.OK || kind == ChipKind.BUSY
        return ConnView(kind, text, showConnect = !live && !retry, showRetry = retry, showDisconnect = live, message = message, openGuide = guide)
    }
    return when (state) {
        null -> view(
            ChipKind.OFF, phrase(R.string.conn_off),
            when (noSession) {
                NoSession.NO_KEY -> phrase(R.string.conn_hint_no_key)
                NoSession.NO_DEVICE -> phrase(R.string.conn_hint_no_device)
                NoSession.NO_PERMISSION -> phrase(R.string.conn_hint_no_permission)
                NoSession.NONE -> null
            },
        )
        is ConnState.Disconnected -> {
            val s = state.retryInS
            if (s != null) view(ChipKind.BUSY, phrase(R.string.conn_retry, s)) else view(ChipKind.OFF, phrase(R.string.conn_off))
        }
        ConnState.Connecting, ConnState.Authenticating -> view(ChipKind.BUSY, phrase(R.string.conn_connecting))
        ConnState.Ready -> view(ChipKind.OK, phrase(if (demo) R.string.conn_ready_demo else R.string.conn_ready))
        is ConnState.Failed -> when (state.reason) {
            FailReason.WRONG_PASSPHRASE -> view(ChipKind.ERR, phrase(R.string.conn_wrong_pass), phrase(R.string.conn_hint_wrong_pass), guide = true)
            FailReason.INCOMPATIBLE_FIRMWARE -> view(ChipKind.ERR, phrase(R.string.conn_incompatible), phrase(R.string.conn_hint_incompatible))
            FailReason.TIMEOUT, FailReason.OTHER -> view(ChipKind.OFF, phrase(R.string.conn_failed), plain(state.message), retry = true, guide = true)
        }
    }
}

// "Fahrzeug", "Fernbedienung" or "Licht".
fun roleLabel(role: Int?): Phrase = when (role) {
    Role.RECEIVER -> phrase(R.string.role_vehicle)
    Role.SENDER -> phrase(R.string.role_remote)
    Role.LIGHT -> phrase(R.string.role_light)
    else -> phrase(R.string.role_unknown)
}

// Second line of the connection card.
fun deviceLine(info: Info?): Phrase = when {
    info == null -> phrase(R.string.dev_not_connected)
    info.role == Role.SENDER -> phrase(R.string.role_remote_info)
    else -> roleLabel(info.role)
}

// First line: the demo unit, else the role of the unit, else "Kein Gerät".
fun deviceName(info: Info?, demo: Boolean): Phrase = when {
    demo -> phrase(R.string.dev_demo)
    info == null -> phrase(R.string.dev_none)
    info.role == Role.SENDER -> phrase(R.string.dev_sender)
    info.role == Role.LIGHT -> phrase(R.string.role_light)
    else -> phrase(R.string.dev_receiver)
}
