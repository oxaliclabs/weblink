package xyz.oxalic.weblink.audio;

import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import java.util.Arrays;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PushController {
    private final WeblinkAuth auth;
    private final WeblinkConfig config;
    private final JobStore jobStore;
    private final PushClient pushClient;

    public PushController(WeblinkAuth auth, WeblinkConfig config, JobStore jobStore, PushClient pushClient) {
        this.auth = auth;
        this.config = config;
        this.jobStore = jobStore;
        this.pushClient = pushClient;
    }

    public static final class PushRequest {
        public String encodedTrack;
        public Integer firstMs;
        public Integer chunkMs;
        public String url;
    }

    @PostMapping("/v4/weblink/push")
    public ResponseEntity<Map<String, Object>> push(
        @RequestHeader(value = "Authorization", defaultValue = "") String authHeader,
        @RequestHeader(value = "X-Weblink-Key", defaultValue = "") String keyHeader,
        @RequestBody(required = false) PushRequest body
    ) {
        if (!auth.isAuthorized(authHeader)) {
            return PrepareController.error(HttpStatus.UNAUTHORIZED, "Invalid authorization");
        }
        if (config.getPushAllowlist().isEmpty()) {
            return PrepareController.error(HttpStatus.FORBIDDEN, "Push mode is disabled");
        }
        if (body == null || body.encodedTrack == null || body.encodedTrack.isBlank()) {
            return PrepareController.error(HttpStatus.BAD_REQUEST, "encodedTrack is required");
        }

        String urlError = pushClient.validateTargetUrl(body.url);
        if (urlError != null) {
            HttpStatus status = urlError.contains("disabled") || urlError.contains("allowlist")
                ? HttpStatus.FORBIDDEN
                : HttpStatus.BAD_REQUEST;
            return PrepareController.error(status, urlError);
        }

        int chunkMs = body.chunkMs != null ? body.chunkMs : config.getChunkMs();
        int firstMs = body.firstMs != null ? body.firstMs : config.getFirstMs();
        String timingErr = PrepareController.validateTiming(firstMs, chunkMs);
        if (timingErr != null) {
            return PrepareController.error(HttpStatus.BAD_REQUEST, timingErr);
        }

        byte[] rawKey = PrepareController.decodeKeyHeader(keyHeader);
        if (rawKey == null) {
            return PrepareController.error(HttpStatus.BAD_REQUEST, "X-Weblink-Key must be 32 bytes encoded as base64url");
        }

        AudioTrack track = jobStore.decodeTrack(body.encodedTrack);
        if (track == null) {
            Arrays.fill(rawKey, (byte) 0);
            return PrepareController.error(HttpStatus.UNPROCESSABLE_ENTITY, "Unable to decode track");
        }
        if (track.getInfo().isStream) {
            Arrays.fill(rawKey, (byte) 0);
            return PrepareController.error(HttpStatus.UNPROCESSABLE_ENTITY, "Live streams are not supported");
        }
        if (track.getDuration() > config.getMaxTrackMs()) {
            Arrays.fill(rawKey, (byte) 0);
            return PrepareController.error(HttpStatus.UNPROCESSABLE_ENTITY, "Track exceeds maximum allowed length");
        }

        PrepareJob job = jobStore.startJob(track, rawKey, firstMs, chunkMs);
        if (job == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "2")
                .body(Map.of("error", "Encoding capacity reached"));
        }

        String targetUrl = body.url.trim();
        jobStore.runAsync(() -> pushClient.deliverJob(job, targetUrl));
        return ResponseEntity.accepted().body(Map.of("jobId", job.jobId));
    }
}
