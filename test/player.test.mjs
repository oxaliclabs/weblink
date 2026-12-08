import assert from 'node:assert/strict';
import { webcrypto } from 'node:crypto';
import test from 'node:test';
import { WeblinkJobUnavailableError, WeblinkPlayer } from '../web/weblink-player.js';

if (!globalThis.crypto) {
  globalThis.crypto = webcrypto;
}

function createFakeAudioContextClass() {
  return class FakeAudioContext {
    constructor() {
      this.state = 'running';
      this._currentTime = 0;
      this.destination = {};
      this.sources = [];
    }
    get currentTime() {
      return this._currentTime;
    }
    advance(sec) {
      this._currentTime += sec;
      for (const src of [...this.sources]) {
        if (src._started && !src._stopped && this._currentTime >= src._endTime) {
          src._stopped = true;
          src.onended?.();
        }
      }
    }
    async resume() {
      this.state = 'running';
    }
    async close() {}
    async decodeAudioData(oggBuffer) {
      assert.ok(oggBuffer.byteLength > 27, 'expected valid Ogg stream');
      return {
        duration: 5.0,
        length: 48000 * 5,
        sampleRate: 48000,
        numberOfChannels: 2
      };
    }
    createBufferSource() {
      const ctx = this;
      const src = {
        buffer: null,
        onended: null,
        _started: false,
        _stopped: false,
        _startTime: 0,
        _endTime: 0,
        connect() {},
        disconnect() {},
        start(when, offset = 0) {
          this._started = true;
          this._startTime = when;
          this._endTime = when + Math.max(0, this.buffer.duration - offset);
          ctx.sources.push(this);
        },
        stop() {
          this._stopped = true;
        }
      };
      return src;
    }
  };
}

async function makeEncryptedPacket(cryptoKey, jobId, salt, type, firstChunkIndex, chunkCount, totalChunks) {
  const chunkMs = 5000;
  const preRollPackets = 3;
  const cipherChunks = [];

  for (let i = 0; i < chunkCount; i++) {
    const chunkIndex = firstChunkIndex + i;
    const preRollCount = chunkIndex === 0 ? 0 : preRollPackets;
    const audioCount = 2; // small valid synthetic payload
    const plain = new Uint8Array(4 + (preRollCount + audioCount) * 6);
    const pv = new DataView(plain.buffer);
    pv.setUint16(0, preRollCount, false);
    pv.setUint16(2, audioCount, false);
    let off = 4;
    for (let p = 0; p < preRollCount + audioCount; p++) {
      pv.setUint16(off, 4, false);
      plain.set([1, 2, 3, 4], off + 2);
      off += 6;
    }

    const nonce = new Uint8Array(12);
    nonce.set(salt, 0);
    new DataView(nonce.buffer).setUint32(8, chunkIndex, false);
    const aad = new Uint8Array(28);
    aad.set(jobId, 0);
    aad.set(salt, 16);
    new DataView(aad.buffer).setUint32(24, chunkIndex, false);

    const ct = new Uint8Array(
      await webcrypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce, additionalData: aad, tagLength: 128 }, cryptoKey, plain)
    );
    cipherChunks.push({ audioCount, ct });
  }

  let payloadLen = 0;
  for (const c of cipherChunks) payloadLen += c.ct.length;
  const out = new Uint8Array(48 + chunkCount * 8 + payloadLen);
  const v = new DataView(out.buffer);
  out.set([0x57, 0x4c, 0x4e, 0x4b], 0); // WLNK
  out[4] = 1;
  out[5] = type;
  out.set(jobId, 8);
  out.set(salt, 24);
  v.setUint16(32, chunkMs, false);
  out[34] = preRollPackets;
  v.setUint32(36, firstChunkIndex, false);
  v.setUint32(40, chunkCount, false);
  v.setUint32(44, totalChunks, false);

  let tableOff = 48;
  let payOff = 48 + chunkCount * 8;
  for (const c of cipherChunks) {
    v.setUint32(tableOff, c.ct.length, false);
    v.setUint16(tableOff + 4, c.audioCount, false);
    tableOff += 8;
    out.set(c.ct, payOff);
    payOff += c.ct.length;
  }
  return out.buffer;
}

