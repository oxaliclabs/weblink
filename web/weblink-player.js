const PACKET_RETRY_DELAYS_MS = [250, 500, 1000, 2000, 4000, 4000];

export class WeblinkJobUnavailableError extends Error {
  constructor(url) {
    super(`Job expired or not found (404) for ${url}`);
    this.name = 'WeblinkJobUnavailableError';
  }
}

class PacketRetriesExhaustedError extends Error {
  constructor(cause) {
    super(cause?.message || 'Packet request failed', { cause });
  }
}

function waitForRetry(ms, signal) {
  signal.throwIfAborted();
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    function onAbort() {
      clearTimeout(timer);
      reject(signal.reason);
    }
    signal.addEventListener('abort', onAbort, { once: true });
  });
}

function b64UrlToBytes(str) {
  const normalized = str.replace(/-/g, '+').replace(/_/g, '/');
  const pad = normalized.length % 4 === 0 ? '' : '='.repeat(4 - (normalized.length % 4));
  const bin = atob(normalized + pad);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) {
    bytes[i] = bin.charCodeAt(i);
  }
  return bytes;
}

export function parsePacket(arrayBuffer) {
  const bytes = new Uint8Array(arrayBuffer);
  if (bytes.byteLength < 48) {
    throw new Error('Packet too small');
  }
  const magic = String.fromCharCode(bytes[0], bytes[1], bytes[2], bytes[3]);
  if (magic !== 'WLNK') {
    throw new Error('Invalid packet magic');
  }
  const view = new DataView(arrayBuffer);
  const version = bytes[4];
  if (version !== 1) {
    throw new Error(`Unsupported packet version: ${version}`);
  }
  const type = bytes[5];
  const jobId = bytes.subarray(8, 24);
  const salt = bytes.subarray(24, 32);
  const chunkMs = view.getUint16(32, false);
  const preRollPackets = bytes[34];
  const firstChunkIndex = view.getUint32(36, false);
  const chunkCount = view.getUint32(40, false);
  const totalChunks = view.getUint32(44, false);

  const tableOffset = 48;
  let payloadOffset = tableOffset + chunkCount * 8;
  if (payloadOffset > bytes.byteLength) {
    throw new Error('Truncated chunk table');
  }

  const chunks = new Map();
  for (let i = 0; i < chunkCount; i++) {
    const entryOffset = tableOffset + i * 8;
    const cipherLength = view.getUint32(entryOffset, false);
    const audioPackets = view.getUint16(entryOffset + 4, false);
    if (payloadOffset + cipherLength > bytes.byteLength) {
      throw new Error('Truncated chunk payload');
    }
    const chunkIndex = firstChunkIndex + i;
    chunks.set(chunkIndex, {
      chunkIndex,
      audioPackets,
      ciphertext: bytes.subarray(payloadOffset, payloadOffset + cipherLength)
    });
    payloadOffset += cipherLength;
  }

  return {
    type,
    jobId,
    salt,
    chunkMs,
    preRollPackets,
    firstChunkIndex,
    chunkCount,
    totalChunks,
    chunks
  };
}

export function buildNonce(salt, chunkIndex) {
  const nonce = new Uint8Array(12);
  nonce.set(salt, 0);
  new DataView(nonce.buffer).setUint32(8, chunkIndex, false);
  return nonce;
}

export function buildAad(jobId, salt, chunkIndex) {
  const aad = new Uint8Array(28);
  aad.set(jobId, 0);
  aad.set(salt, 16);
  new DataView(aad.buffer).setUint32(24, chunkIndex, false);
  return aad;
}

// Ogg CRC-32 matching OggOpusOutput.java (poly 0x04c11db7, init 0, no reflection)
function oggChecksum(page) {
  let result = 0;
  for (let i = 0; i < page.length; i++) {
    result ^= (page[i] & 0xff) << 24;
    for (let bit = 0; bit < 8; bit++) {
      result = ((result << 1) ^ (result < 0 ? 0x04c11db7 : 0)) | 0;
    }
  }
  return result >>> 0;
}

