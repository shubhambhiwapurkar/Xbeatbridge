#!/usr/bin/env python3
"""A fake WLED for developing BeatBridge without hardware.

Serves the JSON API (state/info/effects/palettes/presets, POST merges into state), WLED's own
web UI if you point --ui at a folder with WLED's wled00/data files (index.htm, index.js, ...),
and listens for DDP on UDP 4048: while frames arrive, info.live is true like a real WLED.

    python3 tools/mock_wled.py --port 8080 [--ui path/to/wled00/data]
"""
import argparse
import json
import os
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

EFFECTS = ["Solid", "Blink", "Breathe", "Wipe", "Wipe Random", "Random Colors", "Sweep", "Dynamic", "Colorloop",
           "Rainbow", "Scan", "Scan Dual", "Fade", "Theater", "Theater Rainbow", "Running", "Saw", "Twinkle",
           "Dissolve", "Dissolve Rnd", "Sparkle", "Sparkle Dark", "Sparkle+", "Strobe", "Strobe Rainbow",
           "Strobe Mega", "Blink Rainbow", "Android", "Chase", "Chase Random", "Chase Rainbow", "Chase Flash",
           "Fire 2012", "Ripple", "Gravcenter", "Gravcentric", "Gravimeter", "Juggles", "Matripix", "Midnoise",
           "Noisefire", "Freqwave", "Freqmatrix", "Waterfall", "Puddles", "Pixels", "Ripple Peak", "DJ Light"]
PALETTES = ["Default", "* Random Cycle", "* Color 1", "* Colors 1&2", "* Color Gradient", "* Colors Only",
            "Party", "Cloud", "Lava", "Ocean", "Forest", "Rainbow", "Rainbow Bands", "Sunset", "Rivendell",
            "Breeze", "Red & Blue", "Yellowout", "Analogous", "Splash", "Pastel", "Sunset 2", "Beach", "Vintage"]

state = {"on": True, "bri": 128, "transition": 7, "ps": -1, "pl": -1, "lor": 0, "mainseg": 0,
         "nl": {"on": False, "dur": 60, "mode": 1, "tbri": 0, "rem": -1},
         "udpn": {"send": False, "recv": True, "sgrp": 1, "rgrp": 1},
         "seg": [{"id": 0, "start": 0, "stop": 60, "len": 60, "grp": 1, "spc": 0, "of": 0, "on": True, "frz": False,
                  "bri": 255, "cct": 127, "set": 0, "n": "", "col": [[255, 160, 0], [0, 0, 0], [0, 0, 0]], "fx": 0,
                  "sx": 128, "ix": 128, "pal": 0, "c1": 128, "c2": 128, "c3": 16, "sel": True, "rev": False,
                  "mi": False, "o1": False, "o2": False, "o3": False, "si": 0, "m12": 0},
                 {"id": 1, "start": 60, "stop": 120, "len": 60, "grp": 1, "spc": 0, "of": 0, "on": True, "frz": False,
                  "bri": 255, "cct": 127, "set": 0, "n": "Shelf", "col": [[0, 80, 255], [0, 0, 0], [0, 0, 0]], "fx": 9,
                  "sx": 128, "ix": 128, "pal": 6, "c1": 128, "c2": 128, "c3": 16, "sel": False, "rev": False,
                  "mi": False, "o1": False, "o2": False, "o3": False, "si": 0, "m12": 0}]}
presets = {"0": {}, "1": {"n": "Cozy", "ql": "C", "on": True, "bri": 90},
           "2": {"n": "Party", "ql": "P", "on": True, "bri": 255}, "3": {"n": "Night", "on": True, "bri": 10}}
ddp = {"last": 0.0, "frames": 0, "from": ""}
started = time.time()


def info(name):
    live = time.time() - ddp["last"] < 2.5 and state.get("lor", 0) == 0
    return {"ver": "0.15.0-mock", "vid": 2412100, "leds": {"count": 120, "pwr": 420, "fps": 42, "maxpwr": 850, "maxseg": 32,
            "seglc": [1, 1], "lc": 1, "rgbw": False, "wv": 0, "cct": 0}, "str": False, "name": name, "udpport": 21324,
            "live": live, "liveseg": -1, "lm": ("DDP " + ddp["from"]) if live else "", "lip": ddp["from"] if live else "",
            "ws": -1, "fxcount": len(EFFECTS), "palcount": len(PALETTES), "cpalcount": 0, "maps": [{"id": 0}],
            "wifi": {"bssid": "00:11:22:33:44:55", "rssi": -58, "signal": 84, "channel": 6},
            "fs": {"u": 12, "t": 983, "pmt": 0}, "ndc": 0, "arch": "esp32", "core": "v3.3.6", "lwip": 0,
            "freeheap": 150000, "uptime": int(time.time() - started), "time": time.strftime("%Y-%m-%d, %H:%M:%S"),
            "opt": 79, "brand": "WLED", "product": "FOSS", "mac": "aabbccddeeff", "ip": "127.0.0.1",
            "u": {"AudioReactive": ["<button>on</button>"]}}