async function setupVectors() {
  const keyBytes = webcrypto.getRandomValues(new Uint8Array(32));
  const keyB64 = Buffer.from(keyBytes).toString('base64url');
  const cryptoKey = await webcrypto.subtle.importKey('raw', keyBytes, 'AES-GCM', false, ['encrypt', 'decrypt']);
  const jobId = webcrypto.getRandomValues(new Uint8Array(16));
  const salt = webcrypto.getRandomValues(new Uint8Array(8));

  const firstBuf = await makeEncryptedPacket(cryptoKey, jobId, salt, 1, 0, 2, 0);
  const secondBuf = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 2, 3, 5);
  return { keyB64, firstBuf, secondBuf };
}

test('seek while buffering onto an already-loaded chunk clears buffering and unfreezes time', async () => {
  const { keyB64, firstBuf, secondBuf } = await setupVectors();
  const FakeAudioContext = createFakeAudioContextClass();
  let ctxInstance;
  globalThis.AudioContext = class extends FakeAudioContext {
    constructor() {
      super();
      ctxInstance = this;
    }
  };

  let releaseSecond;
  const secondGate = new Promise((r) => { releaseSecond = r; });

  globalThis.fetch = async (url) => {
    if (url.endsWith('/first')) {
      return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => firstBuf };
    }
    await secondGate;
    return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => secondBuf };
  };

  const player = new WeblinkPlayer({
    firstUrl: 'https://example.test/first',
    secondUrl: 'https://example.test/second',
    key: keyB64,
    durationMs: 25000,
    chunkMs: 5000,
    preRollPackets: 3
  });

  try {
    await player.load();
    await player.play();

    // Seek into SECOND while it is still downloading -> buffering becomes true
    const pendingSeek = player.seek(12000);
    await new Promise((r) => setTimeout(r, 10));
    assert.equal(player.isBuffering, true);

    // Seek back into FIRST (chunk 0, already loaded) -> buffering MUST clear!
    await player.seek(1000);
    assert.equal(player.isBuffering, false);
    ctxInstance.advance(0.5);
    assert.ok(player.currentTimeMs > 1000, 'currentTimeMs should advance after seeking back to loaded chunk');

    releaseSecond();
    await pendingSeek;
  } finally {
    player.destroy();
  }
});

test('failed SECOND download emits error and never emits ended', async () => {
  const { keyB64, firstBuf } = await setupVectors();
  const FakeAudioContext = createFakeAudioContextClass();
  let ctxInstance;
  globalThis.AudioContext = class extends FakeAudioContext {
    constructor() {
      super();
      ctxInstance = this;
    }
  };

  globalThis.fetch = async (url) => {
    if (url.endsWith('/first')) {
      return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => firstBuf };
    }
    return { ok: false, status: 500, headers: new Headers() };
  };

  const player = new WeblinkPlayer({
    firstUrl: 'https://example.test/first',
    secondUrl: 'https://example.test/second',
    key: keyB64,
    durationMs: 25000,
    chunkMs: 5000,
    preRollPackets: 3
  });

  let errorCount = 0;
  let endedCount = 0;
  player.on('error', () => { errorCount++; });
  player.on('ended', () => { endedCount++; });

  try {
    await player.load();
    await player.play();

    // Advance past chunk 0 and chunk 1 (end of FIRST)
    ctxInstance.advance(5.0);
    await new Promise((r) => setTimeout(r, 10));
    ctxInstance.advance(5.0);
    await new Promise((r) => setTimeout(r, 10));

    assert.ok(errorCount >= 1, 'error event should have been emitted');
    assert.equal(endedCount, 0, 'ended event must NOT be emitted when SECOND fails');
    assert.equal(player.isPlaying, false, 'player should pause cleanly instead of ending');
  } finally {
    player.destroy();
  }
});

