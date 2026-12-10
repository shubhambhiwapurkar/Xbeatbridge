/*
 * bb-loopback: captures the system audio output ("what you hear") of the default
 * render device with WASAPI loopback, downmixes it to mono float32 and streams it
 * to stdout for BeatBridge. See README.md for the protocol and exit codes.
 *
 * All diagnostics go to stderr; stdout carries only the header line and samples.
 */
#define COBJMACROS
#include <windows.h>
#include <mmsystem.h>
#include <mmreg.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <io.h>
#include <fcntl.h>

/* Exit codes (the Java side keys off these). */
#define EXIT_OK            0 /* stdout closed or stdin EOF: parent went away */
#define EXIT_FATAL         1 /* COM failure, no device or unsupported format at start */
#define EXIT_USAGE         2 /* bad command line */
#define EXIT_RATE_CHANGED  3 /* new default device has another sample rate: restart me */

/* GUIDs defined locally so we need neither -luuid nor -lksuser. */
static const GUID BB_CLSID_MMDeviceEnumerator =
    {0xBCDE0395, 0xE52F, 0x467C, {0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E}};
static const GUID BB_IID_IMMDeviceEnumerator =
    {0xA95664D2, 0x9614, 0x4F35, {0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6}};
static const GUID BB_IID_IAudioClient =
    {0x1CB9AD4C, 0xDBFA, 0x4C32, {0xB1, 0x78, 0xC2, 0xF5, 0x68, 0xA7, 0x03, 0xB2}};
static const GUID BB_IID_IAudioCaptureClient =
    {0xC8ADBD64, 0xE71E, 0x48A0, {0xA4, 0xDE, 0x18, 0x5C, 0x39, 0x5C, 0xD3, 0x17}};
static const GUID BB_SUBTYPE_PCM =
    {0x00000001, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}};
static const GUID BB_SUBTYPE_IEEE_FLOAT =
    {0x00000003, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}};
static const PROPERTYKEY BB_PKEY_Device_FriendlyName =
    {{0xA45C254E, 0xDF1C, 0x4EFD, {0x80, 0x20, 0x67, 0xD1, 0x46, 0xA8, 0x50, 0xE0}}, 14};

enum SampleKind { KIND_F32, KIND_I16, KIND_I24, KIND_I32 };

typedef struct {
    IMMDevice *dev;
    IAudioClient *client;
    IAudioCaptureClient *capture;
    WCHAR *id;              /* device ID (CoTaskMem), used to detect default changes */
    UINT32 rate, channels, blockAlign, bytesPerSample;
    enum SampleKind kind;
    float *mono;            /* downmix scratch buffer */
    UINT32 monoCap;
} Capture;

static int g_quiet; /* suppresses repeated errors while retrying once a second */

static void hr_msg(const char *what, HRESULT hr)
{
    if (!g_quiet) fprintf(stderr, "bb-loopback: %s failed (hr=0x%08lx)\n", what, (unsigned long)hr);
}

/* Any failed write means the reader closed the pipe: exit quietly with 0. */
static void write_out(const void *p, size_t n)
{
    if (fwrite(p, 1, n, stdout) != n) ExitProcess(EXIT_OK);
}

static void write_zeros(UINT64 frames)
{
    static const float zeros[1024];
    while (frames > 0) {
        UINT64 n = frames < 1024 ? frames : 1024;
        write_out(zeros, (size_t)n * sizeof(float));
        frames -= n;
    }
}

/* Map a mix format to a sample decoder. Returns 0 if supported. */
static int classify(const WAVEFORMATEX *wf, enum SampleKind *kind)
{
    int isFloat, isPcm;
    if (wf->wFormatTag == WAVE_FORMAT_EXTENSIBLE && wf->cbSize >= 22) {
        const WAVEFORMATEXTENSIBLE *x = (const WAVEFORMATEXTENSIBLE *)wf;
        isFloat = IsEqualGUID(&x->SubFormat, &BB_SUBTYPE_IEEE_FLOAT);
        isPcm = IsEqualGUID(&x->SubFormat, &BB_SUBTYPE_PCM);
    } else {
        isFloat = wf->wFormatTag == WAVE_FORMAT_IEEE_FLOAT;
        isPcm = wf->wFormatTag == WAVE_FORMAT_PCM;
    }
    if (wf->nChannels == 0 || wf->nBlockAlign < wf->nChannels * (wf->wBitsPerSample / 8))
        return -1;
    if (isFloat && wf->wBitsPerSample == 32) { *kind = KIND_F32; return 0; }
    if (isPcm && wf->wBitsPerSample == 16) { *kind = KIND_I16; return 0; }
    if (isPcm && wf->wBitsPerSample == 24) { *kind = KIND_I24; return 0; }
    /* 32-bit containers, including 24 valid bits left-justified in 32. */
    if (isPcm && wf->wBitsPerSample == 32) { *kind = KIND_I32; return 0; }
    return -1;
}

