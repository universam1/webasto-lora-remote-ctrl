"""BLE logic without a radio: matching, result collection, history summary, flows against a fake device."""

import asyncio

import pytest

from webasto_serial_debug import ble as B
from webasto_serial_debug import ble_auth as A
from webasto_serial_debug import profile as P

CANDS = [("30:ae:a4:37:89:ca", "Webasto-RX-89CA"), ("30:AE:A4:37:89:F2", "Webasto-TX-89F2"), ("AA:BB:CC:DD:EE:FF", None)]


def test_match_device():
    assert B.match_device(CANDS, "Webasto-RX-89CA") == "30:AE:A4:37:89:CA"
    assert B.match_device(CANDS, "receiver") == "30:AE:A4:37:89:CA"
    assert B.match_device(CANDS, "sender") == "30:AE:A4:37:89:F2"
    assert B.match_device(CANDS, "tx-89f2") == "30:AE:A4:37:89:F2"
    assert B.match_device(CANDS, "30:ae:a4:37:89:f2") == "30:AE:A4:37:89:F2"
    assert B.match_device(CANDS, "11:22:33:44:55:66") == "11:22:33:44:55:66"  # MAC passes through
    assert B.match_device(CANDS, "nothing") is None
    assert B.match_device([], "receiver") is None
    with pytest.raises(B.BleError, match="ambiguous"):
        B.match_device(CANDS, "Webasto-")


def test_is_webasto():
    assert B.is_webasto("Webasto-RX-89CA")
    assert B.is_webasto(None, [P.SERVICE_UUID.upper()])
    assert not B.is_webasto("Phone", ["0000180f-0000-1000-8000-00805f9b34fb"])


def test_log_text_joins_split_lines():
    chunks = [(0.1, b"[can] a\n[ctrl] long "), (0.2, b"line\n"), (0.3, b"[log] dropped 2\n")]
    assert B.log_text(chunks) == ["[can] a", "[ctrl] long line", "[log] dropped 2"]


def _feed(q, items, delay=0.01):
    async def go():
        for it in items:
            await asyncio.sleep(delay)
            q.put_nowait(bytes(it))
    return asyncio.ensure_future(go())


def test_collect_results_until_done():
    async def run():
        q = asyncio.Queue()
        _feed(q, [[9, 0, 0, 0], [7, 0, 0, 0], [7, 1, 0, 0], [7, 2, 0, 0], [7, 3, 1, 0], [7, 3, 1, 0]])
        return await B.collect_results(q, 7, 2)

    r = asyncio.run(run())
    assert r["sequence"] == "queued(pending) -> sent(pending) -> acked(pending) -> done(ok)"
    assert r["final"]["result"] == "ok" and not r["timed_out"]
    assert [o["cmd_id"] for o in r["other_results"]] == [9]


def test_collect_results_failed_and_timeout():
    async def run(items, t):
        q = asyncio.Queue()
        _feed(q, items)
        return await B.collect_results(q, 3, t)

    r = asyncio.run(run([[3, 0, 0, 0], [3, 4, 6, 0]], 2))
    assert r["final"]["stage"] == "failed" and r["final"]["result"] == "no_bus"
    r = asyncio.run(run([[3, 0, 0, 0], [3, 1, 0, 0]], 0.3))
    assert r["timed_out"] and len(r["stages"]) == 2
    r = asyncio.run(run([[1, 2]], 0.2))
    assert r["other_results"][0]["error"].startswith("result too short")


def test_dedup():
    a, b = bytes([1]), bytes([2])
    assert B.dedup_consecutive([(0, a), (1, a), (2, b), (3, a)]) == [(0, a), (2, b), (3, a)]


PASS = "correct horse battery"
K = A.derive_key(PASS)