test('mid-track buffering stall re-anchors clock without time drift and caps cache at <= 3 chunks', async () => {
  const { keyB64, firstBuf, secondBuf } = await setupVectors();
  const FakeAudioContext = createFakeAudioContextClass();
  let ctxInstance;
  globalThis.AudioContext = class extends FakeAudioContext {
    constructor() {
      super();
      ctxInstance = this;
    }
  };

  let releaseSecond;
  const secondGate = new Promise((r) => { releaseSecond = r; });

  globalThis.fetch = async (url) => {
    if (url.endsWith('/first')) {
      return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => firstBuf };
    }
    await secondGate;
    return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => secondBuf };
  };

  const player = new WeblinkPlayer({
    firstUrl: 'https://example.test/first',
    secondUrl: 'https://example.test/second',
    key: keyB64,
    durationMs: 25000,
    chunkMs: 5000,
    preRollPackets: 3
  });

  try {
    await player.load();
    await player.play();

    // Play through chunk 0 (5s) and chunk 1 (5s) -> stalls waiting for chunk 2
    ctxInstance.advance(5.0);
    await new Promise((r) => setTimeout(r, 20));
    ctxInstance.advance(5.0);
    await new Promise((r) => setTimeout(r, 20));

    assert.equal(player.isBuffering, true);

    // Simulate a 4-second network stall while AudioContext clock keeps ticking
    ctxInstance.advance(4.0);
    releaseSecond();
    await new Promise((r) => setTimeout(r, 30));

    assert.equal(player.isBuffering, false);
    // Clock must be re-anchored at chunk 2 (10,000 ms), NOT 14,000 ms!
    assert.ok(
      Math.abs(player.currentTimeMs - 10000) < 100,
      `expected ~10000 ms after stall, got ${player.currentTimeMs}`
    );
    assert.ok(player.decodedChunkCount <= 4, `expected <= 4 cached chunks, got ${player.decodedChunkCount}`);
    assert.ok(player.activeSourceCount <= 3, `expected <= 3 active sources, got ${player.activeSourceCount}`);
  } finally {
    player.destroy();
  }
});

test('10-chunk track never decodes or schedules more than 3 active sources and 4 cached chunks at once', async () => {
  const keyBytes = webcrypto.getRandomValues(new Uint8Array(32));
  const keyB64 = Buffer.from(keyBytes).toString('base64url');
  const cryptoKey = await webcrypto.subtle.importKey('raw', keyBytes, 'AES-GCM', false, ['encrypt', 'decrypt']);
  const jobId = webcrypto.getRandomValues(new Uint8Array(16));
  const salt = webcrypto.getRandomValues(new Uint8Array(8));

  const firstBuf = await makeEncryptedPacket(cryptoKey, jobId, salt, 1, 0, 2, 0);
  const secondBuf = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 2, 8, 10);

  const FakeAudioContext = createFakeAudioContextClass();
  let ctxInstance;
  globalThis.AudioContext = class extends FakeAudioContext {
    constructor() {
      super();
      ctxInstance = this;
    }
  };
  globalThis.fetch = async (url) => ({
    ok: true,
    status: 200,
    headers: new Headers(),
    arrayBuffer: async () => (url.endsWith('/first') ? firstBuf : secondBuf)
  });

  const player = new WeblinkPlayer({
    firstUrl: 'https://example.test/first',
    secondUrl: 'https://example.test/second',
    key: keyB64,
    durationMs: 50000,
    chunkMs: 5000,
    preRollPackets: 3
  });

  try {
    await player.load();
    await player.play();

    for (let i = 0; i < 8; i++) {
      await new Promise((r) => setTimeout(r, 15));
      assert.ok(player.activeSourceCount <= 3, `step ${i}: activeSourceCount=${player.activeSourceCount}`);
      assert.ok(player.decodedChunkCount <= 4, `step ${i}: decodedChunkCount=${player.decodedChunkCount}`);
      ctxInstance.advance(5.0);
    }
  } finally {
    player.destroy();
  }
});