/* Downmix one packet to mono by averaging all channels. */
static void downmix(const Capture *c, const BYTE *data, UINT32 frames, float *out)
{
    const float inv = 1.0f / (float)c->channels;
    for (UINT32 f = 0; f < frames; f++) {
        const BYTE *p = data + (size_t)f * c->blockAlign;
        float acc = 0.0f;
        for (UINT32 ch = 0; ch < c->channels; ch++, p += c->bytesPerSample) {
            switch (c->kind) {
            case KIND_F32: { float v; memcpy(&v, p, 4); acc += v; break; }
            case KIND_I16: { INT16 v; memcpy(&v, p, 2); acc += v / 32768.0f; break; }
            case KIND_I24: {
                INT32 v = (INT32)(((UINT32)p[0] << 8) | ((UINT32)p[1] << 16) | ((UINT32)p[2] << 24));
                acc += v / 2147483648.0f;
                break;
            }
            case KIND_I32: { INT32 v; memcpy(&v, p, 4); acc += v / 2147483648.0f; break; }
            }
        }
        out[f] = acc * inv;
    }
}

static void close_capture(Capture *c)
{
    if (c->client) IAudioClient_Stop(c->client);
    if (c->capture) IAudioCaptureClient_Release(c->capture);
    if (c->client) IAudioClient_Release(c->client);
    if (c->dev) IMMDevice_Release(c->dev);
    if (c->id) CoTaskMemFree(c->id);
    free(c->mono);
    memset(c, 0, sizeof *c);
}

/* Open the current default render device and start loopback capture on it. */
static HRESULT open_default(IMMDeviceEnumerator *en, Capture *c)
{
    WAVEFORMATEX *wf = NULL;
    UINT32 bufFrames = 0;
    HRESULT hr;

    memset(c, 0, sizeof *c);
    hr = IMMDeviceEnumerator_GetDefaultAudioEndpoint(en, eRender, eConsole, &c->dev);
    if (FAILED(hr)) { hr_msg("GetDefaultAudioEndpoint (no output device?)", hr); goto fail; }
    hr = IMMDevice_GetId(c->dev, &c->id);
    if (FAILED(hr)) { hr_msg("IMMDevice::GetId", hr); goto fail; }
    hr = IMMDevice_Activate(c->dev, &BB_IID_IAudioClient, CLSCTX_ALL, NULL, (void **)&c->client);
    if (FAILED(hr)) { hr_msg("IMMDevice::Activate", hr); goto fail; }
    hr = IAudioClient_GetMixFormat(c->client, &wf);
    if (FAILED(hr)) { hr_msg("IAudioClient::GetMixFormat", hr); goto fail; }
    if (classify(wf, &c->kind) != 0) {
        if (!g_quiet) fprintf(stderr, "bb-loopback: unsupported mix format (tag=0x%04x, %u bits)\n",
                wf->wFormatTag, wf->wBitsPerSample);
        hr = E_FAIL;
        goto fail;
    }
    c->rate = wf->nSamplesPerSec;
    c->channels = wf->nChannels;
    c->blockAlign = wf->nBlockAlign;
    c->bytesPerSample = wf->wBitsPerSample / 8;

    /* Shared mode, loopback, 100 ms buffer (REFERENCE_TIME is in 100 ns units). */
    hr = IAudioClient_Initialize(c->client, AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK,
                                 1000000, 0, wf, NULL);
    if (FAILED(hr)) { hr_msg("IAudioClient::Initialize", hr); goto fail; }
    hr = IAudioClient_GetBufferSize(c->client, &bufFrames);
    if (FAILED(hr)) { hr_msg("IAudioClient::GetBufferSize", hr); goto fail; }
    hr = IAudioClient_GetService(c->client, &BB_IID_IAudioCaptureClient, (void **)&c->capture);
    if (FAILED(hr)) { hr_msg("IAudioClient::GetService", hr); goto fail; }
    c->monoCap = bufFrames ? bufFrames : 4096;
    c->mono = (float *)malloc(c->monoCap * sizeof(float));
    if (!c->mono) { hr = E_OUTOFMEMORY; goto fail; }
    hr = IAudioClient_Start(c->client);
    if (FAILED(hr)) { hr_msg("IAudioClient::Start", hr); goto fail; }
    CoTaskMemFree(wf);
    return S_OK;
fail:
    if (wf) CoTaskMemFree(wf);
    close_capture(c);
    return FAILED(hr) ? hr : E_FAIL;
}

