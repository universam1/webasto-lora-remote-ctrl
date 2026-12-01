#!/usr/bin/env python3
"""Supply current of a board from a Hantek 6022BE across a shunt (h6022 app, WebSocket /ws).

CH1 probes the supply before the shunt, CH2 after it, both against the common ground:
    I = (CH1 - CH2 - offset) / R_shunt
`offset` is the CH1-CH2 reading with both probe tips on the same node (calibration).

The h6022 engine publishes, in auto mode, the newest `record_length` samples as one frame, so a
frame is gapless. Set record_length = seconds * sample_rate first (MCP set_config), then:

    tools/current_profile.py grab  out.npz --seconds 20      # waits for the next full frame
    tools/current_profile.py stats out.npz [--plot out.png]  # current, code occupancy, events

8-bit ADC: one code is about 79 mV at the probe tip (x10 probe, 1 V range), i.e. about 53 mA with
1.5 Ohm. A mean below one code is only meaningful when both channels toggle between codes (noise
acts as dither); `stats` prints the share of the most frequent code per channel as a check.
"""

from __future__ import annotations

import argparse
import struct
import sys
import time

import numpy as np

SHUNT_OHM = 1.5
OFFSET_V = 0.0750  # CH1-CH2 with both tips on the same node, 2026-12-01, x10, 1 V range
MAGIC = b"H6022WS1"
HEADER_FMT = "<8sQddIBB2x"
HEADER_LEN = struct.calcsize(HEADER_FMT)


def grab(url: str, seconds: float, out: str) -> None:
    from websockets.sync.client import connect

    t_start = time.time()
    with connect(url, max_size=None, open_timeout=10) as ws:
        while True:
            data = ws.recv(timeout=seconds + 30)
            if not isinstance(data, bytes):
                continue
            magic, seq, fs, t0, n, chans, trig = struct.unpack_from(HEADER_FMT, data)
            if magic != MAGIC or chans != 2:
                continue
            if n / fs < seconds * 0.98:
                print(f"frame {seq}: only {n / fs:.2f} s, set record_length first", file=sys.stderr)
                sys.exit(2)
            # the frame must have been filled entirely after we started waiting
            if time.time() - t_start < n / fs:
                continue
            s = np.frombuffer(data, dtype="<f4", count=n * 2, offset=HEADER_LEN)
            np.savez_compressed(out, ch1=s[:n], ch2=s[n:], fs=fs, t_end=time.time())
            print(f"saved {out}: {n} samples/ch, {n / fs:.2f} s at {fs:.0f} S/s (frame {seq})")
            return


def load(path: str):
    if path.endswith(".npy"):
        a = np.load(path)
        return a[:, 0].astype(np.float64), a[:, 1].astype(np.float64), 100000.0, None
    z = np.load(path)
    return z["ch1"].astype(np.float64), z["ch2"].astype(np.float64), float(z["fs"]), float(z["t_end"])


def occupancy(x: np.ndarray) -> tuple[float, int]:
    _, counts = np.unique(np.round(x, 4), return_counts=True)
    return counts.max() / counts.sum(), len(counts)