test('progressive playback continues after segment request and response failures', { timeout: 3000 }, async () => {
  const keyBytes = webcrypto.getRandomValues(new Uint8Array(32));
  const keyB64 = Buffer.from(keyBytes).toString('base64url');
  const cryptoKey = await webcrypto.subtle.importKey('raw', keyBytes, 'AES-GCM', false, ['encrypt', 'decrypt']);
  const jobId = webcrypto.getRandomValues(new Uint8Array(16));
  const salt = webcrypto.getRandomValues(new Uint8Array(8));

  const firstBuf = await makeEncryptedPacket(cryptoKey, jobId, salt, 1, 0, 2, 0);
  const seg0Buf = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 2, 2, 0);
  const seg1Buf = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 4, 2, 6);

  const FakeAudioContext = createFakeAudioContextClass();
  let ctxInstance;
  globalThis.AudioContext = class extends FakeAudioContext {
    constructor() {
      super();
      ctxInstance = this;
    }
  };

  let releaseSeg1;
  const seg1Gate = new Promise((r) => { releaseSeg1 = r; });
  let segmentAttempts = 0;
  let finishSeg1;
  const seg1Downloaded = new Promise((resolve) => { finishSeg1 = resolve; });
  let firstAttempts = 0;

  globalThis.fetch = async (url) => {
    if (url.endsWith('/first')) {
      firstAttempts++;
      if (firstAttempts <= 2) {
        return { ok: false, status: firstAttempts === 1 ? 503 : 504, headers: new Headers() };
      }
      return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => firstBuf };
    }
    if (url.endsWith('/segments/0')) {
      return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => seg0Buf };
    }
    if (url.endsWith('/segments/1')) {
      await seg1Gate;
      segmentAttempts++;
      if (segmentAttempts === 1) throw new TypeError('Network connection lost');
      return {
        ok: true,
        status: 200,
        headers: new Headers(),
        arrayBuffer: async () => {
          if (segmentAttempts === 2) throw new TypeError('Response stream interrupted');
          finishSeg1();
          return seg1Buf;
        }
      };
    }
    return { ok: false, status: 404, headers: new Headers() };
  };

  const player = new WeblinkPlayer({
    firstUrl: 'https://example.test/first',
    secondUrl: 'https://example.test/second',
    segmentUrlTemplate: 'https://example.test/segments/{index}',
    key: keyB64,
    durationMs: 30000,
    chunkMs: 5000,
    segmentMs: 10000,
    preRollPackets: 3
  });

  let ended = 0;
  player.on('ended', () => { ended++; });

  try {
    await player.load();
    assert.equal(firstAttempts, 3);
    await player.play();

    // Play through FIRST (chunks 0, 1) and segment 0 (chunks 2, 3) BEFORE segment 1 is released
    for (let i = 0; i < 3; i++) {
      ctxInstance.advance(5.0);
      await new Promise((r) => setTimeout(r, 15));
      assert.equal(player.isBuffering, false, `should not buffer on chunk ${i + 1}`);
    }

    // Release segment 1 and finish remaining chunks
    releaseSeg1();
    await seg1Downloaded;
    assert.equal(segmentAttempts, 3);
    for (let i = 0; i < 4; i++) {
      ctxInstance.advance(5.0);
      await new Promise((r) => setTimeout(r, 15));
    }
    assert.equal(ended, 1, 'track should end cleanly after final segment');
  } finally {
    player.destroy();
  }
});

test('Play recovers from an exhausted segment retry window on the same player', { timeout: 3000 }, async (t) => {
  const key = webcrypto.getRandomValues(new Uint8Array(32));
  const cryptoKey = await webcrypto.subtle.importKey('raw', key, 'AES-GCM', false, ['encrypt']);
  const jobId = webcrypto.getRandomValues(new Uint8Array(16));
  const salt = webcrypto.getRandomValues(new Uint8Array(8));
  const first = await makeEncryptedPacket(cryptoKey, jobId, salt, 1, 0, 2, 0);
  const segment0 = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 2, 2, 0);
  const segment1 = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 4, 2, 6);
  globalThis.AudioContext = createFakeAudioContextClass();

  let online = false;
  let segment1Attempts = 0;
  const requests = [];
  globalThis.fetch = async (url) => {
    requests.push(url);
    if (url.endsWith('/segments/1')) {
      segment1Attempts++;
      if (!online) throw new TypeError('Network connection lost');
    }
    const buf = url.endsWith('/first') ? first : url.endsWith('/segments/0') ? segment0 : segment1;
    return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => buf };
  };
  t.mock.timers.enable({ apis: ['setTimeout'] });

  const player = new WeblinkPlayer({
    firstUrl: 'https://example.test/first',
    segmentUrlTemplate: 'https://example.test/segments/{index}',
    key: Buffer.from(key).toString('base64url'),
    durationMs: 30000,
    chunkMs: 5000,
    segmentMs: 10000
  });
  const errors = [];
  player.on('error', (err) => errors.push(err));
  const flush = () => new Promise((resolve) => setImmediate(resolve));
  try {
    await player.load();
    await player.seek(20000);
    await player.play();
    assert.equal(player.isBuffering, true);

    for (const [i, delay] of [250, 500, 1000, 2000, 4000, 4000].entries()) {
      t.mock.timers.tick(delay - 1);
      await flush();
      assert.equal(segment1Attempts, i + 1);
      t.mock.timers.tick(1);
      await flush();
      assert.equal(segment1Attempts, i + 2);
    }
    assert.equal(errors.length, 1);
    assert.equal(player.isPlaying, false);
    assert.equal(player.currentTimeMs, 20000);

    online = true;
    const resumed = new Promise((resolve) => player.on('buffering', ({ buffering }) => {
      if (!buffering) resolve();
    }));
    await player.play();
    await resumed;
    assert.equal(segment1Attempts, 8);
    assert.equal(requests.filter((url) => !url.endsWith('/segments/1')).length, 2);
    assert.equal(player.isPlaying, true);
    assert.equal(player.isBuffering, false);
    assert.equal(player.currentTimeMs, 20000);
  } finally {
    player.destroy();
  }
});