/* True if the default render device is no longer the one we capture from. */
static int default_changed(IMMDeviceEnumerator *en, const Capture *c)
{
    IMMDevice *dev = NULL;
    WCHAR *id = NULL;
    int changed = 1;
    if (SUCCEEDED(IMMDeviceEnumerator_GetDefaultAudioEndpoint(en, eRender, eConsole, &dev)) &&
        SUCCEEDED(IMMDevice_GetId(dev, &id)))
        changed = wcscmp(id, c->id) != 0;
    if (id) CoTaskMemFree(id);
    if (dev) IMMDevice_Release(dev);
    return changed;
}

/* Read and forward every packet WASAPI has queued. *got is set if any audio arrived. */
static HRESULT drain(Capture *c, int *got)
{
    UINT32 next = 0;
    HRESULT hr;
    while (SUCCEEDED(hr = IAudioCaptureClient_GetNextPacketSize(c->capture, &next)) && next > 0) {
        BYTE *data;
        UINT32 frames;
        DWORD flags;
        hr = IAudioCaptureClient_GetBuffer(c->capture, &data, &frames, &flags, NULL, NULL);
        if (FAILED(hr)) return hr;
        if (frames > 0) {
            if (flags & AUDCLNT_BUFFERFLAGS_SILENT) {
                write_zeros(frames);
            } else {
                if (frames > c->monoCap) {
                    float *m = (float *)realloc(c->mono, frames * sizeof(float));
                    if (!m) { IAudioCaptureClient_ReleaseBuffer(c->capture, frames); return E_OUTOFMEMORY; }
                    c->mono = m;
                    c->monoCap = frames;
                }
                downmix(c, data, frames, c->mono);
                write_out(c->mono, frames * sizeof(float));
            }
            *got = 1;
        }
        hr = IAudioCaptureClient_ReleaseBuffer(c->capture, frames);
        if (FAILED(hr)) return hr;
    }
    return hr;
}

/* Blocks on stdin; EOF or error means the parent died, so exit with 0. */
static DWORD WINAPI stdin_watch(LPVOID arg)
{
    char buf[256];
    DWORD n = 0;
    while (ReadFile((HANDLE)arg, buf, sizeof buf, &n, NULL) && n > 0) {}
    fprintf(stderr, "bb-loopback: stdin closed, exiting\n");
    ExitProcess(EXIT_OK);
    return 0;
}

static int list_device(IMMDeviceEnumerator *en)
{
    IMMDevice *dev = NULL;
    IPropertyStore *props = NULL;
    IAudioClient *client = NULL;
    WAVEFORMATEX *wf = NULL;
    PROPVARIANT pv;
    char name[512] = "(unknown)";
    enum SampleKind kind;
    HRESULT hr = IMMDeviceEnumerator_GetDefaultAudioEndpoint(en, eRender, eConsole, &dev);
    if (FAILED(hr)) { hr_msg("GetDefaultAudioEndpoint (no output device?)", hr); return EXIT_FATAL; }
    PropVariantInit(&pv);
    if (SUCCEEDED(IMMDevice_OpenPropertyStore(dev, STGM_READ, &props)) &&
        SUCCEEDED(IPropertyStore_GetValue(props, &BB_PKEY_Device_FriendlyName, &pv)) &&
        pv.vt == VT_LPWSTR)
        WideCharToMultiByte(CP_UTF8, 0, pv.pwszVal, -1, name, sizeof name, NULL, NULL);
    PropVariantClear(&pv);
    if (props) IPropertyStore_Release(props);
    fprintf(stderr, "device: %s\n", name);
    hr = IMMDevice_Activate(dev, &BB_IID_IAudioClient, CLSCTX_ALL, NULL, (void **)&client);
    if (SUCCEEDED(hr)) hr = IAudioClient_GetMixFormat(client, &wf);
    if (SUCCEEDED(hr)) {
        fprintf(stderr, "mix format: %lu Hz, %u ch, %u bits, tag 0x%04x, %s\n",
                (unsigned long)wf->nSamplesPerSec, wf->nChannels, wf->wBitsPerSample,
                wf->wFormatTag, classify(wf, &kind) == 0 ? "supported" : "UNSUPPORTED");
        CoTaskMemFree(wf);
    } else {
        hr_msg("reading mix format", hr);
    }
    if (client) IAudioClient_Release(client);
    IMMDevice_Release(dev);
    return SUCCEEDED(hr) ? EXIT_OK : EXIT_FATAL;
}

