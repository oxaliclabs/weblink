package xyz.oxalic.weblink.audio;

import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.crypto.spec.SecretKeySpec;

final class PrepareJob {
    enum State {
        PREPARING,
        FIRST_READY,
        DONE,
        FAILED
    }

    private static final long FRAME_TIMEOUT_NS = Duration.ofSeconds(12).toNanos();

    final String jobId;
    final byte[] jobIdBytes;
    final byte[] salt;
    final long durationMs;
    final int firstMs;
    final int chunkMs;
    final int segmentMs;
    final int preRollPackets;
    final long jobTtlSeconds;
    final Instant createdAt;

    volatile Instant expiresAt;
    volatile Instant lastAccessedAt;
    volatile boolean downloaded;
    volatile State state = State.PREPARING;
    volatile String errorMessage;
    volatile int chunksDone;
    volatile int totalChunks;
    volatile byte[] firstPacket;
    volatile String pushState = "NONE";

    final CopyOnWriteArrayList<byte[]> segments = new CopyOnWriteArrayList<>();
    final ConcurrentHashMap<Integer, CompletableFuture<byte[]>> segmentFutures = new ConcurrentHashMap<>();

    final CompletableFuture<Void> firstReadyFuture = new CompletableFuture<>();
    final CompletableFuture<Void> doneFuture = new CompletableFuture<>();

    PrepareJob(
        String jobId,
        byte[] jobIdBytes,
        byte[] salt,
        long durationMs,
        int firstMs,
        int chunkMs,
        int segmentMs,
        int preRollPackets,
        long jobTtlSeconds
    ) {
        this.jobId = jobId;
        this.jobIdBytes = jobIdBytes;
        this.salt = salt;
        this.durationMs = durationMs;
        this.firstMs = firstMs;
        this.chunkMs = chunkMs;
        this.segmentMs = segmentMs;
        this.preRollPackets = preRollPackets;
        this.jobTtlSeconds = jobTtlSeconds;
        this.createdAt = Instant.now();
        this.lastAccessedAt = this.createdAt;
        this.expiresAt = this.createdAt.plusSeconds(jobTtlSeconds);
    }

    boolean isEncoding() {
        State current = state;
        return current == State.PREPARING || current == State.FIRST_READY;
    }

    synchronized boolean isAvailable(Instant now, boolean refresh) {
        if (!isEncoding() && !now.isBefore(expiresAt)) {
            return false;
        }
        if (refresh && state != State.FAILED) {
            lastAccessedAt = now;
            expiresAt = now.plusSeconds(jobTtlSeconds);
        }
        return true;
    }

    void markDownloaded() {
        this.downloaded = true;
    }

    long getBytesStored() {
        byte[] f = firstPacket;
        long sum = f == null ? 0L : f.length;
        for (byte[] seg : segments) {
            sum += seg.length;
        }
        return sum;
    }

    synchronized void clearPackets() {
        firstPacket = null;
        segments.clear();
        segmentFutures.values().forEach(future -> future.complete(null));
        segmentFutures.clear();
    }

    int getRemainingTtlSeconds() {
        long rem = Duration.between(Instant.now(), expiresAt).getSeconds();
        return (int) Math.max(0L, rem);
    }

