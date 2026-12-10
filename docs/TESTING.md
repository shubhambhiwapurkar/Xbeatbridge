# First-test checklist

About 15 minutes. Tick what works and note anything odd. The two logs below help most when something fails.

## Windows

1. **Download** from GitHub → *Releases → Latest*: `BeatBridge-…-setup.exe`.
2. **Install**:
   - SmartScreen → **More info → Run anyway**.
   - Firewall prompt → allow **Private networks**.
3. **First launch**: BeatBridge opens on *Live* and the show starts by itself.
   - [ ] Your WLED(s) appear under **Lights** within about 10 s (green dot).
   - [ ] Play music in Spotify or YouTube: the spectrum moves and the strip reacts.
   - [ ] Bottom-left status says "Listening to what the PC is playing".
4. **Show controls**:
   - [ ] Auto Show changes scenes; Concert, Club, Party and Chill feel different.
   - [ ] *Next scene*, *Flash* and *Shuffle* work.
   - [ ] Effects tab: Mirror, Flip and Speed. Colours tab: palettes, Soft blend, Trails.
   - [ ] *Lights by → WLED's own sound effects* (needs Audio Reactive set to Receive on the WLED).
5. **Phone remote**:
   - [ ] *Phone remote* tab shows a QR code. Scan it with the phone and the page opens.
   - [ ] Start/stop, brightness and effects from the phone change the lights.
6. **AI DJ**:
   - [ ] Turn it on. *Now playing* shows the Spotify or browser song.
   - [ ] Change the song: style and colours change.
   - [ ] Type "make it purple", "no strobes" and "skip".
7. **WLED controls** (Lights → Control):
   - [ ] Pause the show first (the banner offers it).
   - [ ] Power, brightness, a colour swatch, an effect, a palette and a preset all change the light.
   - [ ] *WLED app* tab shows WLED's own interface. *Settings → LED preferences* opens inside the app.
8. **Tray and startup**:
   - [ ] Closing the window keeps BeatBridge in the tray (icon by the clock); tray menu works.
   - [ ] Opening BeatBridge again brings back the same window instead of starting a second copy.
   - [ ] *Settings → Start with Windows*, then sign out and in: it's in the tray and the lights run.
9. **Delay**: if lights and sound feel off, adjust *Delay* on Live (wired speakers ≈ 0–60 ms).

**Logs if something fails**:
- `%APPDATA%\BeatBridge\bin\loopback.log` (audio capture)
- `%APPDATA%\BeatBridge\config.json` (settings)

## Android

1. Install `BeatBridge-….apk` over the old one; settings carry over.
2. **Setup → Listen to**:
   - [ ] *Phone audio* (default) still works.
   - [ ] *No-prompt β* starts without the casting prompt. Do the lights react? Some phones only
         give silence; that's this Android API, not a bug.
   - [ ] *Battery saver* on: still in sync?
3. **Live**: [ ] *Next scene* and *Flash* buttons work.
4. **DJ tab**:
   - [ ] Turn on AI DJ, then **Allow access**. On Android 13+ you may first need *App info → ⋮ → Allow
         restricted settings*.
   - [ ] Play something in Spotify or YouTube Music: *Now playing* fills in and the look changes
         per song.
   - [ ] "On-device AI" status: does it say *ready* or *Ready to download*? It depends on the phone.
   - [ ] Hold to talk: "more energy", "make it blue", "skip".
   - [ ] "play <song>": does your music app play it?
5. **WLED controls**: tap the light's name at the top of Live (or Setup → *Control this WLED*).
   - [ ] Stop the show first.
   - [ ] Colours, effects and presets work.
   - [ ] *WLED app* and *Settings* tabs show WLED's own pages.
6. **Setup → BeatBridge on your PC → Find my PC**: [ ] it lists the PC and opens its remote.
