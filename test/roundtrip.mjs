import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { webcrypto } from 'node:crypto';
import { parsePacket, buildNonce, buildAad } from '../web/weblink-player.js';

const subtle = webcrypto.subtle;

function b64UrlToBytes(str) {
  const padded = str.replace(/-/g, '+').replace(/_/g, '/') + '==='.slice((str.length + 3) % 4);
  return Uint8Array.from(Buffer.from(padded, 'base64'));
}

function parsePacketArray(buf) {
  const pkt = parsePacket(buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength));
  return {
    ...pkt,
    chunks: Array.from(pkt.chunks.values())
  };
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

  const first = parsePacketArray(firstBuf);
  const second = parsePacketArray(secondBuf);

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
  const shortFirst = parsePacketArray(fs.readFileSync(path.join(vecDir, 'short_first.wlnk')));
  const shortSecond = parsePacketArray(fs.readFileSync(path.join(vecDir, 'short_second.wlnk')));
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