for (const progressive of [true, false]) {
  test(`destroy aborts FIRST and stops ${progressive ? 'segment polling' : 'SECOND retries'}`, { timeout: 3000 }, async () => {
    globalThis.AudioContext = createFakeAudioContextClass();
    const requests = [];
    let notifyBackgroundRequest;
    const backgroundStarted = new Promise((resolve) => { notifyBackgroundRequest = resolve; });
    globalThis.fetch = async (url, { signal }) => {
      requests.push({ url, signal });
      if (url.endsWith('/first')) {
        return new Promise((_, reject) => {
          signal.addEventListener('abort', () => reject(signal.reason), { once: true });
        });
      }
      notifyBackgroundRequest();
      return progressive
        ? { ok: true, status: 202, headers: new Headers({ 'Retry-After': '1' }) }
        : { ok: false, status: 502, headers: new Headers() };
    };

    const player = new WeblinkPlayer({
      firstUrl: 'https://example.test/first',
      secondUrl: 'https://example.test/second',
      segmentUrlTemplate: progressive ? 'https://example.test/segments/{index}' : null,
      key: Buffer.alloc(32).toString('base64url'),
      durationMs: 30000
    });
    const events = [];
    player.on('error', () => events.push('error'));
    player.on('ready', () => events.push('ready'));
    const loadAborted = assert.rejects(player.load(), { name: 'AbortError' });
    await backgroundStarted;
    // Let the background response enter its polling or retry delay.
    await new Promise((resolve) => setImmediate(resolve));
    player.destroy();

    await loadAborted;
    assert.equal(requests.length, 2);
    assert.ok(requests.every(({ signal }) => signal.aborted));
    await new Promise((resolve) => setTimeout(resolve, progressive ? 1100 : 300));
    assert.equal(requests.length, 2);
    assert.deepEqual(events, []);
  });
}

test('marked failed jobs return a terminal 502 on FIRST and SECOND', async () => {
  globalThis.AudioContext = createFakeAudioContextClass();
  const headers = new Headers({ 'X-Weblink-Job-Failed': '1' });
  const requests = [];
  globalThis.fetch = async (url) => {
    requests.push(url);
    return { ok: false, status: 502, headers };
  };
  const player = new WeblinkPlayer({
    firstUrl: 'https://example.test/first',
    secondUrl: 'https://example.test/second',
    key: Buffer.alloc(32).toString('base64url'),
    durationMs: 30000
  });
  const backgroundError = new Promise((resolve) => player.on('error', resolve));
  try {
    await assert.rejects(player.load(), /Job failed \(502\).*first/);
    assert.match((await backgroundError).message, /Job failed \(502\).*second/);
    assert.equal(requests.length, 2);
  } finally {
    player.destroy();
  }
});

