# BeatBridge: phone music → WLED lights

An Android app (Android 10+) that listens to whatever your phone is playing (Spotify, YouTube and so
on), even when you listen on Bluetooth earphones, and drives WLED with it.

## Features

- **Auto Show**: runs the lights like a concert lighting operator. It detects breakdowns, build-ups and
  drops, changes scenes on musical phrases, ramps a strobe through build-ups and cuts hard on the drop.
  Styles: Concert, Club, Party, Chill.
- **22 phone-side effects** (Spectrum, Energy, Power, Scroll, Shockwave, Ripples, Strobe, Fire, Meteors,
  Rain, Lava lamp, Scanner, Starfield, Plasma…) with LedFx-style Mirror, Flip and Speed.
- **18 gradient palettes** with soft blend, trails, crossfades and gamma correction.
- **Finds WLED automatically** (mDNS), with tap-to-the-beat Bluetooth delay calibration.

## Two light modes

| Mode | What it does | Needs |
|---|---|---|
| **WLED's own sound effects (Sound Sync)** | Sends WLED's Audio Reactive sync packets (V2, UDP 11988). All of WLED's ♪/♫ effects react as if a mic were on the board. | ESP32 WLED with Audio Reactive (standard ESP32 builds include it) |
| **Phone effects, LedFx style (DDP)** | The phone renders the effect and streams pixels over DDP (UDP 4048). | Any WLED, ESP8266 included |

## Setup

1. Install `BeatBridge.apk` (allow "install unknown apps" for your browser or file manager).
2. Put the phone and WLED on the same Wi-Fi. Enter WLED's IP and tap **Check connection**.
3. For **Sound Sync**: in WLED open Config → Usermods → Audio Reactive, enable it, and set
   Sync to **Receive** (port 11988). Save, then pick a ♪/♫ effect in WLED.
4. Tap **Start light sync**. Android asks to "start recording or casting": choose the
   **entire screen**. That's how Android lets an app hear other apps' audio. Nothing is recorded,
   and no audio leaves the phone; only light levels are sent.
5. Play music. Adjust **Bluetooth delay** until flashes land on the kick drum (typically 150–300 ms).

## Troubleshooting

- **Meter moves but lights don't (Sound Sync):** untick multicast so packets go straight to the IP,
  and check that Audio Reactive's Sync mode is Receive.
- **Meter flat while music plays:** that app blocks audio capture. Try another player or Microphone mode.
- **Lights flash before the sound:** raise Bluetooth delay. Flashes after the sound: lower it.

## Build

```
# needs JDK 17+ and the Android SDK (platform 35); set sdk.dir in local.properties
./gradlew testDebugUnitTest assembleRelease
# → app/build/outputs/apk/release/app-release.apk
```

`app/sideload.keystore` (password `beatbridge`) is a throwaway signing key, so rebuilt APKs install
over earlier ones. It is not meant for publishing to a store.
