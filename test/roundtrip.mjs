import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { webcrypto } from 'node:crypto';

const subtle = webcrypto.subtle;

function b64UrlToBytes(str) {
  const padded = str.replace(/-/g, '+').replace(/_/g, '/') + '==='.slice((str.length + 3) % 4);
  return Uint8Array.from(Buffer.from(padded, 'base64'));
}

function parsePacket(buf) {
  const view = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  const magic = String.fromCharCode(buf[0], buf[1], buf[2], buf[3]);
  assert.equal(magic, 'WLNK', 'magic must be WLNK');
  const version = buf[4];
  assert.equal(version, 1, 'version must be 1');
  const type = buf[5];
  const jobId = buf.slice(8, 24);
  const salt = buf.slice(24, 32);
  const chunkMs = view.getUint16(32, false);
  const preRollPackets = buf[34];
  const firstChunkIndex = view.getUint32(36, false);
  const chunkCount = view.getUint32(40, false);
  const totalChunks = view.getUint32(44, false);

  const tableOffset = 48;
  let payloadOffset = tableOffset + chunkCount * 8;
  const chunks = [];
  for (let i = 0; i < chunkCount; i++) {
    const entryOffset = tableOffset + i * 8;
    const cipherLength = view.getUint32(entryOffset, false);
    const audioPackets = view.getUint16(entryOffset + 4, false);
    const ciphertext = buf.slice(payloadOffset, payloadOffset + cipherLength);
    payloadOffset += cipherLength;
    chunks.push({
      chunkIndex: firstChunkIndex + i,
      audioPackets,
      ciphertext
    });
  }
  assert.equal(payloadOffset, buf.byteLength, 'packet length must match table');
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

function buildNonce(salt, chunkIndex) {
  const nonce = new Uint8Array(12);
  nonce.set(salt, 0);
  new DataView(nonce.buffer).setUint32(8, chunkIndex, false);
  return nonce;
}

function buildAad(jobId, salt, chunkIndex) {
  const aad = new Uint8Array(28);
  aad.set(jobId, 0);
  aad.set(salt, 16);
  new DataView(aad.buffer).setUint32(24, chunkIndex, false);
  return aad;
}

async function decryptChunk(cryptoKey, packet, chunk, overrideIndex = chunk.chunkIndex) {
  const nonce = buildNonce(packet.salt, overrideIndex);
  const aad = buildAad(packet.jobId, packet.salt, overrideIndex);
  const plainBuf = await subtle.decrypt(
    { name: 'AES-GCM', iv: nonce, additionalData: aad, tagLength: 128 },
    cryptoKey,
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
  assert.equal(off, plainBuf.byteLength, 'plaintext length must match packets');
  return { preRollCount, audioPacketCount, preRoll, audio };
}

function verifySyntheticPacket(pkt, globalPacketIndex) {
  const expectedLen = (globalPacketIndex % 40) + 10;
  assert.equal(pkt.length, expectedLen, `packet ${globalPacketIndex} length`);
  for (let j = 0; j < expectedLen; j++) {
    assert.equal(pkt[j], (globalPacketIndex * 31 + j) & 0xff, `packet ${globalPacketIndex} byte ${j}`);
  }
}

async function main() {
  const vecDir = process.argv[2];
  assert.ok(vecDir, 'Usage: node test/roundtrip.mjs <vectorsDir>');

  const meta = JSON.parse(fs.readFileSync(path.join(vecDir, 'meta.json'), 'utf8'));
  const keyBytes = b64UrlToBytes(meta.key);
  const cryptoKey = await subtle.importKey('raw', keyBytes, 'AES-GCM', false, ['decrypt']);

  const firstBuf = fs.readFileSync(path.join(vecDir, 'first.wlnk'));
  const secondBuf = fs.readFileSync(path.join(vecDir, 'second.wlnk'));

  const first = parsePacket(firstBuf);
  const second = parsePacket(secondBuf);

  assert.equal(first.type, 1);
  assert.equal(second.type, 2);
  assert.equal(first.firstChunkIndex, 0);
  assert.equal(first.chunkCount, 2);
  assert.equal(second.firstChunkIndex, 2);
  assert.equal(second.chunkCount, 1);
  assert.equal(second.totalChunks, 3);

  let totalAudioPackets = 0;
  for (const [pktInfo, expectedChunks] of [[first, 2], [second, 1]]) {
    assert.equal(pktInfo.chunks.length, expectedChunks);
    for (const chunk of pktInfo.chunks) {
      const dec = await decryptChunk(cryptoKey, pktInfo, chunk);
      assert.equal(dec.audioPacketCount, chunk.audioPackets);
      const expectedPreRoll = chunk.chunkIndex === 0 ? 0 : meta.preRollPackets;
      assert.equal(dec.preRollCount, expectedPreRoll);

      const startGlobalIdx = chunk.chunkIndex * (meta.chunkMs / 20);
      for (let i = 0; i < dec.preRoll.length; i++) {
        verifySyntheticPacket(dec.preRoll[i], startGlobalIdx - dec.preRoll.length + i);
      }
      for (let i = 0; i < dec.audio.length; i++) {
        verifySyntheticPacket(dec.audio[i], startGlobalIdx + i);
      }
      totalAudioPackets += dec.audioPacketCount;
    }
  }

  assert.equal(totalAudioPackets, meta.totalPackets);
  assert.equal(totalAudioPackets * 20, meta.durationMs);

  // Verify AAD binding: decrypting chunk 0 with chunkIndex=1 must fail
  await assert.rejects(
    () => decryptChunk(cryptoKey, first, first.chunks[0], 1),
    'AAD/nonce mismatch must fail decryption'
  );

  // Verify tampering ciphertext fails
  const tampered = new Uint8Array(first.chunks[0].ciphertext);
  tampered[0] ^= 0xff;
  await assert.rejects(
    () => decryptChunk(cryptoKey, first, { ...first.chunks[0], ciphertext: tampered }),
    'Tampered ciphertext must fail decryption'
  );

  // Verify wrong key fails
  const wrongKey = await subtle.importKey('raw', new Uint8Array(32), 'AES-GCM', false, ['decrypt']);
  await assert.rejects(
    () => decryptChunk(wrongKey, first, first.chunks[0]),
    'Wrong key must fail decryption'
  );

  // Verify short track (< firstMs): SECOND has chunkCount = 0
  const shortFirst = parsePacket(fs.readFileSync(path.join(vecDir, 'short_first.wlnk')));
  const shortSecond = parsePacket(fs.readFileSync(path.join(vecDir, 'short_second.wlnk')));
  assert.equal(shortFirst.chunkCount, 1);
  assert.equal(shortFirst.totalChunks, 1);
  assert.equal(shortSecond.chunkCount, 0);
  assert.equal(shortSecond.totalChunks, 1);
  const shortDec = await decryptChunk(cryptoKey, shortFirst, shortFirst.chunks[0]);
  assert.equal(shortDec.audioPacketCount, 50);

  console.log('Cross-language roundtrip test passed (all chunks, AAD, tamper, wrong key, short track).');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
