# BeatBridge web remote

`index.html` is a single-file, dependency-free phone remote (vanilla HTML/CSS/JS, works offline on a LAN).
The desktop app serves it from its built-in HTTP server; users open it by scanning a QR code.

All endpoints are same-origin and speak JSON (`Content-Type: application/json`).

## Endpoints

### `GET /api/state`

```jsonc
{
  "running": true,
  "scene": "Concert · Groove — Spectrum · Sunset",
  "section": "Groove",
  "version": "2.x",
  "config": {
    "outputMode": "DDP",            // "DDP" | "SOUND_SYNC"
    "autoShow": true,
    "showStyle": "CONCERT",         // "CONCERT" | "CLUB" | "PARTY" | "CHILL"
    "allowStrobe": true,
    "effect": "SPECTRUM",
    "palette": "Sunset",
    "mirror": false,
    "flip": false,
    "speed": 0.5,                   // 0..1, multiplier shown as 0.25 + s²·2.25
    "blur": 0.3,                    // 0..1
    "trails": 0.4,                  // 0..1
    "brightness": 0.8,              // 0..1
    "sensitivity": 0.6,             // 0..1
    "paletteShift": 0.2,            // 0..1
    "richColors": true,
    "delayMs": 180                  // 0..600
  },
  "devices": [
    { "name": "Living room", "host": "192.168.1.50", "leds": 120, "enabled": true, "online": true }
  ],
  "effects": [
    { "id": "SPECTRUM", "label": "Spectrum", "blurb": "Every frequency gets its own colour", "energy": "GROOVE" }
  ],
  "palettes": [
    { "name": "Sunset", "colors": ["#FF0844", "#FF6A00", "#FFC300", "#FF3D7F"] }
  ],
  "styles": [
    { "id": "CONCERT", "label": "Concert", "blurb": "Big moments: build-ups, drops, strobes" }
  ]
}
```

`effects[].energy` is `"CALM" | "GROOVE" | "PEAK"`; the Effects tab groups them as Chill / Groove / High energy.

### `POST /api/config`

Body: any subset of the `config` keys, for example `{"brightness": 0.65}` or
`{"effect": "FIRE", "autoShow": false}`. Returns the new state (same shape as `GET /api/state`).

### `POST /api/action`

Body: `{"action": "start" | "stop" | "shuffle" | "flash" | "next"}`. Returns the new state.

- `next`: Auto Show jumps to a new scene now.
- `flash`: white flash on the lights.
- `shuffle`: random effect and palette (Manual mode).

### `POST /api/device`

Body: `{"host": "192.168.1.50", "enabled": false}`. Returns the new state.

### `GET /api/live`

```jsonc
{
  "bands": [16 ints, 0..254],
  "beat": true,
  "volume": 0,                       // 0..255
  "rgb": "<base64 of up to 64 pixels × 3 bytes RGB>",
  "scene": "Concert · Groove — Spectrum · Sunset"
}
```

`rgb` is the strip downsampled to at most 64 pixels; the page resamples it to 48 preview dots and
applies a square-root brightness boost so dim colours stay visible.

## Client behaviour

- `/api/live` is polled about every 70 ms from a `requestAnimationFrame` loop while the page is
  visible; polling stops when `document.hidden`. On errors it backs off to 1 s and shows an
  "Offline – reconnecting…" banner until a request succeeds again.
- `/api/state` is refreshed every 2 s so several remotes stay in sync. Responses older than the latest
  POST are dropped, and values the user just changed are kept locally for 1.5 s.
- Sliders send updates debounced at about 120 ms and again on release. Toggles, chips and segmented
  controls send immediately. The UI updates optimistically.
- `beat` is treated as a rising edge (a white flash over the spectrum).

## Demo mode

The page runs on built-in fake data (animated spectrum and LEDs, a fake Auto Show) when:

- it is opened as a local file (`file://`),
- `GET /api/state` returns 404 or a non-JSON response, or
- the URL has `?demo=1`.

A "Demo" badge is shown in the header. This lets you preview the page without the desktop app.
