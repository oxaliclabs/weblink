package xyz.oxalic.weblink.audio;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;

final class OggOpusOutput {
    private static final int END_OF_STREAM = 4;
    private static final int SAMPLES_PER_PACKET = 960;
    private static final byte[] VENDOR = "Weblink".getBytes(StandardCharsets.US_ASCII);

    private final OutputStream output;
    private final int serial = ThreadLocalRandom.current().nextInt();
    private int sequence;
    private long samples;
    private byte[] pending;

    OggOpusOutput(OutputStream output) throws IOException {
        this.output = output;
        ByteBuffer head = littleEndian(19);
        head.put("OpusHead".getBytes(StandardCharsets.US_ASCII));
        head.put((byte) 1).put((byte) 2).putShort((short) 0);
        head.putInt(48_000).putShort((short) 0).put((byte) 0);
        writePage(head.array(), 2, 0);

        ByteBuffer tags = littleEndian(16 + VENDOR.length);
        tags.put("OpusTags".getBytes(StandardCharsets.US_ASCII));
        tags.putInt(VENDOR.length).put(VENDOR).putInt(0);
        writePage(tags.array(), 0, 0);
        output.flush();
    }

    void writePacket(byte[] packet) throws IOException {
        if (pending != null) writeAudioPage(0);
        pending = packet.clone();
    }

    void finish() throws IOException {
        if (pending != null) writeAudioPage(END_OF_STREAM);
        output.flush();
    }

    private void writeAudioPage(int flags) throws IOException {
        samples += SAMPLES_PER_PACKET;
        writePage(pending, flags, samples);
        pending = null;
        if (samples % (SAMPLES_PER_PACKET * 10) == 0) output.flush();
    }

    private void writePage(byte[] payload, int flags, long granule) throws IOException {
        int segments = payload.length / 255 + 1;
        if (segments > 255) throw new IOException("Opus packet is too large");

        ByteBuffer page = littleEndian(27 + segments + payload.length);
        page.put("OggS".getBytes(StandardCharsets.US_ASCII));
        page.put((byte) 0).put((byte) flags).putLong(granule);
        page.putInt(serial).putInt(sequence++).putInt(0);
        page.put((byte) segments);
        for (int i = 1; i < segments; i++) page.put((byte) 255);
        page.put((byte) (payload.length % 255)).put(payload);
        page.putInt(22, checksum(page.array()));
        output.write(page.array());
    }

    private static ByteBuffer littleEndian(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int checksum(byte[] page) {
        int result = 0;
        for (byte value : page) {
            result ^= (value & 0xff) << 24;
            for (int bit = 0; bit < 8; bit++) {
                result = (result << 1) ^ (result < 0 ? 0x04c11db7 : 0);
            }
        }
        return result;
    }
}