    boolean awaitFirstReady(long timeoutMs) throws InterruptedException {
        try {
            firstReadyFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    boolean awaitDone(long timeoutMs) throws InterruptedException {
        try {
            doneFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    byte[] awaitSegment(int index, long timeoutMs) throws InterruptedException {
        if (index < 0) return null;
        byte[] packet = getSegment(index);
        if (packet != null) return packet;
        if (state == State.DONE || state == State.FAILED) {
            return null;
        }
        CompletableFuture<byte[]> fut = segmentFutures.computeIfAbsent(index, k -> new CompletableFuture<>());
        packet = getSegment(index);
        if (packet != null) return packet;
        if (state == State.DONE || state == State.FAILED) {
            return null;
        }
        try {
            return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    synchronized byte[] getSegment(int index) {
        return index < segments.size() ? segments.get(index) : null;
    }

    byte[] buildSecondPacket() {
        if (state != State.DONE) {
            return null;
        }
        int firstChunkTarget = firstMs / chunkMs;
        byte[][] encodedSegments = segments.toArray(byte[][]::new);
        if (encodedSegments.length == 0) {
            if (totalChunks > firstChunkTarget) {
                return null;
            }
            return PacketCodec.buildPacket(
                PacketCodec.TYPE_SECOND,
                jobIdBytes,
                salt,
                chunkMs,
                preRollPackets,
                firstChunkTarget,
                totalChunks,
                List.of()
            );
        }

        int totalSegChunks = 0;
        int totalPayloadBytes = 0;
        for (byte[] seg : encodedSegments) {
            int cCount = ByteBuffer.wrap(seg).getInt(PacketCodec.CHUNK_COUNT_OFFSET);
            totalSegChunks += cCount;
            totalPayloadBytes += seg.length - PacketCodec.HEADER_SIZE - (cCount * PacketCodec.CHUNK_ENTRY_SIZE);
        }

        int outLen = PacketCodec.HEADER_SIZE + (totalSegChunks * PacketCodec.CHUNK_ENTRY_SIZE) + totalPayloadBytes;
        ByteBuffer out = ByteBuffer.allocate(outLen).order(ByteOrder.BIG_ENDIAN);
        out.put(PacketCodec.MAGIC);
        out.put(PacketCodec.VERSION);
        out.put(PacketCodec.TYPE_SECOND);
        out.putShort((short) 0);
        out.put(jobIdBytes);
        out.put(salt);
        out.putShort((short) chunkMs);
        out.put((byte) preRollPackets);
        out.put((byte) 0);
        out.putInt(firstChunkTarget);
        out.putInt(totalSegChunks);
        out.putInt(totalChunks);

        // Copy chunk tables from each segment
        for (byte[] seg : encodedSegments) {
            int cCount = ByteBuffer.wrap(seg).getInt(PacketCodec.CHUNK_COUNT_OFFSET);
            out.put(seg, PacketCodec.HEADER_SIZE, cCount * PacketCodec.CHUNK_ENTRY_SIZE);
        }
        // Copy encrypted chunk payloads from each segment
        for (byte[] seg : encodedSegments) {
            int cCount = ByteBuffer.wrap(seg).getInt(PacketCodec.CHUNK_COUNT_OFFSET);
            int payloadStart = PacketCodec.HEADER_SIZE + (cCount * PacketCodec.CHUNK_ENTRY_SIZE);
            out.put(seg, payloadStart, seg.length - payloadStart);
        }

        return out.array();
    }

    void run(AudioPlayerManager manager, AudioTrack track, byte[] rawKey) {
        AudioPlayer player = manager.createPlayer();
        try {
            SecretKeySpec keySpec = new SecretKeySpec(rawKey, "AES");
            player.playTrack(track);

            int packetsPerChunk = chunkMs / 20;
            int firstChunkTarget = firstMs / chunkMs;
            int chunksPerSegment = Math.max(1, segmentMs / chunkMs);

            List<byte[]> currentPackets = new ArrayList<>(packetsPerChunk);
            Deque<byte[]> prevTail = new ArrayDeque<>(Math.max(1, preRollPackets));
            List<PacketCodec.EncryptedChunk> firstChunks = new ArrayList<>(firstChunkTarget);
            List<PacketCodec.EncryptedChunk> currentSegChunks = new ArrayList<>(chunksPerSegment);
            int chunkIndex = 0;

            while (true) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Job interrupted");
                }
                AudioFrame frame = awaitFrame(player);
                if (frame == null) {
                    break;
                }
                if (!StandardAudioDataFormats.DISCORD_OPUS.equals(frame.getFormat())) {
                    throw new IllegalStateException("Unsupported audio format: " + frame.getFormat());
                }

                currentPackets.add(frame.getData());
                if (currentPackets.size() == packetsPerChunk) {
                    chunkIndex = flushChunk(
                        keySpec, chunkIndex, firstChunkTarget, chunksPerSegment,
                        prevTail, currentPackets, firstChunks, currentSegChunks
                    );
                }
            }

            if (!currentPackets.isEmpty()) {
                chunkIndex = flushChunk(
                    keySpec, chunkIndex, firstChunkTarget, chunksPerSegment,
                    prevTail, currentPackets, firstChunks, currentSegChunks
                );
            }

            if (chunkIndex == 0) {
                throw new IllegalStateException("No Opus audio available");
            }

            if (firstPacket == null) {
                firstPacket = PacketCodec.buildPacket(
                    PacketCodec.TYPE_FIRST,
                    jobIdBytes,
                    salt,
                    chunkMs,
                    preRollPackets,
                    0,
                    chunkIndex,
                    firstChunks
                );
                firstChunks.clear();
            }

            if (!currentSegChunks.isEmpty()) {
                int segIndex = segments.size();
                int segFirstChunk = firstChunkTarget + segIndex * chunksPerSegment;
                byte[] segPacket = PacketCodec.buildPacket(
                    PacketCodec.TYPE_SECOND,
                    jobIdBytes,
                    salt,
                    chunkMs,
                    preRollPackets,
                    segFirstChunk,
                    chunkIndex,
                    currentSegChunks
                );
                segments.add(segPacket);
                currentSegChunks.clear();
                segmentFutures.computeIfAbsent(segIndex, k -> new CompletableFuture<>()).complete(segPacket);
            }

            this.totalChunks = chunkIndex;
            Arrays.fill(rawKey, (byte) 0);
            expiresAt = Instant.now().plusSeconds(jobTtlSeconds);
            state = State.DONE;
            for (var entry : segmentFutures.entrySet()) {
                if (entry.getKey() >= segments.size()) {
                    entry.getValue().complete(null);
                }
            }
            firstReadyFuture.complete(null);
            doneFuture.complete(null);
        } catch (Exception e) {
            errorMessage = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            expiresAt = Instant.now().plusSeconds(jobTtlSeconds);
            state = State.FAILED;
            for (var fut : segmentFutures.values()) {
                fut.completeExceptionally(e);
            }
            clearPackets();
            firstReadyFuture.completeExceptionally(e);
            doneFuture.completeExceptionally(e);
        } finally {
            Arrays.fill(rawKey, (byte) 0);
            player.destroy();
        }
    }

    private int flushChunk(
        SecretKeySpec keySpec,
        int chunkIndex,
        int firstChunkTarget,
        int chunksPerSegment,
        Deque<byte[]> prevTail,
        List<byte[]> currentPackets,
        List<PacketCodec.EncryptedChunk> firstChunks,
        List<PacketCodec.EncryptedChunk> currentSegChunks
    ) throws Exception {
        List<byte[]> preRoll = chunkIndex == 0 || preRollPackets == 0
            ? List.of()
            : new ArrayList<>(prevTail);

        PacketCodec.EncryptedChunk encrypted = PacketCodec.encryptChunk(
            keySpec, jobIdBytes, salt, chunkIndex, preRoll, currentPackets
        );

        if (preRollPackets > 0) {
            for (byte[] p : currentPackets) {
                if (prevTail.size() == preRollPackets) {
                    prevTail.removeFirst();
                }
                prevTail.addLast(p);
            }
        }
        currentPackets.clear();

        if (chunkIndex < firstChunkTarget) {
            firstChunks.add(encrypted);
        } else {
            currentSegChunks.add(encrypted);
            if (currentSegChunks.size() == chunksPerSegment) {
                int segIndex = segments.size();
                int segFirstChunk = firstChunkTarget + segIndex * chunksPerSegment;
                byte[] segPacket = PacketCodec.buildPacket(
                    PacketCodec.TYPE_SECOND,
                    jobIdBytes,
                    salt,
                    chunkMs,
                    preRollPackets,
                    segFirstChunk,
                    0,
                    currentSegChunks
                );
                segments.add(segPacket);
                currentSegChunks.clear();
                segmentFutures.computeIfAbsent(segIndex, k -> new CompletableFuture<>()).complete(segPacket);
            }
        }

        chunkIndex++;
        chunksDone = chunkIndex;

        if (chunkIndex == firstChunkTarget && firstPacket == null) {
            firstPacket = PacketCodec.buildPacket(
                PacketCodec.TYPE_FIRST,
                jobIdBytes,
                salt,
                chunkMs,
                preRollPackets,
                0,
                0,
                firstChunks
            );
            firstChunks.clear();
            state = State.FIRST_READY;
            firstReadyFuture.complete(null);
        }
        return chunkIndex;
    }

    private static AudioFrame awaitFrame(AudioPlayer player) throws InterruptedException {
        long deadline = System.nanoTime() + FRAME_TIMEOUT_NS;
        while (System.nanoTime() < deadline) {
            AudioFrame frame = null;
            try {
                frame = player.provide(20, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                // Continue polling until FRAME_TIMEOUT_NS or track finishes
            }
            if (frame != null) {
                return frame.isTerminator() ? null : frame;
            }
            if (player.getPlayingTrack() == null) {
                return null;
            }
        }
        throw new IllegalStateException("Timed out waiting for audio frame");
    }
}
