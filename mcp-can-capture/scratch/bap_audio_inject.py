"""One-shot: inject one BAP status message (LSG 0x31, fct 0x15, cell type 03) on 0x66C.

Copies the layout the CAN box sends for "USB" byte for byte, only the text differs.
Sends right after the box's own segmented 0x66C message ends (frame starting C2),
4 frames 20 ms apart, then returns the device to listen-only (also on error).
Usage: venv/bin/python scratch/bap_audio_inject.py TEXT [--dry-run]
"""
import sys, time
from webasto_can_capture import gvret
from webasto_can_capture.server import CanSniffer
from webasto_can_capture.analysis import Frame

PORT = "/dev/ttyCANSNIFF"
ID = 0x66C


def frames_for(text: str) -> list[bytes]:
    t = text.encode("ascii")
    if not 1 <= len(t) <= 20:
        raise SystemExit("text must be 1..20 ASCII chars")
    # payload after the 2-byte BAP header: type 03, text, 00, spaces; same total as the box (25 bytes)
    body = bytes([0x03]) + t + b"\x00"
    body = body + b" " * (25 - 2 - len(body)) + b"\x00\x00"
    payload = bytes([0x4C, 0x55]) + body  # 27 bytes, as observed
    assert len(payload) == 27
    out = [bytes([0x80, 0x18]) + payload[0:6]]
    rest = payload[6:]
    for i in range(3):
        out.append(bytes([0xC0 | i]) + rest[i * 7:(i + 1) * 7])
    return out


def main() -> None:
    text = sys.argv[1]
    dry = "--dry-run" in sys.argv
    fr = frames_for(text)
    for f in fr:
        print(f"{ID:03X}#{f.hex().upper()}")
    # sanity: the USB variant must match the observed box frames exactly
    ref = ["80184C5503555342", "C000202020202020", "C120202020202020", "C220202020200000"]
    assert [f.hex().upper() for f in frames_for("USB")] == ref, "layout differs from observed box frames"
    if dry:
        return
    s = CanSniffer()
    print(s.connect(PORT, 100000))
    try:
        # the device must stream frames before anything else happens
        t_end = time.time() + 5
        while time.time() < t_end and s.total_rx < 200:
            time.sleep(0.1)
        if s.total_rx < 200 or s.state.status is None:
            raise SystemExit(f"device not streaming (rx={s.total_rx}, status={s.state.status}); nothing sent")
        print(s.start_capture(f"bap_inject_{int(time.time())}"))
        time.sleep(2)
        print(s.enable_tx(True))
        if not s.tx_session_enabled:
            raise SystemExit("TX not armed; nothing sent")
        print(s.mark_event(f"vor_inject {text}"))
        s._set_device_tx(True)
        try:
            seen = s.total_rx
            # wait up to 3 s for the end of a box message on 0x66C (frame starting C2)
            deadline = time.time() + 3
            trig = False
            while time.time() < deadline and not trig:
                with s._lock:
                    recent = list(s.ring)[-50:]
                for e in recent:
                    if e.frame.can_id == ID and e.frame.data[:1] == b"\xC2" and time.time() - e.host_time < 0.05:
                        trig = True
                        break
                time.sleep(0.002)
            print("trigger:", trig)
            for f in fr:
                s._write(gvret.encode_tx_frame(ID, f))
                ts, _ = s.device_now_us()
                with s._lock:
                    if s.capture:
                        s._write_capture_frame(Frame(ts, ID, False, "Tx", 0, f))
                        s.capture.tx += 1
                time.sleep(0.02)
            time.sleep(0.05)
        finally:
            s._set_device_tx(False)
        print(s.mark_event(f"nach_inject {text}"))
        time.sleep(10)
        print(s.stats(5))
    finally:
        try:
            s.enable_tx(False)
        except Exception as e:
            print("enable_tx(False) failed:", e)
        print(s.stop_capture() if s.capture else "")
        print(s.disconnect())


if __name__ == "__main__":
    main()
