# Weblink v2 Protocol Specification

This document defines the `WLNK` binary container format and cryptographic scheme used by Weblink v2. All multi-byte integers are **big-endian** unless explicitly noted.

---

## 1. Cryptography

- **Cipher:** AES-256-GCM with a 128-bit authentication tag appended to the ciphertext.
- **Key:** 32 random bytes generated per track by the owner's backend. Transported to Weblink in the `X-Weblink-Key` header as unpadded `base64url`.
- **Nonce (12 bytes):**
  ```
  salt (8 bytes, random per job) || chunkIndex (u32 big-endian)
  ```
  Because `chunkIndex` increments per chunk and `salt` is random per job, nonces never repeat even if a key is ever reused.
- **AAD (28 bytes):**
  ```
  jobId (16 bytes) || salt (8 bytes) || chunkIndex (u32 big-endian)
  ```
  Binds every encrypted chunk to its exact job and position so chunks cannot be reordered or transplanted across jobs.
- **Key Handling on Server:** Weblink holds the key in memory only during encoding, never logs it, never writes it to disk, never returns it, and zeroes the key byte array as soon as the final chunk is encrypted (or on failure).

---

## 2. Packet Container (`WLNK`)

Each prepared track exposes the following packets:
- **FIRST (`type = 1`):** Contains chunks `0 .. (firstMs / chunkMs) - 1`.
- **SECOND (`type = 2`):** Contains all remaining chunks. Weblink assembles it for a `/second` request or a push delivery. If the track is shorter than `firstMs`, `SECOND` is still valid with `chunkCount = 0`.
- **Progressive segments (`type = 2`):** Each packet contains a consecutive subset of the chunks after FIRST. When encoding is complete, segment responses include `X-Weblink-Total-Chunks` with the count across FIRST and all segments. A segment index beyond the end of a completed job returns `204 No Content` with that header. A missing, expired, or evicted job returns `404 Not Found`. A segment still being encoded returns `202 Accepted` with `Retry-After`.
- **Job renewal:** Packet requests refresh the job's idle lifetime. Storage pressure or a server restart can still remove a job. On a packet `404`, the player reports `WeblinkJobUnavailableError`. An authorized app can prepare a fresh session and seek to the previous position. The demo does this once per selected track.
- **Failed jobs and retries:** FIRST, SECOND, and segment endpoints return `502 Bad Gateway` with `X-Weblink-Job-Failed: 1` when the encoding job has failed. The player treats this as terminal. For unmarked `502`, `503`, and `504` responses and network failures, it waits 250 ms, 500 ms, 1 s, 2 s, 4 s, and 4 s between attempts. If playback pauses after a segment exhausts its retries, calling `play()` again resumes from the current position and reuses downloaded packets. The job must still be available on the server.

### Header (48 bytes)

| Offset | Size | Field | Description |
| --- | --- | --- | --- |
| 0 | 4 | `magic` | ASCII `WLNK` (`0x57 0x4C 0x4E 0x4B`) |
| 4 | 1 | `version` | `1` |
| 5 | 1 | `type` | `1` = FIRST, `2` = SECOND |
| 6 | 2 | `reserved` | `0` |
| 8 | 16 | `jobId` | 16 random bytes |
| 24 | 8 | `salt` | 8 random bytes per job |
| 32 | 2 | `chunkMs` | Chunk duration in milliseconds (e.g. `5000`) |
| 34 | 1 | `preRollPackets` | Number of pre-roll Opus packets (e.g. `3`) |
| 35 | 1 | `reserved` | `0` |
| 36 | 4 | `firstChunkIndex` | FIRST: `0`; SECOND: `firstMs / chunkMs` |
| 40 | 4 | `chunkCount` | Number of chunks in this packet |
| 44 | 4 | `totalChunks` | Total chunks in the track (`0` if unknown in FIRST; always exact in SECOND) |

### Chunk Table (`chunkCount * 8` bytes)

Immediately follows the 48-byte header:

| Size | Field | Description |
| --- | --- | --- |
| 4 | `cipherLength` | Encrypted chunk length in bytes (includes 16-byte GCM tag) |
| 2 | `audioPackets` | Number of real 20 ms Opus packets in this chunk (excludes pre-roll) |
| 2 | `reserved` | `0` |

### Payload

Concatenated AES-256-GCM ciphertexts for each chunk in order. Players compute any chunk's byte offset by summing preceding `cipherLength` values from the chunk table, allowing them to slice `SECOND` and decrypt only the chunk(s) needed for playback or seeking.

---

## 3. Chunk Plaintext

Each chunk's decrypted plaintext has the following layout:

```text
u16  preRollCount       (0 for chunk 0; otherwise min(preRollPackets, prior packets available))
u16  audioPacketCount   (number of real 20 ms Opus frames in this chunk)
repeat (preRollCount + audioPacketCount) times, in playback order:
    u16  packetLength
    bytes[packetLength]  Opus packet (48 kHz stereo, 960 samples = 20 ms)
```

- **Pre-roll:** Copied from the end of the previous chunk so the Opus decoder warms up cleanly without clicks at chunk boundaries. Pre-roll frames are decoded and their samples (`preRollCount * 960`) are discarded.
- **Audio time:** Chunk `i` covers `[i * chunkMs, (i + 1) * chunkMs)`. Only `audioPacketCount` counts toward track duration (`audioPacketCount * 20 ms`).
