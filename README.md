# BeatBridge: your music → WLED light show

Music-reactive lights for **WLED**, LedFx-style, with a concert-style **Auto Show** that directs
the lights for you. Two apps share one show engine:

- **Windows app**: lights up every WLED on the network from whatever the PC plays (Spotify,
  YouTube, games…). It sits in the tray, can start with Windows, and has a phone remote that
  needs no install.
- **Android app**: works from whatever the phone plays, even on **Bluetooth earphones**. It also
  has an experimental **AI DJ**.

## Download

Every push to `main` builds everything on GitHub Actions and publishes a release.
**Releases → Latest** always has:

| File | For |
|---|---|
| `BeatBridge-x.y.z-setup.exe` | Windows installer (per-user, no admin needed). **Start here.** |
| `BeatBridge-x.y.z.msi` | The same, as an MSI |
| `BeatBridge-x.y.z-portable.zip` | No install: unzip, then run `BeatBridge.exe` |
| `BeatBridge-x.y.z.apk` | Android 10+ |

> The installers aren't code-signed yet. If Windows says **"Windows protected your PC"**, click
> **More info → Run anyway**. If Windows asks whether BeatBridge may use **private networks**,
> click **Allow**. The phone remote and WLED discovery need it.

## Windows: 30-second start

1. Install and open BeatBridge.
2. It finds your WLEDs by itself and the show starts as soon as music plays. That's it.
3. Optional:
   - **Lights**: add a WLED by IP, or switch individual lights on and off.
   - **Phone remote**: scan the QR code with your phone to control the show from the sofa.
   - **Settings → Start with Windows**: runs quietly in the tray after sign-in.
   - **AI DJ** (experimental): reads what Windows is playing (Spotify, browser tabs, media apps)
     and matches the show style and colours to each song. Type requests like "more energy",
     "make it purple", "no strobes", "skip" or "play Daft Punk", here or in the phone remote.

Opening BeatBridge a second time just brings the running window forward, so two copies never
fight over the lights.

How it hears the PC: a small bundled helper (`bb-loopback.exe`, source in `desktop/native/`)
uses Windows' WASAPI loopback, the official way to capture "what you hear". There are no virtual
cables or drivers, and audio never leaves the PC.

## Android

1. Install the APK and open BeatBridge. It finds your WLED.
2. Tap **Start the show**. Android asks to "start recording or casting"; that's how it lets an app
   hear other apps' audio. Only audio is captured, never the screen, and nothing is saved or sent.
3. Wearing Bluetooth earphones? In **Setup**, tap along to the beat to calibrate the delay.

**Listen to** (Setup):

| Source | Notes |
|---|---|
| **Phone audio** (default) | Best quality. Asks permission once per start. |
| **No-prompt β** | Experimental. Uses Android's old Visualizer API, so there's no prompt. Lower resolution (~20 updates/s); some phones only return silence. |
| **Microphone** | Hears the room (speakers, not earphones). |

**Battery saver** lowers the analysis rate by about a third and drops the Wi-Fi low-latency lock. The lights stay
in time; animations are a bit less smooth.

### AI DJ (experimental, DJ tab)

- **Follows your music app:**
  - Reads the song title, artist and app through Android's *notification access*. Grant it once
    from the DJ tab.
  - On Android 13+ with an APK install, first enable *Settings → Apps → BeatBridge → ⋮ → Allow
    restricted settings*.
- **Picks the look per song:** show style plus palettes, with an "Up next" suggestion.
  - Built-in rules (genre words plus measured energy) work on every phone.
  - Phones with **Gemini Nano** (Pixel 9/10, Galaxy S25/S26 and others with AICore) refine the
    pick with on-device AI. Nothing goes to the cloud.
  - Android only lets apps use Nano while the app is on screen, so the DJ asks the AI when you
    open the app and uses its rules in the background.
- **Talk to it:** hold the mic button and say, or type:
  - "more energy", "calm it down", "make it blue", "no strobes"
  - "meteors", "brighter", "flash", "skip", "play Daft Punk".