int main(int argc, char **argv)
{
    IMMDeviceEnumerator *en = NULL;
    Capture c;
    LARGE_INTEGER li;
    INT64 freq, now, lastPacket, lastCheck;
    UINT64 zerosSincePacket = 0;
    UINT32 rate;
    int isOpen, warnedNoDevice = 0;
    HRESULT hr;

    if (argc > 2 || (argc == 2 && strcmp(argv[1], "--list") != 0)) {
        fprintf(stderr, "usage: bb-loopback [--list]\n");
        return EXIT_USAGE;
    }
    hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (FAILED(hr)) { hr_msg("CoInitializeEx", hr); return EXIT_FATAL; }
    hr = CoCreateInstance(&BB_CLSID_MMDeviceEnumerator, NULL, CLSCTX_ALL,
                          &BB_IID_IMMDeviceEnumerator, (void **)&en);
    if (FAILED(hr)) { hr_msg("CoCreateInstance(MMDeviceEnumerator)", hr); return EXIT_FATAL; }
    if (argc == 2) return list_device(en);

    _setmode(_fileno(stdout), _O_BINARY); /* before the header, so it ends in a bare \n */
    if (FAILED(open_default(en, &c))) return EXIT_FATAL;
    rate = c.rate; /* every later device must match this rate */
    fprintf(stderr, "bb-loopback: capturing %u Hz, %u ch -> mono float32\n", c.rate, c.channels);
    printf("BBLOOP 1 %u 1\n", rate);
    if (fflush(stdout) != 0) return EXIT_OK;

    {   /* Parent-death watchdog. Skipped when there is no stdin handle at all. */
        HANDLE in = GetStdHandle(STD_INPUT_HANDLE);
        if (in != NULL && in != INVALID_HANDLE_VALUE) {
            HANDLE t = CreateThread(NULL, 0, stdin_watch, in, 0, NULL);
            if (t) CloseHandle(t);
        }
    }

    timeBeginPeriod(1); /* make Sleep(10) actually ~10 ms */
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_HIGHEST);
    QueryPerformanceFrequency(&li);
    freq = li.QuadPart;
    QueryPerformanceCounter(&li);
    lastPacket = lastCheck = li.QuadPart;
    isOpen = 1;

    for (;;) {
        int got = 0;
        if (isOpen) {
            hr = drain(&c, &got);
            if (FAILED(hr)) {
                if (hr == AUDCLNT_E_DEVICE_INVALIDATED)
                    fprintf(stderr, "bb-loopback: device invalidated, reopening\n");
                else
                    hr_msg("capture", hr);
                close_capture(&c);
                isOpen = 0;
                lastCheck = 0; /* retry immediately */
            }
        }

        QueryPerformanceCounter(&li);
        now = li.QuadPart;
        if (got) {
            lastPacket = now;
            zerosSincePacket = 0;
        } else if ((now - lastPacket) * 1000 > 20 * freq) {
            /* No packets for >20 ms (nothing playing, or no device): pad with zeros so the
             * stream keeps real time. Anchored to the last packet, so clock drift between
             * the audio device and QPC never accumulates across silences. */
            UINT64 due = (UINT64)((now - lastPacket) * (INT64)rate / freq);
            if (due > zerosSincePacket) {
                write_zeros(due - zerosSincePacket);
                zerosSincePacket = due;
            }
        }
        if (fflush(stdout) != 0) ExitProcess(EXIT_OK);

        /* Once a second: follow the default device (or retry after invalidation). */
        if (now - lastCheck >= freq) {
            lastCheck = now;
            if (!isOpen || default_changed(en, &c)) {
                if (isOpen) {
                    fprintf(stderr, "bb-loopback: default output device changed, reopening\n");
                    close_capture(&c);
                    isOpen = 0;
                }
                g_quiet = warnedNoDevice;
                hr = open_default(en, &c);
                g_quiet = 0;
                if (SUCCEEDED(hr)) {
                    if (c.rate != rate) {
                        fprintf(stderr, "bb-loopback: new device runs at %u Hz (stream is %u Hz), "
                                        "exiting with code 3 for restart\n", c.rate, rate);
                        return EXIT_RATE_CHANGED;
                    }
                    fprintf(stderr, "bb-loopback: now capturing %u Hz, %u ch\n", c.rate, c.channels);
                    isOpen = 1;
                    warnedNoDevice = 0;
                } else if (!warnedNoDevice) {
                    fprintf(stderr, "bb-loopback: no usable output device, emitting silence and retrying\n");
                    warnedNoDevice = 1;
                }
            }
        }
        Sleep(10);
    }
}