for (const totalStatus of [200, 204]) {
  test(`exact-multiple segments end when the total arrives on HTTP ${totalStatus}`, async () => {
    const keyBytes = webcrypto.getRandomValues(new Uint8Array(32));
    const keyB64 = Buffer.from(keyBytes).toString('base64url');
    const cryptoKey = await webcrypto.subtle.importKey('raw', keyBytes, 'AES-GCM', false, ['encrypt', 'decrypt']);
    const jobId = webcrypto.getRandomValues(new Uint8Array(16));
    const salt = webcrypto.getRandomValues(new Uint8Array(8));
    const firstBuf = await makeEncryptedPacket(cryptoKey, jobId, salt, 1, 0, 2, 0);
    const seg0Buf = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 2, 3, 0);
    const seg1Buf = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 5, 3, 0);
    const FakeAudioContext = createFakeAudioContextClass();
    let ctxInstance;
    globalThis.AudioContext = class extends FakeAudioContext {
      constructor() {
        super();
        ctxInstance = this;
      }
    };
    let endProbes = 0;
    globalThis.fetch = async (url) => {
      if (url.endsWith('/first')) {
        return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => firstBuf };
      }
      if (url.endsWith('/segments/0')) {
        return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => seg0Buf };
      }
      if (url.endsWith('/segments/1')) {
        const headers = new Headers(totalStatus === 200 ? { 'X-Weblink-Total-Chunks': '8' } : {});
        return { ok: true, status: 200, headers, arrayBuffer: async () => seg1Buf };
      }
      if (url.endsWith('/segments/2')) {
        endProbes++;
        return { ok: true, status: 204, headers: new Headers({ 'X-Weblink-Total-Chunks': '8' }) };
      }
      return { ok: false, status: 404, headers: new Headers() };
    };
    const player = new WeblinkPlayer({
      firstUrl: 'https://example.test/first',
      secondUrl: 'https://example.test/second',
      segmentUrlTemplate: 'https://example.test/segments/{index}',
      key: keyB64,
      durationMs: 40000,
      chunkMs: 5000,
      segmentMs: 15000,
      preRollPackets: 3
    });
    let ended = 0;
    let errors = 0;
    player.on('ended', () => { ended++; });
    player.on('error', () => { errors++; });
    try {
      await player.load();
      await player.play();
      for (let i = 0; i < 8; i++) {
        ctxInstance.advance(5.0);
        await new Promise((r) => setTimeout(r, 15));
      }
      assert.equal(errors, 0);
      assert.equal(endProbes, totalStatus === 204 ? 1 : 0);
      assert.equal(ended, 1, 'ended should fire even when last segment had totalChunks=0');
      assert.equal(player.isBuffering, false, 'player must not stay stuck buffering');
    } finally {
      player.destroy();
    }
  });
}

test('404 on expired segment emits error and never emits ended', async () => {
  const keyBytes = webcrypto.getRandomValues(new Uint8Array(32));
  const keyB64 = Buffer.from(keyBytes).toString('base64url');
  const cryptoKey = await webcrypto.subtle.importKey('raw', keyBytes, 'AES-GCM', false, ['encrypt', 'decrypt']);
  const jobId = webcrypto.getRandomValues(new Uint8Array(16));
  const salt = webcrypto.getRandomValues(new Uint8Array(8));

  const firstBuf = await makeEncryptedPacket(cryptoKey, jobId, salt, 1, 0, 2, 0);
  const seg0Buf = await makeEncryptedPacket(cryptoKey, jobId, salt, 2, 2, 2, 0);

  const FakeAudioContext = createFakeAudioContextClass();
  let ctxInstance;
  globalThis.AudioContext = class extends FakeAudioContext {
    constructor() {
      super();
      ctxInstance = this;
    }
  };

  let expiredRequests = 0;
  globalThis.fetch = async (url) => {
    if (url.endsWith('/first')) {
      return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => firstBuf };
    }
    if (url.endsWith('/segments/0')) {
      return { ok: true, status: 200, headers: new Headers(), arrayBuffer: async () => seg0Buf };
    }
    expiredRequests++;
    return { ok: false, status: 404, headers: new Headers() };
  };

  const player = new WeblinkPlayer({
    firstUrl: 'https://example.test/first',
    secondUrl: 'https://example.test/second',
    segmentUrlTemplate: 'https://example.test/segments/{index}',
    key: keyB64,
    durationMs: 30000,
    chunkMs: 5000,
    segmentMs: 10000,
    preRollPackets: 3
  });

  let ended = 0;
  let errors = 0;
  player.on('ended', () => { ended++; });
  let expiredError;
  player.on('error', (err) => { errors++; expiredError = err; });

  try {
    await player.load();
    await player.play();

    for (let i = 0; i < 4; i++) {
      ctxInstance.advance(5.0);
      await new Promise((r) => setTimeout(r, 15));
    }

    assert.ok(errors >= 1, '404 expired job must emit error');
    assert.ok(expiredError instanceof WeblinkJobUnavailableError);
    assert.equal(expiredRequests, 1);
    assert.equal(ended, 0, '404 expired job must NOT emit ended');
  } finally {
    player.destroy();
  }
});