class FakeDevice:
    """Stands in for BleakClient and the firmware: runs the server end of the handshake, seals Info,
    Status, Result and History, opens sealed commands and answers them like the firmware's stages."""

    def __init__(self, status, k=K, role=1, history=None):
        self.k, self.role, self.status, self.history = k, role, status, history or []
        self.notify = {}
        self.written = []
        self.connected = False
        self.disconnects = 0
        self.srv = None
        self.authed = False
        self.replay_status = False

    is_connected = property(lambda self: self.connected)

    async def connect(self):
        self.connected = True

    async def disconnect(self):
        self.connected = False
        self.disconnects += 1

    async def read_gatt_char(self, uuid):
        raise AssertionError("profile v2 has no readable characteristic")

    async def start_notify(self, uuid, cb):
        self.notify[uuid] = cb
        if uuid == P.STATUS_UUID and self.authed:
            if self.replay_status:
                frame = self.srv.seal(A.CHR_STATUS, self.status)
                self._later(0.01, uuid, frame)
                self._later(0.02, uuid, frame)  # replayed frame: must be rejected
            else:
                self._sealed_later(0.01, uuid, A.CHR_STATUS, self.status)

    def _later(self, dt, uuid, data):
        asyncio.get_running_loop().call_later(dt, self.notify[uuid], None, bytearray(data))

    def _sealed_later(self, dt, uuid, chr_, pt):
        """Seal at notify time, like the firmware (the counter follows the order on air)."""
        cb = self.notify[uuid]
        asyncio.get_running_loop().call_later(dt, lambda: cb(None, bytearray(self.srv.seal(chr_, pt))))

    async def write_gatt_char(self, uuid, data, response=None):
        assert response is True
        data = bytes(data)
        self.written.append((uuid, data))
        if uuid == P.AUTH_UUID:
            if data[0] == A.HELLO:
                self.srv = A.Session(self.k, server=True)
                self._later(0.005, uuid, self.srv.challenge(data, bytes(range(0xA0, 0xB0))))
            elif data[0] == A.PROOF:
                if self.srv.verify(data):
                    self.authed = True
                    info = bytes([2, self.role, 2]) + b"fw2"
                    self._later(0.005, uuid, bytes([A.OK]) + self.srv.seal(A.CHR_INFO, info))
                else:
                    self._later(0.005, uuid, bytes([A.FAIL]))
                    asyncio.get_running_loop().call_later(0.02, setattr, self, "connected", False)
            return
        assert uuid == P.COMMAND_UUID
        pt = self.srv.open(A.CHR_COMMAND, data)
        if pt is None:
            return  # forged or replayed: no answer, like the firmware
        cid = pt[1]
        if pt[0] == P.OP["history_get"]:
            for n, ch in enumerate(self.history):
                self._sealed_later(0.01 + 0.005 * n, P.HISTORY_UUID, A.CHR_HISTORY, ch)
            stages_t = [(0.005, 0, 0), (0.05, 3, 1)]
        else:
            stages_t = [(0.01 * (i + 1), st, r) for i, (st, r) in enumerate([(0, 0), (1, 0), (2, 0), (3, 1)])]
        for dt, st, r in stages_t:
            self._sealed_later(dt, P.RESULT_UUID, A.CHR_RESULT, bytes([cid, st, r, 0]))
        new = P.encode_status(phase=2, last_cmd_id=cid, last_cmd_result=1)
        self._sealed_later(0.025, P.STATUS_UUID, A.CHR_STATUS, new)
        self.status = new


def _tool(client, passphrase=PASS):
    t = B.BleTool(passphrase_resolver=lambda p: (p or passphrase, "test"))

    async def resolve(q, scan_s=8.0):
        addr = B.match_device([("30:AE:A4:37:89:F2", "Webasto-TX-89F2")], q)
        if addr is None:
            raise B.BleError("not found")
        return object(), addr, "Webasto-TX-89F2"

    async def connect(dev, timeout_s=20.0):
        await client.connect()
        return client

    t._resolve = resolve
    t._connect = connect
    return t


# ---- crypto against the reference vector (docs/ble-pwa.md, test_ble_session, blecrypto.test.js)

CN = bytes(range(1, 17))
SN = bytes(range(0xA0, 0xB0))


def test_reference_vector():
    assert K.hex() == "3e77ea5eed999cfda9a8ac73ed2c99903430a1e21042c1f4e67f34fae8fa3897"
    srv = A.Session(K, server=True)
    ch = srv.challenge(bytes([A.HELLO]) + CN, SN)
    assert ch[1 + 16:].hex() == "f6a9ef0cb73debf78dabb721c0835a1c"
    cli = A.Session(K, CN)
    proof = cli.proof(ch)
    assert proof[1:].hex() == "6a4ac6785d5f3db899ef3a94f42a17c9"
    assert A.label(K, b"WBK2", CN, SN)[:16].hex() == "b56d4be6e014f52587193d7cc8dd89c4"
    assert srv.verify(proof)
    assert cli.seal(A.CHR_COMMAND, bytes([1, 7])).hex() == "01000000dcb9380023ee0b32df63ba7c6190dceeac9d"


