"""BLE application-level authentication, profile v2 (docs/ble-app-auth.md).

Pure: no radio, no I/O except reading one define line from credentials.h. Mirrors
lib/webasto_core/ble_session.h and pwa/blecrypto.js. The passphrase and the keys are never logged.
"""

from __future__ import annotations

import hashlib
import hmac
import os
import re
import struct
from pathlib import Path

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

CREDENTIALS_H = Path(__file__).resolve().parents[2] / "include" / "credentials.h"

KEY_LEN = 32
SK_LEN = 16
NONCE_LEN = 16
MAC_LEN = 16
TAG_LEN = 16
CTR_LEN = 4
OVERHEAD = CTR_LEN + TAG_LEN
ITER = 20000
SALT = b"webasto-ble-v2"
MIN_PASSPHRASE = 12

HELLO, CHALLENGE, PROOF, OK, FAIL = 1, 2, 3, 4, 5
HELLO_LEN = 1 + NONCE_LEN
CHALLENGE_LEN = 1 + NONCE_LEN + MAC_LEN
PROOF_LEN = 1 + MAC_LEN

TO_CLIENT, TO_SERVER = 0x53, 0x43
# AAD byte per characteristic (the last digit of the UUID's first group).
CHR_INFO, CHR_STATUS, CHR_COMMAND, CHR_RESULT, CHR_HISTORY = 2, 3, 4, 5, 6

_DEFINE_RE = re.compile(r'\s*#\s*define\s+BLE_PASSPHRASE\s+"((?:[^"\\]|\\.)*)"')


class AuthError(RuntimeError):
    pass


def _unescape_c(s: str) -> str:
    return re.sub(r"\\(.)", lambda m: {"n": "\n", "t": "\t", "r": "\r", "0": "\0"}.get(m.group(1), m.group(1)), s)


def resolve_passphrase(passphrase: str | None, credentials_path: Path = CREDENTIALS_H) -> tuple[str, str]:
    """Return (passphrase, source). Order: parameter, env WEBASTO_BLE_PASSPHRASE, the BLE_PASSPHRASE
    define in include/credentials.h (only that line is parsed). Raises AuthError without a source or
    when the passphrase is shorter than the firmware's minimum. The value is never put in a message."""
    if passphrase not in (None, ""):
        p, src = str(passphrase), "parameter"
    elif os.environ.get("WEBASTO_BLE_PASSPHRASE", ""):
        p, src = os.environ["WEBASTO_BLE_PASSPHRASE"], "env WEBASTO_BLE_PASSPHRASE"
    else:
        p = None
        try:
            with open(credentials_path, encoding="utf-8", errors="replace") as f:
                for line in f:
                    m = _DEFINE_RE.match(line)
                    if m:
                        p = _unescape_c(m.group(1))
                        break
        except OSError:
            pass
        if p is None:
            raise AuthError(f"no BLE passphrase: pass `passphrase`, set env WEBASTO_BLE_PASSPHRASE or define "
                            f"BLE_PASSPHRASE in {credentials_path}")
        src = f"BLE_PASSPHRASE in {credentials_path}"
    if len(p) < MIN_PASSPHRASE:
        raise AuthError(f"BLE passphrase from {src} is shorter than {MIN_PASSPHRASE} characters")
    return p, src


def derive_key(passphrase: str) -> bytes:
    """K = PBKDF2-HMAC-SHA256(passphrase, "webasto-ble-v2", 20000, 32)."""
    return hashlib.pbkdf2_hmac("sha256", passphrase.encode("utf-8"), SALT, ITER, KEY_LEN)


def label(k: bytes, lbl: bytes, cn: bytes, sn: bytes) -> bytes:
    return hmac.new(k, lbl + cn + sn, hashlib.sha256).digest()


def build_iv(direction: int, ctr: int) -> bytes:
    return bytes([direction]) + bytes(7) + struct.pack("<I", ctr)


def accept_counter(last: int, ctr: int) -> bool:
    return ctr != 0 and ctr > last


