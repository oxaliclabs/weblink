package xyz.oxalic.weblink.audio;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class PacketCodec {
    static final byte[] MAGIC = "WLNK".getBytes(StandardCharsets.US_ASCII);
    static final byte VERSION = 1;
    static final byte TYPE_FIRST = 1;
    static final byte TYPE_SECOND = 2;
    static final int HEADER_SIZE = 48;
    static final int CHUNK_COUNT_OFFSET = 40;
    static final int CHUNK_ENTRY_SIZE = 8;
    static final int KEY_BYTES = 32;
    static final int JOB_ID_BYTES = 16;
    static final int SALT_BYTES = 8;
    static final int GCM_TAG_BITS = 128;

    private PacketCodec() {}

    static final class EncryptedChunk {
        final int chunkIndex;
        final int audioPacketCount;
        final byte[] ciphertext;

        EncryptedChunk(int chunkIndex, int audioPacketCount, byte[] ciphertext) {
            this.chunkIndex = chunkIndex;
            this.audioPacketCount = audioPacketCount;
            this.ciphertext = ciphertext;
        }
    }

    static byte[] encodeChunkPlaintext(List<byte[]> preRoll, List<byte[]> audioPackets) {
        int preRollCount = preRoll.size();
        int audioCount = audioPackets.size();
        int totalSize = 4;
        for (byte[] p : preRoll) {
            totalSize += 2 + p.length;
        }
        for (byte[] p : audioPackets) {
            totalSize += 2 + p.length;
        }

        ByteBuffer buf = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN);
        buf.putShort((short) preRollCount);
        buf.putShort((short) audioCount);
        for (byte[] p : preRoll) {
            buf.putShort((short) p.length);
            buf.put(p);
        }
        for (byte[] p : audioPackets) {
            buf.putShort((short) p.length);
            buf.put(p);
        }
        return buf.array();
    }

    static EncryptedChunk encryptChunk(
        SecretKeySpec keySpec,
        byte[] jobId,
        byte[] salt,
        int chunkIndex,
        List<byte[]> preRoll,
        List<byte[]> audioPackets
    ) throws GeneralSecurityException {
        byte[] plaintext = encodeChunkPlaintext(preRoll, audioPackets);
        byte[] nonce = buildNonce(salt, chunkIndex);
        byte[] aad = buildAad(jobId, salt, chunkIndex);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, nonce));
        cipher.updateAAD(aad);
        byte[] ciphertext = cipher.doFinal(plaintext);
        return new EncryptedChunk(chunkIndex, audioPackets.size(), ciphertext);
    }

    static byte[] buildPacket(
        byte type,
        byte[] jobId,
        byte[] salt,
        int chunkMs,
        int preRollPackets,
        int firstChunkIndex,
        int totalChunks,
        List<EncryptedChunk> chunks
    ) {
        if (jobId.length != JOB_ID_BYTES) {
            throw new IllegalArgumentException("jobId must be 16 bytes");
        }
        if (salt.length != SALT_BYTES) {
            throw new IllegalArgumentException("salt must be 8 bytes");
        }

        int chunkCount = chunks.size();
        int payloadSize = 0;
        for (EncryptedChunk c : chunks) {
            payloadSize += c.ciphertext.length;
        }

        int totalSize = HEADER_SIZE + (chunkCount * CHUNK_ENTRY_SIZE) + payloadSize;
        ByteBuffer out = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN);

        // 48-byte header
        out.put(MAGIC);
        out.put(VERSION);
        out.put(type);
        out.putShort((short) 0);
        out.put(jobId);
        out.put(salt);
        out.putShort((short) chunkMs);
        out.put((byte) preRollPackets);
        out.put((byte) 0);
        out.putInt(firstChunkIndex);
        out.putInt(chunkCount);
        out.putInt(totalChunks);

        // Chunk table
        for (EncryptedChunk c : chunks) {
            out.putInt(c.ciphertext.length);
            out.putShort((short) c.audioPacketCount);
            out.putShort((short) 0);
        }

        // Payload
        for (EncryptedChunk c : chunks) {
            out.put(c.ciphertext);
        }

        return out.array();
    }

    static byte[] buildNonce(byte[] salt, int chunkIndex) {
        ByteBuffer buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
        buf.put(salt);
        buf.putInt(chunkIndex);
        return buf.array();
    }

    static byte[] buildAad(byte[] jobId, byte[] salt, int chunkIndex) {
        ByteBuffer buf = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN);
        buf.put(jobId);
        buf.put(salt);
        buf.putInt(chunkIndex);
        return buf.array();
    }
}