def _pair():
    srv = A.Session(K, server=True)
    cli = A.Session(K, CN)
    assert srv.verify(cli.proof(srv.challenge(cli.hello(), SN)))
    return cli, srv


def test_seal_open_counters_both_directions():
    cli, srv = _pair()
    for i in range(1, 4):
        f = cli.seal(A.CHR_COMMAND, bytes([5, i]))
        assert f[:4] == i.to_bytes(4, "little") and len(f) == 2 + A.OVERHEAD
        assert srv.open(A.CHR_COMMAND, f) == bytes([5, i])
    f = srv.seal(A.CHR_STATUS, b"status")
    assert f[:4] == (1).to_bytes(4, "little")  # own counter per direction
    assert cli.open(A.CHR_STATUS, f) == b"status"
    assert cli.tx_ctr == 3 and srv.rx_ctr == 3 and cli.rx_ctr == 1


def test_replay_wrong_chr_tamper_and_gaps():
    cli, srv = _pair()
    f1, f2, f3 = (srv.seal(A.CHR_RESULT, bytes([n])) for n in (1, 2, 3))
    assert cli.open(A.CHR_RESULT, f2) == bytes([2])  # gap: fine
    assert cli.open(A.CHR_RESULT, f2) is None  # replay
    assert cli.open(A.CHR_RESULT, f1) is None  # older counter
    assert cli.open(A.CHR_STATUS, f3) is None  # moved to another characteristic (AAD)
    bad = bytearray(f3)
    bad[5] ^= 1
    assert cli.open(A.CHR_RESULT, bytes(bad)) is None  # tampered
    assert cli.open(A.CHR_RESULT, f3) == bytes([3])  # a rejected frame does not move the counter
    zero = (0).to_bytes(4, "little") + f3[4:]
    assert cli.open(A.CHR_RESULT, zero) is None
    assert cli.open(A.CHR_RESULT, b"short") is None
    assert not A.accept_counter(5, 5) and A.accept_counter(5, 9) and not A.accept_counter(0, 0)


def test_wrong_server_mac_and_wrong_proof():
    other = A.derive_key("another passphrase!")
    fake = A.Session(other, server=True)
    cli = A.Session(K, CN)
    ch = fake.challenge(cli.hello(), SN)
    assert cli.proof(ch) is None and not cli.ready  # client never answers a fake device
    assert cli.proof(ch[:-1]) is None and cli.proof(b"\x05") is None
    assert not fake.verify(cli.proof_unchecked(ch))  # the device rejects the wrong key's proof
    srv = A.Session(K, server=True)
    assert not srv.verify(bytes([A.PROOF]) + bytes(16))  # proof before any challenge
    with pytest.raises(A.AuthError):
        A.Session(K).seal(A.CHR_COMMAND, b"x")  # not authenticated


def test_passphrase_sources(monkeypatch):
    monkeypatch.delenv("WEBASTO_BLE_PASSPHRASE", raising=False)
    with pytest.raises(A.AuthError) as e:
        A.resolve_passphrase(None)
    assert "passphrase" in str(e.value) and "WEBASTO_BLE_PASSPHRASE" in str(e.value)
    assert A.resolve_passphrase("parameter phrase") == ("parameter phrase", "parameter")
    monkeypatch.setenv("WEBASTO_BLE_PASSPHRASE", "environment phrase")
    assert A.resolve_passphrase(None) == ("environment phrase", "env WEBASTO_BLE_PASSPHRASE")
    assert A.resolve_passphrase("") == ("environment phrase", "env WEBASTO_BLE_PASSPHRASE")
    assert A.resolve_passphrase("parameter phrase") == ("parameter phrase", "parameter")
    monkeypatch.setenv("WEBASTO_BLE_PASSPHRASE", "too short")
    with pytest.raises(A.AuthError) as e:
        A.resolve_passphrase(None)
    assert "too short" not in str(e.value)  # the value never shows up in a message
    with pytest.raises(A.AuthError) as e:
        A.resolve_passphrase("short one")
    assert "short one" not in str(e.value)
    assert "environment phrase" not in repr(A.Session(K))


# ---- tool flows against the fake device


