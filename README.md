# Weblink v2

Weblink is a Lavalink 4 plugin that prepares **encrypted, seekable audio packets** ahead of time (faster than real time) for web players, alongside the original live streaming endpoint (`/v4/weblink/audio`).

## How it works

1. Your backend generates a random 32-byte per-track key and calls `POST /v4/weblink/prepare` with the Lavalink `encodedTrack` and `X-Weblink-Key`.
2. Weblink decodes/encodes the track into 48 kHz stereo Opus frames as fast as the source allows, groups them into 1-second chunks with 3 pre-roll packets (60 ms) for gapless joins, and encrypts each chunk independently with **AES-256-GCM**.
3. Two `WLNK` delivery modes are produced:
   - **FIRST** (5 s by default): ready quickly so playback starts right away.
   - **Progressive segments** (`15 s` by default via `/segments/{index}`): served as chunks finish encoding so long or slow-source tracks never stall waiting for the full track. (A monolithic **SECOND** packet is also available at `/second` for backwards compatibility and push mode.)
4. Your backend hands the `firstUrl`, `secondUrl`, and (after your own auth/session check) the key to the browser player (`web/weblink-player.js`).

See [docs/PROTOCOL.md](docs/PROTOCOL.md) for the exact binary format and cryptography details.

---

## Building

Requires **Java 21**. You can build with either **Gradle** or `build.ps1`:

**Gradle (cross-platform):**

```bash
gradle jar
# Output: build/libs/weblink.jar
```

**PowerShell (against a local `Lavalink.jar`):**

```powershell
.\build.ps1 -LavalinkJar path\to\Lavalink.jar
# Output: weblink.jar
```

Place the resulting `weblink.jar` in your Lavalink `plugins/` directory. Pre-built release JARs are also attached to GitHub Releases on `v*` and `weblink-v*` tags via GitHub Actions.

---

## Configuration (`application.yml`)

All settings are optional and work with zero configuration:

```yaml
plugins:
  weblink:
    first-ms: 5000           # Duration of FIRST packet in ms (must be a multiple of chunk-ms)
    chunk-ms: 1000           # Chunk size in ms (must be a multiple of 20)
    segment-ms: 15000        # Progressive segment size in ms (must be a multiple of chunk-ms)
    pre-roll-packets: 3      # Opus pre-roll frames per chunk (3 = 60 ms)
    max-track-ms: 3600000    # Max track length (1 hour)
    job-ttl-seconds: 600     # Idle lifetime after completion or last packet access
    max-stored-mb: 256       # Global memory cap for stored packets
    max-jobs: 0              # Auto: available processors minus one, bounded to 1–16
    allowed-origins: ""      # Comma-separated CORS origins for packet GETs (empty = no CORS headers)
    push-allowlist: ""       # Comma-separated HTTPS hosts allowed for push mode (empty = disabled)
    push-secret: ""          # Optional HMAC-SHA256 secret for X-Weblink-Signature in push mode
    resampling-quality: ""   # Optional: LOW, MEDIUM, or HIGH (node-wide shared config; empty = untouched)
    opus-encoding-quality: -1 # Optional: 0..10 (node-wide shared config; -1 = untouched)
```

---

## HTTP API

### Backend-only endpoints (require `Authorization: <lavalink.server.password>`)

- `POST /v4/weblink/prepare`  
  Headers: `Authorization`, `X-Weblink-Key: <base64url 32 bytes>`, `Content-Type: application/json`  
  Body: `{ "encodedTrack": "...", "firstMs": 10000, "chunkMs": 5000 }` (`firstMs`, `chunkMs` optional)  
  Waits up to 20 s for `FIRST` to be ready and returns `200` with `jobId`, `state`, `durationMs`, `firstUrl`, `secondUrl`, and `expiresAt`.
- `POST /v4/weblink/push`  
  Same as `prepare` plus `"url": "https://allowed.example.com/ingest"`. Returns `202 { "jobId": "..." }` and POSTs `FIRST` then `SECOND` when ready (requires `push-allowlist`; enforces HTTPS, no redirects, and SSRF IP blocking).
- `GET /v4/weblink/jobs/{jobId}` — Returns job status (`state`, `chunksDone`, `bytesStored`, `pushState`, `expiresAt`).
- `DELETE /v4/weblink/jobs/{jobId}` — Deletes a job early.
- `GET /v4/weblink/audio?encodedTrack=...` — Legacy v1 real-time unencrypted Ogg Opus stream (kept untouched).

### Browser-accessible packet endpoints (unguessable 128-bit `jobId`)

- `GET /v4/weblink/packets/{jobId}/first`
- `GET /v4/weblink/packets/{jobId}/segments/{index}` (progressive 15 s segments as they encode)
- `GET /v4/weblink/packets/{jobId}/second` (full-track remainder)

All return `Content-Type: application/vnd.weblink.packet` and support `Range` requests (`206 Partial Content`). If a segment or `SECOND` is still encoding, it returns `202` with `Retry-After`.

---

## Browser Player & Example Backend

- **Player module:** `web/weblink-player.js` (vanilla ES module, zero dependencies, uses WebCodecs `AudioDecoder` with an Ogg Opus + `AudioContext.decodeAudioData` fallback).
- **Demo page:** `web/demo.html`
- **Example backend:** `examples/backend/server.mjs`

> [!IMPORTANT]
> **CORS setup for the demo:** The example backend serves `demo.html` on `http://127.0.0.1:3000`, while the browser fetches packets directly from Lavalink on `http://127.0.0.1:2333`. Because `allowed-origins` is empty by default, you **must** add the demo origin to Lavalink's `application.yml` before running the demo (or proxy `/v4/weblink/packets` through your backend):
>
> ```yaml
> plugins:
>   weblink:
>     allowed-origins: "http://127.0.0.1:3000"
> ```
>
> **Example backend authentication:** `examples/backend/server.mjs` protects both `/api/session` and `/api/session/:id/key` with `Authorization: Bearer <DEMO_AUTH_TOKEN>` (auto-generated and printed on startup if `DEMO_AUTH_TOKEN` is not set). For production, replace this with your app's user session/cookie check.

Run the example backend:

```powershell
cd examples\backend
npm install
$env:LAVALINK_URL = "http://127.0.0.1:2333"
$env:LAVALINK_PASSWORD = "youshallnotpass"
npm start
```

Then open `http://127.0.0.1:3000/demo.html`.

---

## Security Notes & Honest Limitations

- **Not DRM:** If a browser can decrypt and play audio, the person using that browser can also obtain the key and the decrypted audio. Weblink stops casual downloading, hotlinking, and scraping of audio URLs, and limits how much decrypted audio exists in memory at once (at most ~3 chunks: previous, current, next). It cannot stop a determined user who records the output or inspects browser memory.
- **Key isolation:** Weblink never logs, stores on disk, or returns the encryption key, and zeroes it from memory as soon as encoding finishes. Never put the key in URLs or HTML, and never expose your Lavalink password to the browser.