function buildOggPage(payload, flags, granule, serial, sequence) {
  const segments = Math.floor(payload.length / 255) + 1;
  const page = new Uint8Array(27 + segments + payload.length);
  const view = new DataView(page.buffer);
  page[0] = 0x4f; page[1] = 0x67; page[2] = 0x67; page[3] = 0x53; // OggS
  page[4] = 0;
  page[5] = flags;
  view.setBigUint64(6, BigInt(granule), true);
  view.setInt32(14, serial, true);
  view.setInt32(18, sequence, true);
  view.setInt32(22, 0, true);
  page[26] = segments;
  for (let i = 1; i < segments; i++) {
    page[26 + i] = 255;
  }
  page[26 + segments] = payload.length % 255;
  page.set(payload, 27 + segments);
  view.setUint32(22, oggChecksum(page), true);
  return page;
}

function buildOggOpusFromPackets(preRoll, audio, preRollSamples) {
  const serial = (Math.random() * 0x7fffffff) | 0;
  let seq = 0;
  const pages = [];

  // OpusHead (19 bytes)
  const head = new Uint8Array(19);
  const headView = new DataView(head.buffer);
  head.set([0x4f, 0x70, 0x75, 0x73, 0x48, 0x65, 0x61, 0x64], 0); // OpusHead
  head[8] = 1; // version
  head[9] = 2; // channels
  headView.setUint16(10, preRollSamples, true);
  headView.setUint32(12, 48000, true);
  headView.setUint16(16, 0, true);
  head[18] = 0;
  pages.push(buildOggPage(head, 2, 0, serial, seq++));

  // OpusTags
  const vendor = new TextEncoder().encode('Weblink');
  const tags = new Uint8Array(16 + vendor.length);
  const tagsView = new DataView(tags.buffer);
  tags.set([0x4f, 0x70, 0x75, 0x73, 0x54, 0x61, 0x67, 0x73], 0); // OpusTags
  tagsView.setUint32(8, vendor.length, true);
  tags.set(vendor, 12);
  tagsView.setUint32(12 + vendor.length, 0, true);
  pages.push(buildOggPage(tags, 0, 0, serial, seq++));

  const all = [...preRoll, ...audio];
  let granule = 0;
  for (let i = 0; i < all.length; i++) {
    granule += 960;
    const flags = i === all.length - 1 ? 4 : 0;
    pages.push(buildOggPage(all[i], flags, granule, serial, seq++));
  }

  let totalLen = 0;
  for (const p of pages) totalLen += p.length;
  const out = new Uint8Array(totalLen);
  let off = 0;
  for (const p of pages) {
    out.set(p, off);
    off += p.length;
  }
  return out.buffer;
}

export class WeblinkPlayer {
  #firstUrl;
  #secondUrl;
  #segmentUrlTemplate;
  #rawKeyB64;
  #cryptoKey = null;
  #durationMs;
  #chunkMs;
  #segmentMs;
  #preRollPackets;

  #firstPacket = null;
  #secondPacket = null;
  #secondPromise = null;
  #secondError = null;
  #requestController = new AbortController();
  #segmentPackets = new Map(); // segmentIndex -> parsedPacket
  #segmentPromises = new Map(); // segmentIndex -> Promise<parsedPacket|null>
  #segmentChunks = new Map(); // chunkIndex -> { packet, chunk }
  #segmentFetchRun = 0;
  #allSegmentsDone = false;
  #totalChunks = 0;

  #audioCtx = null;
  #decodedCache = new Map(); // chunkIndex -> AudioBuffer (max 4: prev, current, next1, next2)
  #decodingInFlight = new Map();
  #useWebCodecs = null;

  #playing = false;
  #buffering = false;
  #positionMs = 0;
  #playAnchorCtxTime = 0;
  #playAnchorPosMs = 0;
  #nextScheduleCtxTime = 0;
  #scheduledUntilChunk = -1;
  #activeSources = new Set();
  #timeTimer = null;
  #playGen = 0;