def stats(path: str, plot: str | None, offset: float, thresh_ma: float, t_from: float, t_to: float | None):
    ch1, ch2, fs, _ = load(path)
    a = int(t_from * fs)
    b = len(ch1) if t_to is None else int(t_to * fs)
    ch1, ch2 = ch1[a:b], ch2[a:b]
    i_ma = (ch1 - ch2 - offset) / SHUNT_OHM * 1000.0
    v_load = ch2
    n = len(i_ma)
    dur = n / fs
    o1, k1 = occupancy(ch1)
    o2, k2 = occupancy(ch2)
    p_mw = i_ma * v_load  # mA * V = mW
    print(f"{path}: {dur:.2f} s, {fs:.0f} S/s")
    print(f"  mean current     {i_ma.mean():8.1f} mA   (median of 100 ms means "
          f"{np.median(i_ma[: n // int(fs / 10) * int(fs / 10)].reshape(-1, int(fs / 10)).mean(1)):.1f} mA)")
    print(f"  supply before    {ch1.mean():8.3f} V, after shunt {ch2.mean():.3f} V")
    print(f"  mean power load  {p_mw.mean():8.1f} mW, charge {i_ma.mean() * dur / 3.6:.2f} uAh over the window")
    print(f"  top code share   CH1 {o1 * 100:5.1f} % of {k1} codes, CH2 {o2 * 100:5.1f} % of {k2} codes"
          + ("   << dither weak, mean uncertain" if max(o1, o2) > 0.95 else ""))
    # supply wander: CH1 alone changing code shifts the computed current without a load change
    step = 1.0 / fs
    win = int(fs / 10)
    m1 = ch1[: n // win * win].reshape(-1, win).mean(1)
    m2 = ch2[: n // win * win].reshape(-1, win).mean(1)
    print(f"  100 ms means     CH1 std {m1.std() * 1000:.1f} mV, CH2 std {m2.std() * 1000:.1f} mV, "
          f"corr {np.corrcoef(m1, m2)[0, 1]:.2f}")
    # events: runs above the threshold (1 ms smoothing)
    k = max(1, int(fs / 1000))
    sm = np.convolve(i_ma, np.ones(k) / k, mode="same")
    above = sm > thresh_ma
    edges = np.flatnonzero(np.diff(above.astype(np.int8)))
    starts = edges[::2] + 1 if above[0] == 0 else np.r_[0, edges[1::2] + 1]
    ev = []
    for s in starts:
        e = s + np.argmax(~above[s:]) if (~above[s:]).any() else n
        if (e - s) * step < 0.0005:
            continue
        q_uc = (i_ma[s:e].sum() * step)  # mA*s = mC
        ev.append((s * step, (e - s) * step * 1000, i_ma[s:e].mean(), sm[s:e].max(), q_uc))
    # merge events closer than 20 ms
    merged = []
    for e in ev:
        if merged and e[0] - (merged[-1][0] + merged[-1][1] / 1000) < 0.02:
            t, d, m, pk, q = merged[-1]
            nd = (e[0] + e[1] / 1000 - t) * 1000
            merged[-1] = (t, nd, (q + e[4]) / (nd / 1000), max(pk, e[3]), q + e[4])
        else:
            merged.append(e)
    print(f"  events > {thresh_ma:.0f} mA (1 ms avg): {len(merged)}")
    for t, d, m, pk, q in merged[:40]:
        print(f"    t={t:8.3f} s  {d:8.1f} ms  mean {m:6.0f} mA  peak {pk:6.0f} mA  charge {q:8.2f} mC")
    if len(merged) > 40:
        print("    ...")
    if plot:
        import matplotlib

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt

        t = np.arange(n) / fs + t_from
        k10 = max(1, int(fs / 100))
        sm10 = np.convolve(i_ma, np.ones(k10) / k10, mode="same")
        fig, ax = plt.subplots(2, 1, figsize=(12, 6), sharex=True, gridspec_kw={"height_ratios": [3, 1]})
        ax[0].plot(t, sm, lw=0.4, color="#9db4d6", label="1 ms mean")
        ax[0].plot(t, sm10, lw=1.0, color="#1f4e8c", label="10 ms mean")
        ax[0].axhline(i_ma.mean(), color="#c0392b", lw=0.8, ls="--", label=f"mean {i_ma.mean():.1f} mA")
        ax[0].set_ylabel("current [mA]")
        ax[0].legend(loc="upper right", fontsize=8)
        ax[0].grid(alpha=0.3)
        ax[1].plot(t, ch1, lw=0.4, label="CH1 before shunt")
        ax[1].plot(t, ch2, lw=0.4, label="CH2 after shunt")
        ax[1].set_ylabel("[V]")
        ax[1].set_xlabel("time [s]")
        ax[1].legend(loc="upper right", fontsize=8)
        ax[1].grid(alpha=0.3)
        fig.suptitle(path.split("/")[-1])
        fig.tight_layout()
        fig.savefig(plot, dpi=110)
        print(f"  plot {plot}")


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    g = sub.add_parser("grab")
    g.add_argument("out")
    g.add_argument("--seconds", type=float, required=True)
    g.add_argument("--url", default="ws://127.0.0.1:6022/ws?max_fps=1")
    s = sub.add_parser("stats")
    s.add_argument("path")
    s.add_argument("--plot")
    s.add_argument("--offset", type=float, default=OFFSET_V)
    s.add_argument("--thresh", type=float, default=100.0, help="event threshold in mA")
    s.add_argument("--from", dest="t_from", type=float, default=0.0)
    s.add_argument("--to", dest="t_to", type=float)
    a = p.parse_args()
    if a.cmd == "grab":
        grab(a.url, a.seconds, a.out)
    else:
        stats(a.path, a.plot, a.offset, a.thresh, a.t_from, a.t_to)


if __name__ == "__main__":
    main()
