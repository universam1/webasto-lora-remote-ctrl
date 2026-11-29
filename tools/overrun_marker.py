#!/usr/bin/env python3
"""Overrun ground truth for the drive test: hold the space bar while the car is in overrun.

Overrun (Schub) = in gear, clutch engaged, no accelerator: the car drives the engine and the
injection is cut. Press space when overrun begins, release it when it ends (accelerator,
clutch or standstill).

A terminal cannot report key releases, so this serves a small page on 127.0.0.1 and the
browser reports keydown/keyup. Each edge is stored with the host clock (time.time()), the
same clock as the host timestamps in the CAN capture .log, so both line up directly.

Usage:
    python3 tools/overrun_marker.py [name]      # then open http://127.0.0.1:8765
Output:
    mcp-can-capture/captures/<name>.overrun.jsonl   (one line per edge)
"""
import datetime
import http.server
import json
import pathlib
import sys
import threading
import time

PORT = 8765
ROOT = pathlib.Path(__file__).resolve().parent.parent
NAME = sys.argv[1] if len(sys.argv) > 1 else "drive_" + datetime.datetime.now().strftime("%Y-%m-%d_%H%M")
OUT = ROOT / "mcp-can-capture" / "captures" / f"{NAME}.overrun.jsonl"

lock = threading.Lock()
state = {"on": False, "since": None, "count": 0}

PAGE = """<!doctype html><html lang="de"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Schub-Marker</title>
<style>
:root{--off:#1d2b3a;--on:#e8630a;--text:#f3f6f9}
html,body{margin:0;height:100%;background:var(--off);color:var(--text);
 font:600 20px/1.3 system-ui,sans-serif;transition:background .08s}
body.on{background:var(--on)}
main{height:100%;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:18px;text-align:center;padding:16px;box-sizing:border-box}
#state{font-size:min(22vw,180px);font-weight:800;letter-spacing:-.02em}
#time{font-size:42px;font-variant-numeric:tabular-nums}
#info{opacity:.8}
#warn{display:none;background:#b3261e;padding:10px 16px;border-radius:8px}
body.blurred #warn{display:block}
ol{max-height:30vh;overflow:auto;margin:0;padding-left:1.4em;text-align:left;font-weight:400;font-size:16px;opacity:.85}
</style></head><body>
<main>
<div id="warn">Fenster hat keinen Fokus. Einmal hineinklicken.</div>
<div id="state">KEIN SCHUB</div>
<div id="time">–</div>
<div id="info">Leertaste halten = Schub. Phasen: <span id="count">0</span> · Datei: __OUT__</div>
<ol id="log" reversed></ol>
</main>
<script>
var held=false,since=null,count=0;
function send(ev,why){
  var t=new Date();
  fetch('/mark',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify({event:ev,why:why||''})})
  .then(function(r){return r.json()}).then(function(j){
    var li=document.createElement('li');
    li.textContent=t.toLocaleTimeString()+'  '+(ev==='start'?'Schub Start':'Schub Ende'+(j.duration_s!=null?' ('+j.duration_s.toFixed(1)+' s)':''))+(why?' ['+why+']':'');
    document.getElementById('log').prepend(li);
  }).catch(function(){alert('Server nicht erreichbar, Markierung verloren');});
}
function set(on,why){
  if(on===held)return;
  held=on;document.body.classList.toggle('on',on);
  document.getElementById('state').textContent=on?'SCHUB':'KEIN SCHUB';
  if(on){since=performance.now();count++;document.getElementById('count').textContent=count;}
  send(on?'start':'end',why);
}
addEventListener('keydown',function(e){if(e.code==='Space'){e.preventDefault();if(!e.repeat)set(true);}});
addEventListener('keyup',function(e){if(e.code==='Space'){e.preventDefault();set(false);}});
addEventListener('blur',function(){document.body.classList.add('blurred');set(false,'Fokus verloren');});
addEventListener('focus',function(){document.body.classList.remove('blurred');});
if(!document.hasFocus())document.body.classList.add('blurred');
setInterval(function(){document.getElementById('time').textContent=held?((performance.now()-since)/1000).toFixed(1)+' s':new Date().toLocaleTimeString();},100);
</script></body></html>"""


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body, ctype):
        b = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        if self.path in ("/", "/index.html"):
            self._send(200, PAGE.replace("__OUT__", OUT.name), "text/html; charset=utf-8")
        else:
            self._send(404, "not found", "text/plain")

    def do_POST(self):
        if self.path != "/mark":
            return self._send(404, "not found", "text/plain")
        t = time.time()
        try:
            req = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        except ValueError:
            return self._send(400, "bad json", "text/plain")
        ev = req.get("event")
        if ev not in ("start", "end"):
            return self._send(400, "bad event", "text/plain")
        with lock:
            dur = None
            if ev == "start":
                state.update(on=True, since=t, count=state["count"] + 1)
            else:
                dur = (t - state["since"]) if state["since"] else None
                state.update(on=False, since=None)
            rec = {"label": "Schub Start" if ev == "start" else "Schub Ende", "event": ev,
                   "phase": state["count"], "host_time": t,
                   "host_iso": datetime.datetime.fromtimestamp(t, datetime.timezone.utc).isoformat(),
                   "duration_s": round(dur, 3) if dur is not None else None,
                   "why": req.get("why", "")}
            with OUT.open("a") as f:
                f.write(json.dumps(rec) + "\n")
        print(f"{datetime.datetime.fromtimestamp(t):%H:%M:%S.%f}"[:-3], rec["label"],
              f"#{rec['phase']}", f"{dur:.1f} s" if dur is not None else "", rec["why"], flush=True)
        self._send(200, json.dumps({"ok": True, "duration_s": dur}), "application/json")


def main():
    OUT.parent.mkdir(parents=True, exist_ok=True)
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print(f"Schub-Marker: http://127.0.0.1:{PORT}  ->  {OUT}", flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
