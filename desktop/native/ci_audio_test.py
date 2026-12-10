"""CI check for Windows audio capture, run on a GitHub runner with a virtual sound card.

1. bb-loopback.exe alone: plays a 440 Hz tone and expects the helper's header plus a
   non-silent signal.
2. The packaged app: starts BeatBridge.exe --tray, plays music-like pulses and expects
   /api/live to report sound.

Usage: python ci_audio_test.py <bb-loopback.exe> [<BeatBridge.exe>]
Exit code 0 means capture works end to end.
"""
import json
import math
import os
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import wave


def make_wav(path, seconds, pulses=False):
    rate = 48000
    with wave.open(path, "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(rate)
        buf = bytearray()
        for i in range(int(rate * seconds)):
            t = i / rate
            if pulses:   # a "kick" every 0.5 s: 60 Hz with a fast decay, plus a quiet hi-hat tone
                env = math.exp(-((t % 0.5) * 18))
                v = 0.8 * env * math.sin(2 * math.pi * 60 * t) + 0.1 * math.sin(2 * math.pi * 5000 * t)
            else:
                v = 0.4 * math.sin(2 * math.pi * 440 * t)
            s = int(max(-1, min(1, v)) * 32000)
            buf += struct.pack("<hh", s, s)
        w.writeframes(bytes(buf))


class _Player:
    def __init__(self, t): self.t = t
    def wait(self, timeout=None): self.t.join(timeout)


def play_async(path):
    """Plays a WAV on the default output. Prefers WASAPI (python-soundcard); falls back to .NET SoundPlayer."""
    try:
        import numpy as np
        import soundcard as sc
        with wave.open(path, "rb") as w:
            raw = w.readframes(w.getnframes())
        data = np.frombuffer(raw, dtype="<i2").reshape(-1, 2).astype("float32") / 32768.0

        def run():
            try:
                sc.default_speaker().play(data, samplerate=48000)
            except Exception as e:
                print("playback error:", e)
        t = threading.Thread(target=run, daemon=True)
        t.start()
        return _Player(t)
    except ImportError:
        cmd = "(New-Object Media.SoundPlayer '%s').PlaySync()" % path
        return subprocess.Popen(["powershell", "-NoProfile", "-Command", cmd])


def reference_loopback():
    """Control experiment: record the same output with python-soundcard's WASAPI loopback.
    If this also hears silence, the runner's audio (not our helper) is the problem."""
    try:
        import soundcard as sc
    except Exception as e:
        print("reference: soundcard not installed (%s)" % e)
        return None
    wav = os.path.join(tempfile.gettempdir(), "bb_ref.wav")
    make_wav(wav, 4)
    spk = sc.default_speaker()
    print("reference: default speaker =", spk)
    mic = sc.get_microphone(id=str(spk.name), include_loopback=True)
    with mic.recorder(samplerate=48000) as rec:
        pl = play_async(wav)
        time.sleep(0.8)
        data = rec.record(numframes=48000 * 2)
        pl.wait(10)
    rms = float((data ** 2).mean() ** 0.5)
    print("reference: loopback RMS %.4f" % rms)
    return rms > 0.01


def test_helper(exe):
    lst = subprocess.run([exe, "--list"], capture_output=True, text=True)
    print("helper --list:", (lst.stdout + lst.stderr).strip())
    wav = os.path.join(tempfile.gettempdir(), "bb_tone.wav")
    make_wav(wav, 6)
    p = subprocess.Popen([exe], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    header = p.stdout.readline()
    print("helper header:", header)
    ok_header = header.startswith(b"BBLOOP")
    peak = 0.0
    if ok_header:
        play_async(wav)
        t0 = time.time()
        while time.time() - t0 < 4:
            data = p.stdout.read(4 * 4800)
            n = len(data) // 4
            if n == 0:
                break
            vals = struct.unpack("<%df" % n, data[: n * 4])
            peak = max(peak, math.sqrt(sum(v * v for v in vals) / n))
    print("helper max RMS: %.4f (a 0.4 sine is ~0.28)" % peak)
    p.stdin.close()
    time.sleep(0.5)
    p.kill()
    print("helper stderr:\n" + p.stderr.read().decode(errors="replace")[:2000])
    return ok_header and peak > 0.01


def test_app(exe):
    wav = os.path.join(tempfile.gettempdir(), "bb_kicks.wav")
    make_wav(wav, 12, pulses=True)
    app = subprocess.Popen([exe, "--tray"])
    try:
        state = None
        for _ in range(40):
            time.sleep(1)
            try:
                state = json.load(urllib.request.urlopen("http://127.0.0.1:8787/api/state", timeout=2))
                break
            except Exception:
                pass
        print("app state:", json.dumps(state)[:400] if state else None)
        if not state:
            return False
        play_async(wav)
        best = 0
        beats = 0
        t0 = time.time()
        while time.time() - t0 < 9:
            live = json.load(urllib.request.urlopen("http://127.0.0.1:8787/api/live", timeout=2))
            best = max(best, sum(live.get("bands", [])))
            beats += 1 if live.get("beat") else 0
            time.sleep(0.05)
        state = json.load(urllib.request.urlopen("http://127.0.0.1:8787/api/state", timeout=2))
        print("app: max band sum %d, beat polls %d, status %r, section %r" % (best, beats, state.get("status"), state.get("section")))
        return best > 50
    finally:
        app.kill()


if __name__ == "__main__":
    try:
        ref = reference_loopback()
    except Exception as e:
        print("reference: error", e)
        ref = None
    print("REFERENCE:", {True: "PASS", False: "FAIL (runner plays no audible sound)", None: "skipped"}[ref])
    ok = test_helper(sys.argv[1])
    print("HELPER:", "PASS" if ok else "FAIL")
    if len(sys.argv) > 2:
        ok2 = test_app(sys.argv[2])
        print("APP:", "PASS" if ok2 else "FAIL")
        ok = ok and ok2
    sys.exit(0 if ok else 1)