- **Next song:**
  - Android has **no API to add a song to another app's queue**. Instead the DJ asks your music
    app to *play-from-search* its pick right as the current song ends.
  - That works in Spotify, YouTube Music, Poweramp and most players that support Android's
    media-session search. True queueing in Spotify would need its SDK plus a developer key and a
    Premium login, which is on the roadmap.

## WLED controls built in

You don't need the separate WLED app. Open a light from **Lights → Control** (Windows) or tap its
name on the Live tab (Android):

- **Controls**: power, brightness, colours (three colour slots), all of WLED's own effects and
  palettes with search, speed and intensity, presets, nightlight, reverse and mirror, per-segment
  on/off and brightness.
- **WLED app**: WLED's complete web app embedded in BeatBridge. Everything the official app does,
  including segments, the colour wheel and saving presets.
- **Settings**: WLED's own setting pages (Wi-Fi, LED preferences, 2D, sync, time and macros,
  usermods, security), firmware update and reboot.

While BeatBridge's music show is streaming (DDP), WLED shows that instead of its own effects.
The WLED screen says so and offers to pause the show. The phone remote's Lights list links to
each WLED's app too.

Windows draws the embedded page with JavaFX's browser. WLED's icon font may show as squares
there, but everything works, and *Open in browser* is one click away. Android uses Chromium, so
it looks exactly like the WLED app.

## Light modes

| Mode | What it does | Needs |
|---|---|---|
| **BeatBridge effects (DDP)**, default | BeatBridge renders 22 effects × 18 palettes and streams pixels over DDP (UDP 4048). | Any WLED, ESP8266 included |
| **WLED's own sound effects (Sound Sync)** | Sends WLED Audio Reactive V2 sync packets (UDP 11988), so WLED's ♪/♫ effects react. Auto Show switches WLED effects too. | ESP32 WLED with Audio Reactive set to **Receive** |

**Auto Show** styles: Concert (build-ups, drops, strobes), Club (fast cuts), Party (colourful, no
strobe) and Chill (slow fades). It tracks intro / groove / peak / breakdown / build / drop and
changes scenes on musical phrases.

## Troubleshooting

- **Windows, "No speakers or headphones found":** capture follows the default output device.
  Plug some in and BeatBridge picks them up within seconds. Helper log:
  `%APPDATA%\BeatBridge\bin\loopback.log`.
- **Phone can't open the PC remote:**
  - Use the same Wi-Fi, not a guest network.
  - Set the Windows network to *Private*.
  - Allow BeatBridge in the firewall prompt.
- **Lights flash before the sound:** raise *Delay*. Flashes after the sound: lower it.
- **Sound Sync: the meter moves but the lights don't:** turn off multicast and check that Audio
  Reactive's Sync mode is Receive.

## Project layout

| Path | What |
|---|---|
| `core/` | Shared Kotlin/JVM show engine: audio analysis (FFT, GEQ bands, beats), 22 effects, palettes, Auto Show director, AI DJ rules, WLED protocols (DDP, Audio Reactive sync, JSON API), plus tests |
| `app/` | Android app (no AndroidX UI; ML Kit only for the AI DJ) |
| `desktop/` | Windows app (Compose Multiplatform), web remote (`src/main/resources/web/index.html`), WASAPI helper (`native/`) |
| `.github/workflows/build.yml` | CI: tests, APK, MSI/EXE/portable zip, a smoke test on Windows, and the release |

## Build locally

```
./gradlew :core:test :app:assembleRelease       # Android (needs the Android SDK: sdk.dir in local.properties)
./gradlew :desktop:run                          # run the desktop app
./gradlew :desktop:packageExe :desktop:packageMsi   # Windows installers (on Windows)
```

`app/sideload.keystore` (password `beatbridge`) is a throwaway key, so new APKs install over old
ones. It is not for app stores.

## Roadmap

- AI DJ on Windows: a local language model (ONNX/DirectML) on top of today's rules, plus voice
- More outputs: sACN/E1.31, Art-Net, Philips Hue Entertainment, Govee LAN, OpenRGB
- macOS (Core Audio process taps) and Linux (PipeWire monitor) capture
- 2D matrix effects, segment mapping across several WLEDs, and beat-synced presets