def merge(dst, src):
    for k, v in src.items():
        if k == "seg":
            segs = v if isinstance(v, list) else [v]
            for s in segs:
                sid = s.get("id", state["mainseg"])
                for seg in state["seg"]:
                    if seg["id"] == sid:
                        for sk, sv in s.items():
                            if sk == "col":
                                for i, c in enumerate(sv):
                                    if isinstance(c, list) and c:
                                        seg["col"][i] = c[:3]
                            elif sk != "id":
                                seg[sk] = sv
        elif k == "nl" and isinstance(v, dict):
            dst["nl"].update(v)
        elif k == "on" and v == "t":
            dst["on"] = not dst["on"]
        elif k == "ps" and str(v) in presets:
            dst["ps"] = int(v)
            dst.update({kk: vv for kk, vv in presets[str(v)].items() if kk in ("on", "bri")})
        elif k not in ("v", "rb", "time"):
            dst[k] = v


class H(BaseHTTPRequestHandler):
    server_version = "WLED-mock"

    def log_message(self, *a):
        pass

    def send(self, code, body, ctype="application/json"):
        data = body if isinstance(body, bytes) else body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        p = self.path.split("?")[0]
        name = self.server.name
        if p in ("/json", "/json/"):
            return self.send(200, json.dumps({"state": state, "info": info(name), "effects": EFFECTS, "palettes": PALETTES}))
        if p == "/json/si":
            return self.send(200, json.dumps({"state": state, "info": info(name)}))
        if p == "/json/state":
            return self.send(200, json.dumps(state))
        if p == "/json/info":
            return self.send(200, json.dumps(info(name)))
        if p == "/json/effects":
            return self.send(200, json.dumps(EFFECTS))
        if p == "/json/palettes":
            return self.send(200, json.dumps(PALETTES))
        if p == "/json/fxdata":
            return self.send(200, json.dumps(["" for _ in EFFECTS]))
        if p == "/json/palx":
            return self.send(200, json.dumps({"m": 0, "p": {}}))
        if p == "/json/nodes":
            return self.send(200, json.dumps({"nodes": []}))
        if p == "/json/cfg":
            return self.send(200, json.dumps({"id": {"name": name}}))
        if p == "/presets.json":
            return self.send(200, json.dumps(presets))
        if p.startswith("/settings"):
            page = p[len("/settings"):].strip("/") or "main"
            return self.send(200, "<!DOCTYPE html><html><body style='background:#222;color:#fff;font-family:sans-serif'>"
                             "<h2>WLED settings (mock): %s</h2><p>A real WLED shows its %s page here.</p>"
                             "<a style='color:#fa0' href='/settings'>Back</a></body></html>" % (page, page), "text/html")
        ui = self.server.ui
        f = "index.htm" if p == "/" else p.lstrip("/")
        if ui and os.path.isfile(os.path.join(ui, f)) and ".." not in f:
            ctype = {"htm": "text/html", "js": "application/javascript", "css": "text/css"}.get(f.rsplit(".", 1)[-1], "text/plain")
            with open(os.path.join(ui, f), "rb") as fh:
                return self.send(200, fh.read(), ctype)
        if p == "/":
            return self.send(200, "<html><body>WLED mock (no --ui folder)</body></html>", "text/html")
        self.send(404, "Not found", "text/plain")

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)) or 0)
        p = self.path.split("?")[0]
        if p.startswith("/json"):
            try:
                merge(state, json.loads(body or b"{}"))
            except Exception as e:
                return self.send(400, json.dumps({"error": str(e)}))
            self.server.posts.append(body.decode(errors="replace"))
            return self.send(200, json.dumps(state) if b'"v"' in body else '{"success":true}')
        self.send(404, "Not found", "text/plain")


def ddp_listener(port):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("0.0.0.0", port))
    while True:
        data, addr = s.recvfrom(2048)
        if len(data) >= 10 and data[0] & 0xC0 == 0x40:
            ddp["last"] = time.time()
            ddp["from"] = addr[0]
            if data[0] & 0x01:
                ddp["frames"] += 1


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--ddp", type=int, default=4048)
    ap.add_argument("--name", default="Mock WLED")
    ap.add_argument("--ui", default=None, help="folder with WLED's web UI files (wled00/data)")
    a = ap.parse_args()
    threading.Thread(target=ddp_listener, args=(a.ddp,), daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", a.port), H)
    srv.name, srv.ui, srv.posts = a.name, a.ui, []
    print("mock WLED on http://127.0.0.1:%d (DDP %d)" % (a.port, a.ddp), flush=True)
    srv.serve_forever()
