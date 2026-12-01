#!/usr/bin/env python3
"""BAP decoder for candump -L captures (mcp-can-capture/captures/*.log).

Reassembles VW BAP messages with the same rules as lib/webasto_core/bap_reassembly.h and prints
a summary per (CAN ID, LSG, function, opcode) or the message stream of one ID.

  python3 tools/bap_decode.py CAPTURE.log                 # summary of all BAP IDs
  python3 tools/bap_decode.py CAPTURE.log --id 6DA        # every message of one ID, with time
  python3 tools/bap_decode.py CAPTURE.log --id 6DA --lsg 0x0A --fct 0x10 --changes
"""
import argparse
import collections
import re
import sys

BAP_IDS = {0x62C: "MDI_02", 0x63B: "Telefon_03", 0x66C: "AUDIO", 0x66F: "Telefon_04", 0x67A: "Anzeige_02",
           0x67C: "ASG_07", 0x67D: "NAVI", 0x6C7: "ASG_03", 0x6CA: "ASG_04", 0x6CB: "ASG_05",
           0x6D2: "Telefon_01", 0x6D5: "Telefon_02", 0x6DA: "OPS"}
OPC = ["Set", "Get", "SetGet", "HeartbeatStatus", "Status", "StatusAck", "Ack", "Error"]
TIMEOUT = 0.5
LINE = re.compile(r"\((\d+\.\d+)\)\s+\S+\s+([0-9A-Fa-f]+)#([0-9A-Fa-f]*)")


def frames(path):
    with open(path) as f:
        for ln in f:
            m = LINE.match(ln)
            if m:
                yield float(m.group(1)), int(m.group(2), 16), bytes.fromhex(m.group(3))


def reassemble(path, want_ids):
    slots = {}
    first = None
    for ts, cid, d in frames(path):
        if cid not in want_ids or len(d) < 2:
            continue
        first = first or ts
        t = ts - first
        if d[0] & 0x80 == 0:
            yield t, cid, 0, d[0], d[1], d[2:]
            continue
        ch = (d[0] >> 4) & 3
        key = (cid, ch)
        if d[0] & 0x40 == 0:  # start
            want = ((d[0] & 0x0F) << 8) | d[1]
            if len(d) < 4:
                continue
            hdr = (d[2], d[3])
            body = bytes(d[4:])
            if want <= len(body):
                yield t, cid, ch, hdr[0], hdr[1], body[:want]
                slots.pop(key, None)
            else:
                slots[key] = [t, want, hdr, bytearray(body), 0]
        else:  # continuation
            s = slots.get(key)
            if not s or t - s[0] > TIMEOUT:
                slots.pop(key, None)
                continue
            seq = d[0] & 0x0F
            if seq != (s[4] + 1) & 0x0F:
                slots.pop(key, None)
                continue
            s[4] = seq
            s[0] = t
            s[3] += d[1:]
            if len(s[3]) >= s[1]:
                yield t, cid, ch, s[2][0], s[2][1], bytes(s[3][:s[1]])
                slots.pop(key, None)


def split(h0, h1):
    return (h0 >> 4) & 7, ((h0 & 0x0F) << 2) | (h1 >> 6), h1 & 0x3F


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("capture")
    ap.add_argument("--id")
    ap.add_argument("--lsg")
    ap.add_argument("--fct")
    ap.add_argument("--changes", action="store_true", help="print only messages whose payload changed")
    a = ap.parse_args()
    ids = {int(a.id, 16)} if a.id else set(BAP_IDS)
    lsg_f = int(a.lsg, 0) if a.lsg else None
    fct_f = int(a.fct, 0) if a.fct else None
    if a.id:
        last = {}
        for t, cid, ch, h0, h1, pl in reassemble(a.capture, ids):
            op, lsg, fct = split(h0, h1)
            if (lsg_f is not None and lsg != lsg_f) or (fct_f is not None and fct != fct_f):
                continue
            k = (lsg, fct, op)
            if a.changes and last.get(k) == pl:
                continue
            last[k] = pl
            print(f"{t:9.3f}  {cid:03X} ch{ch} lsg=0x{lsg:02X} fct=0x{fct:02X} {OPC[op]:<15} {len(pl):2d}  {pl.hex(' ')}")
        return
    summ = collections.OrderedDict()
    for t, cid, ch, h0, h1, pl in reassemble(a.capture, ids):
        op, lsg, fct = split(h0, h1)
        k = (cid, lsg, fct, op)
        e = summ.setdefault(k, [0, set(), pl, t, t])
        e[0] += 1
        e[1].add(pl)
        e[4] = t
    print(f"{'ID':>4} {'name':<10} {'lsg':>4} {'fct':>4} {'opcode':<15} {'n':>5} {'distinct':>8}  example")
    for (cid, lsg, fct, op), (n, dist, ex, t0, t1) in sorted(summ.items()):
        print(f"{cid:03X}  {BAP_IDS.get(cid, ''):<10} 0x{lsg:02X} 0x{fct:02X} {OPC[op]:<15} {n:5d} {len(dist):8d}  {ex[:16].hex(' ')}")


if __name__ == "__main__":
    main()
