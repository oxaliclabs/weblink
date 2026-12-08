package xyz.oxalic.weblink.audio;

import com.sedmelluq.discord.lavaplayer.player.AudioConfiguration;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.io.MessageInput;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
public final class JobStore {
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    private final AudioPlayerManager manager;
    private final WeblinkConfig config;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, PrepareJob> jobs = new ConcurrentHashMap<>();
    private final Semaphore encodingSlots;
    private final ExecutorService encoderExecutor;
    private final ScheduledExecutorService cleanerExecutor;

    public JobStore(AudioPlayerManager manager, WeblinkConfig config) {
        this.manager = manager;
        this.config = config;
        if (!config.getResamplingQuality().isEmpty()) {
            try {
                manager.getConfiguration().setResamplingQuality(
                    AudioConfiguration.ResamplingQuality.valueOf(config.getResamplingQuality().toUpperCase())
                );
            } catch (IllegalArgumentException ignored) {
                System.err.println("[Weblink] Ignoring invalid plugins.weblink.resampling-quality: "
                    + config.getResamplingQuality());
            }
        }
        int opusQuality = config.getOpusEncodingQuality();
        if (opusQuality >= 0 && opusQuality <= 10) {
            manager.getConfiguration().setOpusEncodingQuality(opusQuality);
        } else if (opusQuality != -1) {
            System.err.println("[Weblink] Ignoring out-of-range plugins.weblink.opus-encoding-quality (expected 0..10): "
                + opusQuality);
        }
        this.encodingSlots = new Semaphore(config.getMaxJobs());
        this.encoderExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "weblink-encoder");
            t.setDaemon(true);
            return t;
        });
        this.cleanerExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "weblink-cleaner");
            t.setDaemon(true);
            return t;
        });
        this.cleanerExecutor.scheduleAtFixedRate(this::cleanup, 30, 30, TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        cleanerExecutor.shutdownNow();
        encoderExecutor.shutdownNow();
    }

    AudioTrack decodeTrack(String encoded) {
        if (encoded == null || encoded.isEmpty() || encoded.length() > 8192) {
            return null;
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            var decoded = manager.decodeTrack(new MessageInput(new ByteArrayInputStream(bytes)));
            return decoded == null ? null : decoded.decodedTrack;
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    PrepareJob startJob(AudioTrack track, byte[] rawKey, int firstMs, int chunkMs) {
        if (!encodingSlots.tryAcquire()) {
            Arrays.fill(rawKey, (byte) 0);
            return null;
        }

        byte[] jobIdBytes = new byte[PacketCodec.JOB_ID_BYTES];
        byte[] salt = new byte[PacketCodec.SALT_BYTES];
        random.nextBytes(jobIdBytes);
        random.nextBytes(salt);
        String jobId = B64_URL.encodeToString(jobIdBytes);

        PrepareJob job = new PrepareJob(
            jobId,
            jobIdBytes,
            salt,
            track.getDuration(),
            firstMs,
            chunkMs,
            config.getSegmentMs(),
            config.getPreRollPackets(),
            config.getJobTtlSeconds()
        );
        jobs.put(jobId, job);

        encoderExecutor.execute(() -> {
            try {
                job.run(manager, track, rawKey);
            } finally {
                encodingSlots.release();
                enforceMemoryCap();
            }
        });
        return job;
    }

    PrepareJob getJob(String jobId) {
        PrepareJob job = jobs.get(jobId);
        if (job != null && Instant.now().isAfter(job.expiresAt)) {
            jobs.remove(jobId, job);
            return null;
        }
        return job;
    }

    boolean deleteJob(String jobId) {
        PrepareJob removed = jobs.remove(jobId);
        if (removed != null) {
            removed.clearPackets();
            return true;
        }
        return false;
    }

    void runAsync(Runnable task) {
        encoderExecutor.execute(task);
    }

    private void cleanup() {
        Instant now = Instant.now();
        for (var entry : jobs.entrySet()) {
            if (now.isAfter(entry.getValue().expiresAt)) {
                jobs.remove(entry.getKey(), entry.getValue());
            }
        }
        enforceMemoryCap();
    }

    private void enforceMemoryCap() {
        long maxBytes = config.getMaxStoredBytes();
        long total = 0;
        for (PrepareJob job : jobs.values()) {
            total += job.getBytesStored();
        }
        if (total <= maxBytes) {
            return;
        }

        Instant activeCutoff = Instant.now().minusSeconds(30);
        List<PrepareJob> sorted = new ArrayList<>(jobs.values());
        // Evict already-downloaded or idle jobs first, protecting active/recently-accessed jobs
        sorted.sort(
            Comparator.comparing((PrepareJob j) -> !j.downloaded)
                .thenComparing(j -> j.state != PrepareJob.State.DONE && j.state != PrepareJob.State.FAILED)
                .thenComparing(j -> j.lastAccessedAt.isAfter(activeCutoff))
                .thenComparing(j -> j.lastAccessedAt)
        );
        for (PrepareJob job : sorted) {
            if (total <= maxBytes) {
                break;
            }
            long bytes = job.getBytesStored();
            if (bytes > 0 && jobs.remove(job.jobId, job)) {
                job.clearPackets();
                total -= bytes;
            }
        }
    }
}
