package xyz.oxalic.weblink.audio;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class WeblinkConfig {
    private final int firstMs;
    private final int chunkMs;
    private final int segmentMs;
    private final int preRollPackets;
    private final long maxTrackMs;
    private final long jobTtlSeconds;
    private final long maxStoredBytes;
    private final int maxJobs;
    private final List<String> allowedOrigins;
    private final List<String> pushAllowlist;
    private final String pushSecret;
    private final String resamplingQuality;
    private final int opusEncodingQuality;

    public WeblinkConfig(
        @Value("${plugins.weblink.first-ms:5000}") int firstMs,
        @Value("${plugins.weblink.chunk-ms:1000}") int chunkMs,
        @Value("${plugins.weblink.segment-ms:15000}") int segmentMs,
        @Value("${plugins.weblink.pre-roll-packets:3}") int preRollPackets,
        @Value("${plugins.weblink.max-track-ms:3600000}") long maxTrackMs,
        @Value("${plugins.weblink.job-ttl-seconds:600}") long jobTtlSeconds,
        @Value("${plugins.weblink.max-stored-mb:256}") long maxStoredMb,
        @Value("${plugins.weblink.max-jobs:0}") int maxJobs,
        @Value("${plugins.weblink.allowed-origins:}") String allowedOrigins,
        @Value("${plugins.weblink.push-allowlist:}") String pushAllowlist,
        @Value("${plugins.weblink.push-secret:}") String pushSecret,
        @Value("${plugins.weblink.resampling-quality:}") String resamplingQuality,
        @Value("${plugins.weblink.opus-encoding-quality:-1}") int opusEncodingQuality
    ) {
        this.firstMs = firstMs;
        this.chunkMs = chunkMs;
        this.segmentMs = segmentMs;
        this.preRollPackets = preRollPackets;
        this.maxTrackMs = maxTrackMs;
        this.jobTtlSeconds = Math.max(1, jobTtlSeconds);
        this.maxStoredBytes = Math.max(1L, maxStoredMb) * 1024L * 1024L;
        this.maxJobs = maxJobs == 0
            ? Math.clamp(Runtime.getRuntime().availableProcessors() - 1, 1, 16)
            : Math.max(1, maxJobs);
        this.allowedOrigins = parseCsv(allowedOrigins);
        this.pushAllowlist = parseCsv(pushAllowlist);
        this.pushSecret = pushSecret == null ? "" : pushSecret;
        this.resamplingQuality = resamplingQuality == null ? "" : resamplingQuality.trim();
        this.opusEncodingQuality = opusEncodingQuality;
    }

    private static List<String> parseCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptyList();
        }
        return Arrays.stream(raw.split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .toList();
    }

    public int getFirstMs() {
        return firstMs;
    }

    public int getChunkMs() {
        return chunkMs;
    }

    public int getSegmentMs() {
        return segmentMs;
    }

    public int getPreRollPackets() {
        return preRollPackets;
    }

    public long getMaxTrackMs() {
        return maxTrackMs;
    }

    public long getJobTtlSeconds() {
        return jobTtlSeconds;
    }

    public long getMaxStoredBytes() {
        return maxStoredBytes;
    }

    public int getMaxJobs() {
        return maxJobs;
    }

    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public List<String> getPushAllowlist() {
        return pushAllowlist;
    }

    public String getPushSecret() {
        return pushSecret;
    }

    public String getResamplingQuality() {
        return resamplingQuality;
    }

    public int getOpusEncodingQuality() {
        return opusEncodingQuality;
    }
}
