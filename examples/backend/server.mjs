import crypto from 'node:crypto';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import express from 'express';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '../../web');

const PORT = Number(process.env.PORT || 3000);
const LAVALINK_URL = (process.env.LAVALINK_URL || 'http://127.0.0.1:2333').replace(/\/+$/, '');
const LAVALINK_PASSWORD = process.env.LAVALINK_PASSWORD || 'youshallnotpass';
const WEBLINK_PUBLIC_URL = (process.env.WEBLINK_PUBLIC_URL || LAVALINK_URL).replace(/\/+$/, '');
const DEMO_AUTH_TOKEN = process.env.DEMO_AUTH_TOKEN || crypto.randomBytes(24).toString('base64url');
const KEY_TTL_MS = 120_000;

const app = express();
app.use(express.json({ limit: '64kb' }));
app.use(express.static(WEB_DIR));

// In-memory session store: sessionId -> { key, expiresAt }
const sessions = new Map();
setInterval(() => {
  const now = Date.now();
  for (const [id, entry] of sessions.entries()) {
    if (now > entry.expiresAt) {
      sessions.delete(id);
    }
  }
}, 30_000).unref();

// Basic sliding-window rate limiter per IP
const rateBuckets = new Map();
function rateLimit(maxRequests = 30, windowMs = 60_000) {
  return (req, res, next) => {
    const ip = req.ip || req.socket.remoteAddress || 'unknown';
    const now = Date.now();
    const bucket = rateBuckets.get(ip) || [];
    const recent = bucket.filter((ts) => now - ts < windowMs);
    if (recent.length >= maxRequests) {
      res.status(429).json({ error: 'Too many requests' });
      return;
    }
    recent.push(now);
    rateBuckets.set(ip, recent);
    next();
  };
}

function requireAuth(req, res, next) {
  const header = req.headers.authorization || '';
  const token = header.startsWith('Bearer ') ? header.slice(7).trim() : '';
  const a = Buffer.from(token);
  const b = Buffer.from(DEMO_AUTH_TOKEN);
  if (a.length === 0 || a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
    res.status(401).json({ error: 'Unauthorized: provide Authorization: Bearer <DEMO_AUTH_TOKEN>' });
    return;
  }
  next();
}

app.post('/api/session', rateLimit(30, 60_000), requireAuth, async (req, res) => {
  const track = req.body?.track;
  if (typeof track !== 'string' || track.trim().length === 0) {
    res.status(400).json({ error: 'track is required' });
    return;
  }

  const keyB64 = crypto.randomBytes(32).toString('base64url');
  const sessionId = crypto.randomBytes(16).toString('base64url');
  const request = new AbortController();
  res.once('close', () => request.abort());

  try {
    const prepareOptions = {
      method: 'POST',
      signal: request.signal,
      headers: {
        Authorization: LAVALINK_PASSWORD,
        'X-Weblink-Key': keyB64,
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({ encodedTrack: track.trim() })
    };

    let prepRes;
    let data;
    for (let attempt = 0; ; attempt++) {
      prepRes = await fetch(`${LAVALINK_URL}/v4/weblink/prepare`, prepareOptions);
      data = await prepRes.json().catch(() => ({}));
      if (attempt === 2 || prepRes.status !== 503 || data.code !== 'ENCODING_CAPACITY') break;
      const retryAfter = Number(prepRes.headers.get('Retry-After')) || 2;
      await delay(Math.max(1, retryAfter) * 1000, undefined, { signal: request.signal });
    }
    if (!prepRes.ok) {
      const retryAfter = prepRes.headers.get('Retry-After');
      if (prepRes.status === 503 && retryAfter) res.set('Retry-After', retryAfter);
      res.status(prepRes.status).json({ error: data.error || 'Weblink prepare failed' });
      return;
    }

    sessions.set(sessionId, {
      key: keyB64,
      expiresAt: Date.now() + KEY_TTL_MS
    });

    res.json({
      sessionId,
      firstUrl: new URL(data.firstUrl, WEBLINK_PUBLIC_URL).toString(),
      secondUrl: new URL(data.secondUrl, WEBLINK_PUBLIC_URL).toString(),
      segmentUrlTemplate: data.segmentUrlTemplate
        ? decodeURI(new URL(data.segmentUrlTemplate, WEBLINK_PUBLIC_URL).toString())
        : null,
      durationMs: data.durationMs,
      chunkMs: data.chunkMs,
      segmentMs: data.segmentMs,
      preRollPackets: data.preRollPackets
    });
  } catch (err) {
    if (!request.signal.aborted) res.status(502).json({ error: 'Failed to contact Lavalink' });
  }
});

app.get('/api/session/:id/key', rateLimit(60, 60_000), requireAuth, (req, res) => {
  const entry = sessions.get(req.params.id);
  if (!entry || Date.now() > entry.expiresAt) {
    sessions.delete(req.params.id);
    res.status(404).json({ error: 'Session not found or expired' });
    return;
  }

  // One-time key release
  sessions.delete(req.params.id);
  res.setHeader('Cache-Control', 'no-store');
  res.json({ key: entry.key });
});

app.listen(PORT, () => {
  console.log(`Weblink example backend listening on http://127.0.0.1:${PORT}`);
  console.log(`Demo page: http://127.0.0.1:${PORT}/demo.html`);
  if (!process.env.DEMO_AUTH_TOKEN) {
    console.log(`Demo auth token (generated): ${DEMO_AUTH_TOKEN}`);
  }
});