  #listeners = new Map();

  constructor({
    firstUrl,
    secondUrl,
    segmentUrlTemplate = null,
    key,
    durationMs,
    chunkMs = 1000,
    segmentMs = 15000,
    preRollPackets = 3
  }) {
    this.#firstUrl = firstUrl;
    this.#secondUrl = secondUrl;
    this.#segmentUrlTemplate = segmentUrlTemplate;
    this.#rawKeyB64 = key;
    this.#durationMs = durationMs;
    this.#chunkMs = chunkMs;
    this.#segmentMs = segmentMs;
    this.#preRollPackets = preRollPackets;
  }

  on(event, fn) {
    if (!this.#listeners.has(event)) {
      this.#listeners.set(event, new Set());
    }
    this.#listeners.get(event).add(fn);
    return () => this.#listeners.get(event)?.delete(fn);
  }

  #emit(event, detail) {
    const set = this.#listeners.get(event);
    if (!set) return;
    for (const fn of set) {
      try {
        fn(detail);
      } catch (_) {
        // ignore listener errors
      }
    }
  }

  get currentTimeMs() {
    if (!this.#playing || !this.#audioCtx || this.#buffering) {
      return this.#positionMs;
    }
    const elapsedMs = (this.#audioCtx.currentTime - this.#playAnchorCtxTime) * 1000;
    return Math.min(this.#durationMs, Math.max(0, this.#playAnchorPosMs + elapsedMs));
  }

  get durationMs() {
    return this.#durationMs;
  }

  get isPlaying() {
    return this.#playing;
  }

  get isBuffering() {
    return this.#buffering;
  }

  get decodedChunkCount() {
    return this.#decodedCache.size;
  }

  get activeSourceCount() {
    return this.#activeSources.size;
  }

  async load() {
    const { signal } = this.#requestController;
    signal.throwIfAborted();
    const keyBytes = b64UrlToBytes(this.#rawKeyB64);
    this.#rawKeyB64 = null;
    try {
      this.#cryptoKey = await globalThis.crypto.subtle.importKey(
        'raw',
        keyBytes,
        'AES-GCM',
        false,
        ['decrypt']
      );
    } finally {
      keyBytes.fill(0);
    }
    signal.throwIfAborted();

    if (!this.#audioCtx) {
      const AudioCtx = globalThis.AudioContext || globalThis.webkitAudioContext;
      this.#audioCtx = new AudioCtx({ sampleRate: 48000 });
    }

    if (this.#useWebCodecs === null) {
      this.#useWebCodecs = await this.#checkWebCodecsSupport();
    }
    signal.throwIfAborted();

    // Fetch FIRST and either progressive segments or monolithic SECOND in parallel
    this.#secondError = null;
    const firstPromise = this.#fetchPacket(this.#firstUrl);
    if (this.#segmentUrlTemplate) {
      this.#secondPromise = this.#fetchAllSegments();
    } else {
      this.#secondPromise = this.#fetchPacket(this.#secondUrl)
        .then(({ buf }) => {
          signal.throwIfAborted();
          this.#secondPacket = parsePacket(buf);
          if (this.#secondPacket.totalChunks > 0) {
            this.#totalChunks = this.#secondPacket.totalChunks;
          }
          return this.#secondPacket;
        })
        .catch((err) => {
          if (signal.aborted) return;
          this.#secondError = err;
          this.#emit('error', err);
        });
    }

    const { buf: firstBuf } = await firstPromise;
    signal.throwIfAborted();
    this.#firstPacket = parsePacket(firstBuf);
    this.#chunkMs = this.#firstPacket.chunkMs;
    this.#preRollPackets = this.#firstPacket.preRollPackets;
    if (this.#firstPacket.totalChunks > 0) {
      this.#totalChunks = this.#firstPacket.totalChunks;
    }

    // Decrypt and decode chunk 0 so playback starts immediately
    await this.#getDecodedChunk(0);
    signal.throwIfAborted();
    this.#emit('ready', { durationMs: this.#durationMs });
  }

  async play() {
    if (!this.#firstPacket) {
      throw new Error('Call load() before play()');
    }
    if (this.#playing) return;

    if (this.#audioCtx.state === 'suspended') {
      await this.#audioCtx.resume();
    }
    this.#requestController.signal.throwIfAborted();
    if (this.#playing) return;
    if (this.#segmentUrlTemplate && this.#secondError instanceof PacketRetriesExhaustedError) {
      this.#secondError = null;
      this.#secondPromise = this.#fetchAllSegments();
    }
    this.#playing = true;
    this.#startPlaybackFrom(this.#positionMs);
  }

  pause() {
    if (!this.#playing) return;
    this.#positionMs = this.currentTimeMs;
    this.#playing = false;
    this.#stopScheduledSources();
    this.#stopTimeTimer();
    this.#setBuffering(false);
    this.#emit('timeupdate', { currentTimeMs: this.#positionMs, durationMs: this.#durationMs });
  }

  async seek(ms) {
    const clamped = Math.max(0, Math.min(this.#durationMs, ms));
    this.#positionMs = clamped;
    this.#stopScheduledSources();
    if (this.#playing) {
      await this.#startPlaybackFrom(clamped);
    } else {
      this.#emit('timeupdate', { currentTimeMs: clamped, durationMs: this.#durationMs });
    }
  }

  destroy() {
    this.#requestController.abort();
    this.#playing = false;
    this.#buffering = false;
    this.#stopScheduledSources();
    this.#stopTimeTimer();
    this.#decodedCache.clear();
    this.#segmentPackets.clear();
    this.#segmentPromises.clear();
    this.#segmentChunks.clear();
    this.#firstPacket = null;
    this.#secondPacket = null;
    if (this.#audioCtx) {
      this.#audioCtx.close().catch(() => {});
      this.#audioCtx = null;
    }
  }

  async #checkWebCodecsSupport() {
    if (typeof AudioDecoder === 'undefined') return false;
    try {
      const res = await AudioDecoder.isConfigSupported({
        codec: 'opus',
        sampleRate: 48000,
        numberOfChannels: 2
      });
      return Boolean(res?.supported);
    } catch {
      return false;
    }
  }

  async #fetchAllSegments() {
    const run = ++this.#segmentFetchRun;
    let index = 0;
    const { signal } = this.#requestController;
    while (!signal.aborted && !this.#allSegmentsDone && !this.#secondError) {
      const pkt = await this.#ensureSegment(index);
      if (signal.aborted || run !== this.#segmentFetchRun) return;
      if (!pkt || (this.#totalChunks > 0 && pkt.firstChunkIndex + pkt.chunkCount >= this.#totalChunks)) {
        this.#allSegmentsDone = !this.#secondError;
        break;
      }
      index++;
    }
  }

  #segmentIndexForChunk(chunkIndex) {
    const firstCount = this.#firstPacket ? this.#firstPacket.chunkCount : 0;
    if (chunkIndex < firstCount) return -1;
    const chunksPerSeg = Math.max(1, Math.floor(this.#segmentMs / this.#chunkMs));
    return Math.floor((chunkIndex - firstCount) / chunksPerSeg);
  }

  async #ensureSegment(segIndex) {
    const { signal } = this.#requestController;
    if (signal.aborted || segIndex < 0) return null;
    if (this.#segmentPackets.has(segIndex)) {
      return this.#segmentPackets.get(segIndex);
    }
    if (this.#allSegmentsDone) return null;
    if (this.#segmentPromises.has(segIndex)) {
      return this.#segmentPromises.get(segIndex);
    }

    const url = this.#segmentUrlTemplate.replace('{index}', String(segIndex));
    const p = (async () => {
      try {
        const { resp, buf } = await this.#fetchPacket(url, true);
        signal.throwIfAborted();
        const hdrTotal = Number(resp.headers.get('X-Weblink-Total-Chunks') || '0');
        const hasTotal = Number.isSafeInteger(hdrTotal) && hdrTotal > 0;
        if (resp.status === 204) {
          if (!hasTotal) throw new Error(`Missing or invalid chunk count for ${url}`);
          this.#totalChunks = hdrTotal;
          return null;
        }
        const pkt = parsePacket(buf);
        this.#segmentPackets.set(segIndex, pkt);
        for (const [cIdx, chunk] of pkt.chunks.entries()) {
          this.#segmentChunks.set(cIdx, { packet: pkt, chunk });
        }
        if (pkt.totalChunks > 0) {
          this.#totalChunks = pkt.totalChunks;
        } else if (hasTotal) {
          this.#totalChunks = hdrTotal;
        }
        return pkt;
      } catch (err) {
        if (signal.aborted) return null;
        if (this.#secondError && !(this.#secondError instanceof PacketRetriesExhaustedError)) return null;
        this.#secondError = err;
        this.#emit('error', err);
        return null;
      } finally {
        this.#segmentPromises.delete(segIndex);
      }
    })();

    this.#segmentPromises.set(segIndex, p);
    return p;
  }

  async #waitForChunk(chunkIndex) {
    if (this.#hasChunk(chunkIndex)) return true;
    if (this.#segmentUrlTemplate) {
      const segIndex = this.#segmentIndexForChunk(chunkIndex);
      if (segIndex >= 0) {
        await this.#ensureSegment(segIndex);
        return this.#hasChunk(chunkIndex);
      }
    }
    await this.#secondPromise;
    return this.#hasChunk(chunkIndex);
  }

  async #fetchPacket(url, segment = false) {
    const { signal } = this.#requestController;
    let retries = 0;
    while (true) {
      signal.throwIfAborted();
      let resp;
      let failure;
      try {
        resp = await fetch(url, { credentials: 'omit', signal });
        signal.throwIfAborted();
        if (resp.ok && resp.status !== 202) {
          const buf = segment && resp.status === 204 ? null : await resp.arrayBuffer();
          signal.throwIfAborted();
          return { resp, buf };
        }
      } catch (err) {
        signal.throwIfAborted();
        if (err?.name === 'AbortError') throw err;
        failure = err;
      }

      if (resp?.status === 202) {
        const fallback = segment ? 1 : 2;
        const retryAfter = parseInt(resp.headers.get('Retry-After'), 10);
        await waitForRetry((Number.isFinite(retryAfter) ? Math.max(1, retryAfter) : fallback) * 1000, signal);
        continue;
      }

      if (resp && !resp.ok) {
        const { status } = resp;
        const failedJob = status === 502 && resp.headers.get('X-Weblink-Job-Failed') === '1';
        resp.body?.cancel().catch(() => {});
        if (failedJob) throw new Error(`Job failed (502) for ${url}`);
        if (status === 404) throw new WeblinkJobUnavailableError(url);
        failure = new Error(`${segment ? 'Segment' : 'Packet'} fetch failed (${status}) for ${url}`);
        if (status !== 502 && status !== 503 && status !== 504) throw failure;
      }

      if (retries >= PACKET_RETRY_DELAYS_MS.length) throw new PacketRetriesExhaustedError(failure);
      await waitForRetry(PACKET_RETRY_DELAYS_MS[retries++], signal);
    }
  }

  async #startPlaybackFrom(ms) {
    const gen = ++this.#playGen;
    const chunkIndex = Math.floor(ms / this.#chunkMs);
    const offsetSec = (ms % this.#chunkMs) / 1000;

    if (!this.#hasChunk(chunkIndex)) {
      if (this.#secondError) {
        this.#emit('error', this.#secondError);
        this.pause();
        return;
      }
      if (this.#secondPacket || this.#allSegmentsDone) {
        this.#setBuffering(false);
        this.#handleEnded();
        return;
      }
      this.#positionMs = ms;
      this.#setBuffering(true);
      await this.#waitForChunk(chunkIndex);
      if (gen !== this.#playGen || !this.#playing) return;
      if (this.#secondError) {
        this.pause();
        return;
      }
    }

    if (this.#totalChunks > 0 && chunkIndex >= this.#totalChunks) {
      this.#handleEnded();
      return;
    }

    let buffer;
    try {
      buffer = await this.#getDecodedChunk(chunkIndex);
    } catch (err) {
      if (gen !== this.#playGen || !this.#playing) return;
      this.#emit('error', err);
      this.pause();
      return;
    }

    if (gen !== this.#playGen || !this.#playing) return;
    if (!buffer) {
      if (this.#secondError) {
        this.pause();
      } else {
        this.#handleEnded();
      }
      return;
    }

    const now = this.#audioCtx.currentTime;
    this.#playAnchorCtxTime = now;
    this.#playAnchorPosMs = ms;
    this.#nextScheduleCtxTime = now;
    this.#scheduledUntilChunk = chunkIndex - 1;

    this.#setBuffering(false);
    if (gen !== this.#playGen || !this.#playing) return;
    this.#scheduleChunk(chunkIndex, buffer, offsetSec, gen);
    this.#evictDistantChunks(chunkIndex);
    this.#startTimeTimer();

    // Pre-decode next chunk
    this.#pumpNextChunks(chunkIndex + 1, gen);
  }

  #scheduleChunk(chunkIndex, buffer, offsetSec, gen) {
    if (gen !== this.#playGen || !this.#playing) return;
    if (offsetSec >= buffer.duration) {
      this.#pumpNextChunks(chunkIndex + 1, gen);
      return;
    }

    const src = this.#audioCtx.createBufferSource();
    src.buffer = buffer;
    src.connect(this.#audioCtx.destination);

    const now = this.#audioCtx.currentTime;
    const stalled = now > this.#nextScheduleCtxTime + 0.005;
    const startTime = Math.max(now, this.#nextScheduleCtxTime);
    if (stalled && offsetSec === 0) {
      this.#playAnchorPosMs = chunkIndex * this.#chunkMs;
      this.#playAnchorCtxTime = startTime;
    }

    const playDuration = buffer.duration - offsetSec;
    src.start(startTime, offsetSec);
    this.#nextScheduleCtxTime = startTime + playDuration;
    this.#scheduledUntilChunk = chunkIndex;
    this.#activeSources.add(src);

    src.onended = () => {
      this.#activeSources.delete(src);
      if (gen !== this.#playGen || !this.#playing) return;

      this.#evictDistantChunks(chunkIndex + 1);
      const nextIdx = chunkIndex + 1;
      if (this.#secondError && !this.#hasChunk(nextIdx)) {
        this.pause();
        return;
      }
      if (this.#totalChunks > 0 && nextIdx >= this.#totalChunks && this.#activeSources.size === 0) {
        this.#handleEnded();
      } else {
        if (this.#activeSources.size === 0 && !this.#hasChunk(this.#scheduledUntilChunk + 1) && !this.#secondPacket) {
          this.#positionMs = this.currentTimeMs;
          this.#setBuffering(true);
        }
        this.#pumpNextChunks(this.#scheduledUntilChunk + 1, gen);
      }
    };

    // Pre-decode and schedule up to 2 chunks ahead while this one plays for gapless joins
    if (this.#activeSources.size < 3 && this.#scheduledUntilChunk < chunkIndex + 1) {
      this.#pumpNextChunks(chunkIndex + 1, gen);
    }
  }

  async #pumpNextChunks(startIndex, gen) {
    if (gen !== this.#playGen || !this.#playing) return;
    // Keep at most current + next scheduled/decoded
    if (this.#scheduledUntilChunk >= startIndex) return;
    if (this.#totalChunks > 0 && startIndex >= this.#totalChunks) return;

    if (!this.#hasChunk(startIndex)) {
      if (this.#secondError) {
        this.pause();
        return;
      }
      if (this.#secondPacket || this.#allSegmentsDone) return; // truly at end
      if (this.#activeSources.size === 0) {
        this.#positionMs = this.currentTimeMs;
        this.#setBuffering(true);
      }
      await this.#waitForChunk(startIndex);
      if (gen !== this.#playGen || !this.#playing) return;
      if (this.#secondError) {
        this.pause();
        return;
      }
      if (this.#audioCtx.currentTime > this.#nextScheduleCtxTime + 0.005) {
        this.#playAnchorPosMs = startIndex * this.#chunkMs;
        this.#playAnchorCtxTime = this.#audioCtx.currentTime;
      }
      this.#setBuffering(false);
    }

    try {
      const buf = await this.#getDecodedChunk(startIndex);
      if (gen !== this.#playGen || !this.#playing) return;
      if (!buf) {
        if (this.#totalChunks > 0 && startIndex >= this.#totalChunks && this.#activeSources.size === 0) {
          this.#handleEnded();
        }
        return;
      }
      if (this.#scheduledUntilChunk < startIndex) {
        this.#scheduleChunk(startIndex, buf, 0, gen);
      }
    } catch (err) {
      if (gen !== this.#playGen || !this.#playing) return;
      this.#emit('error', err);
    }
  }

  #hasChunk(chunkIndex) {
    if (this.#firstPacket?.chunks.has(chunkIndex)) return true;
    if (this.#segmentChunks.has(chunkIndex)) return true;
    if (this.#secondPacket?.chunks.has(chunkIndex)) return true;
    return false;
  }

  #findChunkEntry(chunkIndex) {
    if (this.#firstPacket?.chunks.has(chunkIndex)) {
      return { packet: this.#firstPacket, chunk: this.#firstPacket.chunks.get(chunkIndex) };
    }
    if (this.#segmentChunks.has(chunkIndex)) {
      return this.#segmentChunks.get(chunkIndex);
    }
    if (this.#secondPacket?.chunks.has(chunkIndex)) {
      return { packet: this.#secondPacket, chunk: this.#secondPacket.chunks.get(chunkIndex) };
    }
    return null;
  }

  async #getDecodedChunk(chunkIndex) {
    if (this.#decodedCache.has(chunkIndex)) {
      return this.#decodedCache.get(chunkIndex);
    }
    if (this.#decodingInFlight.has(chunkIndex)) {
      return this.#decodingInFlight.get(chunkIndex);
    }

    const entry = this.#findChunkEntry(chunkIndex);
    if (!entry) return null;

    const promise = this.#decryptAndDecode(entry.packet, entry.chunk)
      .then((audioBuffer) => {
        this.#requestController.signal.throwIfAborted();
        this.#decodedCache.set(chunkIndex, audioBuffer);
        this.#evictDistantChunks(chunkIndex);
        return audioBuffer;
      })
      .finally(() => {
        this.#decodingInFlight.delete(chunkIndex);
      });

    this.#decodingInFlight.set(chunkIndex, promise);
    return promise;
  }

  async #decryptAndDecode(packet, chunk) {
    const nonce = buildNonce(packet.salt, chunk.chunkIndex);
    const aad = buildAad(packet.jobId, packet.salt, chunk.chunkIndex);

    const plainBuf = await globalThis.crypto.subtle.decrypt(
      { name: 'AES-GCM', iv: nonce, additionalData: aad, tagLength: 128 },
      this.#cryptoKey,
      chunk.ciphertext
    );

    const view = new DataView(plainBuf);
    const preRollCount = view.getUint16(0, false);
    const audioPacketCount = view.getUint16(2, false);
    let off = 4;
    const preRoll = [];
    const audio = [];
    for (let i = 0; i < preRollCount + audioPacketCount; i++) {
      const len = view.getUint16(off, false);
      off += 2;
      const pkt = new Uint8Array(plainBuf, off, len);
      off += len;
      if (i < preRollCount) preRoll.push(pkt);
      else audio.push(pkt);
    }

    if (this.#useWebCodecs) {
      try {
        return await this.#decodeWithWebCodecs(preRoll, audio, preRollCount * 960);
      } catch {
        // Fallback to Ogg + decodeAudioData if WebCodecs fails
        this.#useWebCodecs = false;
      }
    }

    const oggBuf = buildOggOpusFromPackets(preRoll, audio, preRollCount * 960);
    return await this.#audioCtx.decodeAudioData(oggBuf);
  }

  async #decodeWithWebCodecs(preRoll, audio, preRollSamples) {
    const decodedFrames = [];
    let totalFrames = 0;

    const decoder = new AudioDecoder({
      output: (audioData) => {
        decodedFrames.push(audioData);
        totalFrames += audioData.numberOfFrames;
      },
      error: (err) => {
        throw err;
      }
    });

    decoder.configure({
      codec: 'opus',
      sampleRate: 48000,
      numberOfChannels: 2
    });

    const all = [...preRoll, ...audio];
    for (let i = 0; i < all.length; i++) {
      decoder.decode(
        new EncodedAudioChunk({
          type: 'key',
          timestamp: i * 20_000,
          data: all[i]
        })
      );
    }
    await decoder.flush();
    decoder.close();

    const keepFrames = Math.max(0, totalFrames - preRollSamples);
    const audioBuffer = this.#audioCtx.createBuffer(2, keepFrames, 48000);
    const left = audioBuffer.getChannelData(0);
    const right = audioBuffer.getChannelData(1);

    let frameCursor = 0;
    let outCursor = 0;

    for (const frame of decodedFrames) {
      const count = frame.numberOfFrames;
      const isPlanar = frame.format?.endsWith('-planar');
      const tmpL = new Float32Array(count);
      const tmpR = new Float32Array(count);

      if (isPlanar) {
        frame.copyTo(tmpL, { planeIndex: 0, format: 'f32-planar' });
        frame.copyTo(tmpR, { planeIndex: 1, format: 'f32-planar' });
      } else {
        const interleaved = new Float32Array(count * 2);
        frame.copyTo(interleaved, { planeIndex: 0, format: 'f32' });
        for (let i = 0; i < count; i++) {
          tmpL[i] = interleaved[i * 2];
          tmpR[i] = interleaved[i * 2 + 1];
        }
      }
      frame.close();

      for (let i = 0; i < count; i++) {
        if (frameCursor >= preRollSamples && outCursor < keepFrames) {
          left[outCursor] = tmpL[i];
          right[outCursor] = tmpR[i];
          outCursor++;
        }
        frameCursor++;
      }
    }

    return audioBuffer;
  }

  #evictDistantChunks(centerChunk) {
    for (const key of this.#decodedCache.keys()) {
      if (key < centerChunk - 1 || key > centerChunk + 2) {
        this.#decodedCache.delete(key);
      }
    }
  }

  #stopScheduledSources() {
    this.#playGen++;
    for (const src of this.#activeSources) {
      try {
        src.onended = null;
        src.stop();
        src.disconnect();
      } catch {
        // already stopped
      }
    }
    this.#activeSources.clear();
  }

  #setBuffering(state) {
    if (this.#buffering === state) return;
    this.#buffering = state;
    this.#emit('buffering', { buffering: state });
  }

  #startTimeTimer() {
    this.#stopTimeTimer();
    this.#timeTimer = setInterval(() => {
      if (!this.#playing) return;
      const t = this.currentTimeMs;
      this.#positionMs = t;
      this.#emit('timeupdate', { currentTimeMs: t, durationMs: this.#durationMs });
    }, 100);
  }

  #stopTimeTimer() {
    if (this.#timeTimer !== null) {
      clearInterval(this.#timeTimer);
      this.#timeTimer = null;
    }
  }

  #handleEnded() {
    this.#playing = false;
    this.#positionMs = this.#durationMs;
    this.#stopTimeTimer();
    this.#setBuffering(false);
    this.#emit('timeupdate', { currentTimeMs: this.#durationMs, durationMs: this.#durationMs });
    this.#emit('ended', {});
  }
}
