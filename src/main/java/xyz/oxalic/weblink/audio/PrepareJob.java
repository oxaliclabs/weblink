package xyz.oxalic.weblink.audio;

import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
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
    final int preRollPackets;
    final long jobTtlSeconds;
    final Instant createdAt;

    volatile Instant expiresAt;
    volatile State state = State.PREPARING;
    volatile String errorMessage;
    volatile int chunksDone;
    volatile byte[] firstPacket;
    volatile byte[] secondPacket;
    volatile String pushState = "NONE";

    final CompletableFuture<Void> firstReadyFuture = new CompletableFuture<>();
    final CompletableFuture<Void> doneFuture = new CompletableFuture<>();

    PrepareJob(
        String jobId,
        byte[] jobIdBytes,
        byte[] salt,
        long durationMs,
        int firstMs,
        int chunkMs,
        int preRollPackets,
        long jobTtlSeconds
    ) {
        this.jobId = jobId;
        this.jobIdBytes = jobIdBytes;
        this.salt = salt;
        this.durationMs = durationMs;
        this.firstMs = firstMs;
        this.chunkMs = chunkMs;
        this.preRollPackets = preRollPackets;
        this.jobTtlSeconds = jobTtlSeconds;
        this.createdAt = Instant.now();
        this.expiresAt = this.createdAt.plusSeconds(jobTtlSeconds);
    }

    long getBytesStored() {
        byte[] f = firstPacket;
        byte[] s = secondPacket;
        return (f == null ? 0L : f.length) + (s == null ? 0L : s.length);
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

    void run(AudioPlayerManager manager, AudioTrack track, byte[] rawKey) {
        AudioPlayer player = manager.createPlayer();
        try {
            SecretKeySpec keySpec = new SecretKeySpec(rawKey, "AES");
            player.playTrack(track);

            int packetsPerChunk = chunkMs / 20;
            int firstChunkTarget = firstMs / chunkMs;

            List<byte[]> currentPackets = new ArrayList<>(packetsPerChunk);
            Deque<byte[]> prevTail = new ArrayDeque<>(Math.max(1, preRollPackets));
            List<PacketCodec.EncryptedChunk> firstChunks = new ArrayList<>(firstChunkTarget);
            List<PacketCodec.EncryptedChunk> secondChunks = new ArrayList<>();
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
                        keySpec, chunkIndex, firstChunkTarget,
                        prevTail, currentPackets, firstChunks, secondChunks
                    );
                }
            }

            if (!currentPackets.isEmpty()) {
                chunkIndex = flushChunk(
                    keySpec, chunkIndex, firstChunkTarget,
                    prevTail, currentPackets, firstChunks, secondChunks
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

            secondPacket = PacketCodec.buildPacket(
                PacketCodec.TYPE_SECOND,
                jobIdBytes,
                salt,
                chunkMs,
                preRollPackets,
                firstChunkTarget,
                chunkIndex,
                secondChunks
            );
            secondChunks.clear();

            Arrays.fill(rawKey, (byte) 0);
            expiresAt = Instant.now().plusSeconds(jobTtlSeconds);
            state = State.DONE;
            firstReadyFuture.complete(null);
            doneFuture.complete(null);
        } catch (Exception e) {
            state = State.FAILED;
            errorMessage = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            firstPacket = null;
            secondPacket = null;
            expiresAt = Instant.now().plusSeconds(jobTtlSeconds);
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
        Deque<byte[]> prevTail,
        List<byte[]> currentPackets,
        List<PacketCodec.EncryptedChunk> firstChunks,
        List<PacketCodec.EncryptedChunk> secondChunks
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
            secondChunks.add(encrypted);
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
