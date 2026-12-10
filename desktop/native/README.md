# bb-loopback (Windows system-audio capture)

`bb-loopback.exe` captures "what you hear" from the default Windows output device with
WASAPI loopback (shared mode, 100 ms buffer) and streams it to stdout. BeatBridge launches it
as a child process. Source: `loopback.c`. Binary: `src/main/resources/native/windows-x64/bb-loopback.exe`.

## Protocol (stdout)

1. One text line: `BBLOOP 1 <sampleRate> 1\n` (rate of the default device's mix format; channels after downmix, always 1).
2. Then raw little-endian float32 mono samples (all channels averaged), forever, flushed every ~10 ms.
   When nothing is playing (WASAPI delivers no packets for >20 ms) zeros are written in real time,
   so the stream always advances at `sampleRate` samples per second of wall time.

All diagnostics go to stderr. `bb-loopback --list` prints the default device's name and mix format to stderr and exits.

## Lifetime and exit codes

The parent must keep the child's **stdin pipe open** (do not close `process.outputStream`): stdin EOF
means the parent died and the program exits. A failed stdout write (reader closed the pipe) also exits.

| Code | Meaning |
|---|---|
| 0 | stdout closed or stdin EOF; normal shutdown |
| 1 | fatal at startup: COM failure, no output device, or unsupported mix format |
| 2 | bad command line |
| 3 | default device changed to one with a **different sample rate**: restart the process and read the new header |

Device changes: the default render device is polled once a second (device ID comparison), and
`AUDCLNT_E_DEVICE_INVALIDATED` is handled too. If the new device has the same sample rate the program
re-opens it in place and the stream continues (silence fills the gap). It does not resample: a
different rate ends the process with code 3. While no device is usable, it keeps writing zeros and retries every second.

Supported mix formats: IEEE float 32-bit and PCM 16/24/32-bit (plain or `WAVE_FORMAT_EXTENSIBLE`).

## Rebuild

```bash
desktop/native/build.sh   # needs x86_64-w64-mingw32-gcc (installs mingw-w64 via apt if missing)
```
Static build: `-O2 -s -static -Wall -Wextra`, linking `-lole32 -lwinmm` (GUIDs are defined in the source).