class Session:
    """One end of a session. Client: tx = TO_SERVER, rx = TO_CLIENT; the fake server in the tests
    uses the other direction. Counters start at 0; the first sealed frame carries 1."""

    def __init__(self, k: bytes, cn: bytes | None = None, *, server: bool = False):
        if len(k) != KEY_LEN:
            raise ValueError("K must be 32 bytes")
        self._k = bytes(k)
        self.cn = bytes(cn) if cn is not None else os.urandom(NONCE_LEN)
        self.sn = b""
        self._aead: AESGCM | None = None
        self.tx_ctr = 0
        self.rx_ctr = 0
        self.server = server
        self._tx_dir, self._rx_dir = (TO_CLIENT, TO_SERVER) if server else (TO_SERVER, TO_CLIENT)

    def __repr__(self) -> str:  # never show key material
        return f"Session(server={self.server}, ready={self.ready}, tx={self.tx_ctr}, rx={self.rx_ctr})"

    @property
    def ready(self) -> bool:
        return self._aead is not None

    def _start(self) -> None:
        self._aead = AESGCM(label(self._k, b"WBK2", self.cn, self.sn)[:SK_LEN])
        self.tx_ctr = self.rx_ctr = 0

    # -- client
    def hello(self) -> bytes:
        return bytes([HELLO]) + self.cn

    def proof(self, challenge: bytes) -> bytes | None:
        """Check the server MAC in CHALLENGE; return PROOF, or None (wrong passphrase or fake device)."""
        m = bytes(challenge)
        if len(m) != CHALLENGE_LEN or m[0] != CHALLENGE:
            return None
        sn = m[1:1 + NONCE_LEN]
        if not hmac.compare_digest(label(self._k, b"WBS2", self.cn, sn)[:MAC_LEN], m[1 + NONCE_LEN:]):
            return None
        self.sn = sn
        self._start()
        return bytes([PROOF]) + label(self._k, b"WBC2", self.cn, sn)[:MAC_LEN]

    def proof_unchecked(self, challenge: bytes) -> bytes:
        """PROOF computed with this K without checking the server MAC. Only for the wrong-passphrase
        test (to see the device answer FAIL and drop the link); never use it for a real session."""
        sn = bytes(challenge)[1:1 + NONCE_LEN]
        return bytes([PROOF]) + label(self._k, b"WBC2", self.cn, sn)[:MAC_LEN]

    # -- server (fake device in tests)
    def challenge(self, hello: bytes, sn: bytes | None = None) -> bytes:
        h = bytes(hello)
        if len(h) != HELLO_LEN or h[0] != HELLO:
            raise AuthError("bad HELLO")
        self.cn = h[1:]
        self.sn = bytes(sn) if sn is not None else os.urandom(NONCE_LEN)
        return bytes([CHALLENGE]) + self.sn + label(self._k, b"WBS2", self.cn, self.sn)[:MAC_LEN]

    def verify(self, proof: bytes) -> bool:
        p = bytes(proof)
        if not self.sn or len(p) != PROOF_LEN or p[0] != PROOF:
            return False
        if not hmac.compare_digest(label(self._k, b"WBC2", self.cn, self.sn)[:MAC_LEN], p[1:]):
            return False
        self._start()
        return True

    # -- frames
    def seal(self, chr_: int, pt: bytes) -> bytes:
        if not self._aead:
            raise AuthError("session not authenticated")
        self.tx_ctr += 1
        ctr = self.tx_ctr
        return struct.pack("<I", ctr) + self._aead.encrypt(build_iv(self._tx_dir, ctr), bytes(pt), bytes([chr_]))

    def open(self, chr_: int, frame: bytes) -> bytes | None:
        """Plaintext, or None for a bad tag, a replayed / old counter or the wrong characteristic."""
        f = bytes(frame)
        if not self._aead or len(f) < OVERHEAD:
            return None
        (ctr,) = struct.unpack_from("<I", f)
        if not accept_counter(self.rx_ctr, ctr):
            return None
        try:
            pt = self._aead.decrypt(build_iv(self._rx_dir, ctr), f[CTR_LEN:], bytes([chr_]))
        except InvalidTag:
            return None
        self.rx_ctr = ctr
        return pt