def test_handshake_transcript():
    dev = FakeDevice(P.encode_status(phase=1))
    tool = _tool(dev)
    r = asyncio.run(tool.auth("sender", None))
    assert r["ok"] and r["info"]["role"] == "sender" and r["info"]["fw"] == "fw2"
    auth = [d for u, d in dev.written if u == P.AUTH_UUID]
    assert [d[0] for d in auth] == [A.HELLO, A.PROOF] and len(auth[0]) == A.HELLO_LEN and len(auth[1]) == A.PROOF_LEN
    assert dev.disconnects == 1


def test_wrong_passphrase_probe():
    dev = FakeDevice(P.encode_status(phase=1))
    tool = _tool(dev)
    r = asyncio.run(tool.auth("sender", None, wrong_passphrase=True))
    assert r["ok"] is False and r["stage"] == "challenge"
    assert r["device_answer"] == "FAIL" and r["device_dropped_link"] is True
    # without the probe the client sends no proof at all
    dev2 = FakeDevice(P.encode_status(phase=1), k=A.derive_key("device has another key"))
    r2 = asyncio.run(_tool(dev2).auth("sender", None))
    assert r2["ok"] is False and [d[0] for u, d in dev2.written if u == P.AUTH_UUID] == [A.HELLO]
    out = asyncio.run(B.guarded(_tool(dev2).read("sender"), 5))
    assert out["ok"] is False and "authentication failed" in out["error"]


def test_command_flow_with_fake_device():
    dev = FakeDevice(P.encode_status(phase=1))
    tool = _tool(dev)
    r = asyncio.run(tool.command("sender", "climate_set", 21, 90, 2))
    cmds = [d for u, d in dev.written if u == P.COMMAND_UUID]
    assert len(cmds) == 1 and cmds[0][:4] == (1).to_bytes(4, "little")  # sealed, counter 1
    assert r["sequence"] == "queued(pending) -> sent(pending) -> acked(pending) -> done(ok)"
    assert r["final_status"]["phase"] == "heating" and r["rejected_frames"] == 0
    assert dev.disconnects == 1 and not dev.connected


def test_read_watch_and_replayed_status():
    dev = FakeDevice(P.encode_status(phase=1))
    dev.replay_status = True
    tool = _tool(dev)
    r = asyncio.run(tool.read("TX"))
    assert r["info"]["role"] == "sender" and r["status"]["phase"] == "off" and r["status_len"] == len(P.encode_status(phase=1))
    w = asyncio.run(tool.watch("sender", 0.1))
    assert w["distinct"] == 1 and w["sequence"][0]["phase"] == "off"
    assert w["rejected_frames"] == 1  # the replayed status frame
    assert dev.disconnects == 2


def _hist_chunks(n_recs=3, cmd_id=1):
    import struct
    hdr = bytes([0, 0, 1, cmd_id]) + struct.pack("<HHII", n_recs, 1, 3600000, 86400000) + bytes([10, 60, 8])
    rec = bytes([0x08 | 1, 0, 0, 0, 0xC8, 0, 0x60, 1])
    data = bytes([1, 1]) + rec * n_recs
    end = bytes([2, 2]) + struct.pack("<HH", 2, n_recs) + bytes([0])
    return [hdr, data, end]


def test_history_get_flow_and_summary():
    dev = FakeDevice(P.encode_status(phase=1), role=0, history=_hist_chunks())
    tool = _tool(dev)
    r = asyncio.run(tool.command("sender", "history_get", None, None, 2))
    assert r["sequence"] == "queued(pending) -> done(ok)"
    h = r["history"]
    assert h["complete"] and h["header"]["total_records"] == 3 and h["header"]["tier2_records"] == 1
    assert h["records"] == 3 and h["valid_records"] == 3 and h["end"]["status"] == "ok"
    bad = B.summarize_history(_hist_chunks()[:1] + _hist_chunks()[2:])
    assert not bad["complete"] and bad["errors"]


def test_guarded_timeout_and_unknown_op():
    async def slow():
        await asyncio.sleep(5)

    assert "exceeded" in asyncio.run(B.guarded(slow(), 0.05))["error"]
    tool = _tool(FakeDevice(P.encode_status()))
    assert "unknown op" in asyncio.run(B.guarded(tool.command("sender", "boost", None, None, 1), 5))["error"]
