# Weblink

A Lavalink plugin that serves a JioSaavn track over HTTP as an Ogg Opus stream, so a web page can play it without a Discord voice connection.

Weblink adds one endpoint to your Lavalink server. You pass it an encoded track, it plays the track on an internal `AudioPlayer`, and it writes the Opus frames to the response as Ogg pages. Authorization uses the existing Lavalink password.

Compiled and loaded against Lavalink 4.2.2.

## Requirements

- JDK 21 (`javac`, `jar` and `java` on `PATH`)
- PowerShell, to run `build.ps1`
- The runnable `Lavalink.jar` (the Spring Boot jar that contains `BOOT-INF/lib`). It is only used as a compile classpath.
- A Lavalink server with the [JioSaavn plugin](https://github.com/bongodevs/jiosaavn-plugin) installed

## Build

```powershell
.\build.ps1 -LavalinkJar "C:\path\to\Lavalink.jar"
```

If script execution is blocked:

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -LavalinkJar "C:\path\to\Lavalink.jar"
```

The script unpacks `BOOT-INF/lib` from the Lavalink jar into a temp folder, compiles the sources with `--release 21`, and packages only the plugin classes and the descriptor. The result is `weblink.jar` in the repository root.

Don't have a Lavalink jar on the build machine? Download one and point the script at it:

```powershell
Invoke-WebRequest `
  -Uri "https://github.com/lavalink-devs/Lavalink/releases/download/4.2.2/Lavalink.jar" `
  -OutFile "$env:TEMP\Lavalink.jar"

.\build.ps1 -LavalinkJar "$env:TEMP\Lavalink.jar"
```

## Install

1. Copy `weblink.jar` into the server's `plugins` folder, next to the JioSaavn jar.
2. Restart Lavalink.
3. Check the startup log for a line like `Loaded 'weblink.jar' (2 classes)`.

No changes to `application.yml` are needed.

## API

```
GET /v4/weblink/audio?encodedTrack=<encoded track>
Authorization: <lavalink.server.password>
```

`encodedTrack` is the `encoded` value Lavalink returns from `/v4/loadtracks`. It is base64, so URL-encode it (`+`, `/` and `=` are valid base64 characters and are not safe in a query string).

```bash
curl -G \
  -H "Authorization: <password>" \
  --data-urlencode "encodedTrack=<encoded track>" \
  "http://localhost:2333/v4/weblink/audio" \
  -o track.ogg
```

The response is `audio/ogg` (Opus, 48 kHz, stereo) with `Cache-Control: private, no-store`. `Accept-Ranges` is `none` and `X-Accel-Buffering` is `no`, so nginx will not buffer it. `HEAD` returns the content type and no body.

| Status | Meaning |
| ------ | ------- |
| 200 | Stream started |
| 400 | `encodedTrack` is missing, empty, or longer than 8192 characters |
| 401 | No `Authorization` header |
| 403 | Wrong password |
| 422 | The track is not a JioSaavn track, is a live stream, or is longer than 15 minutes |
| 502 | Playback produced no Opus frames |
| 503 | All four stream slots are in use |

## Using it from a browser

Don't call Lavalink from the browser. An `<audio>` element cannot send an `Authorization` header, and putting the Lavalink password in front-end code exposes your server. Route the stream through your own backend instead:

```
browser  --HTTPS-->  your backend  --HTTPS-->  Lavalink
```

Weblink does not terminate TLS. If your backend and Lavalink are on different machines, put Lavalink behind a reverse proxy (Caddy, nginx, Cloudflare) so the second hop is encrypted as well. If they share a machine, `http://127.0.0.1:2333` is fine.

A minimal Express route:

```js
import { Readable } from 'node:stream';

app.get('/api/audio', async (req, res) => {
  const track = String(req.query.track || '');
  if (!track) return res.status(400).end();

  const abort = new AbortController();
  req.on('close', () => abort.abort());

  try {
    const upstream = await fetch(
      `${process.env.LAVALINK_URL}/v4/weblink/audio?encodedTrack=${encodeURIComponent(track)}`,
      { headers: { Authorization: process.env.LAVALINK_PASSWORD }, signal: abort.signal }
    );
    if (!upstream.ok) return res.status(upstream.status).end();

    res.set({ 'Content-Type': 'audio/ogg', 'Cache-Control': 'no-store' });
    Readable.fromWeb(upstream.body).pipe(res);
  } catch {
    if (!res.headersSent) res.status(502).end();
  }
});
```

Then point the player at it:

```html
<audio src="https://api.example.com/api/audio?track=ENCODED" controls></audio>
```

Add your own rate limiting and user checks to that route. Anyone who can reach it can use up the four stream slots.

## How it works

1. The controller checks the `Authorization` header against `lavalink.server.password`.
2. It decodes `encodedTrack` with Lavalink's own `AudioPlayerManager`.
3. It accepts the track only if the source is `jiosaavn`, the track is not a stream, and it is 15 minutes or shorter.
4. It creates a throwaway `AudioPlayer`, plays the track, and reads Opus frames from it.
5. `OggOpusOutput` wraps each frame in an Ogg page. Frames are written at one per 20 ms, so the stream runs in real time.
6. When the track ends, the client disconnects, or an error occurs, the player is destroyed and the stream slot is released.

## Limitations

- JioSaavn only. Other sources return 422.
- The stream is paced in real time and does not support `Range` requests. Seeking means opening a new stream and starting from the beginning.
- Four concurrent streams per Lavalink instance, and a 15 minute track limit. Both are constants in `WebAudioController.java`; change them and rebuild if you need different values.
- Browser support for Ogg Opus differs. Test on the browsers you care about.
- The plugin streams audio only. It does not return track metadata.

## Project layout

```
build.ps1
src/main/java/xyz/oxalic/weblink/audio/
    WebAudioController.java    endpoint, auth, stream lifecycle
    OggOpusOutput.java         Ogg page writer for Opus packets
src/main/resources/lavalink-plugins/
    weblink.properties         plugin descriptor read by Lavalink
```

## License

ISC. See [LICENSE](LICENSE).

Copyright (c) 2026 Oxalic Lab.