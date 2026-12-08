package xyz.oxalic.weblink.audio;

import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PrepareController {
    private static final long PREPARE_WAIT_MS = 20_000L;
    private static final long SECOND_WAIT_MS = 60_000L;

    private final WeblinkAuth auth;
    private final WeblinkConfig config;
    private final JobStore jobStore;

    public PrepareController(WeblinkAuth auth, WeblinkConfig config, JobStore jobStore) {
        this.auth = auth;
        this.config = config;
        this.jobStore = jobStore;
    }

    public static final class PrepareRequest {
        public String encodedTrack;
        public Integer firstMs;
        public Integer chunkMs;
    }

    static byte[] decodeKeyHeader(String keyHeader) {
        if (keyHeader == null || keyHeader.isBlank()) {
            return null;
        }
        try {
            byte[] key = Base64.getUrlDecoder().decode(keyHeader.trim());
            if (key.length != PacketCodec.KEY_BYTES) {
                Arrays.fill(key, (byte) 0);
                return null;
            }
            return key;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String validateTiming(int firstMs, int chunkMs) {
        if (chunkMs <= 0 || chunkMs > 65535 || chunkMs % 20 != 0) {
            return "chunkMs must be a positive multiple of 20 and <= 65535";
        }
        if (firstMs <= 0 || firstMs % chunkMs != 0) {
            return "firstMs must be a positive multiple of chunkMs";
        }
        return null;
    }

    @PostMapping("/v4/weblink/prepare")
    public ResponseEntity<Map<String, Object>> prepare(
        @RequestHeader(value = "Authorization", defaultValue = "") String authHeader,
        @RequestHeader(value = "X-Weblink-Key", defaultValue = "") String keyHeader,
        @RequestBody(required = false) PrepareRequest body
    ) throws InterruptedException {
        if (!auth.isAuthorized(authHeader)) {
            return error(HttpStatus.UNAUTHORIZED, "Invalid authorization");
        }
        if (body == null || body.encodedTrack == null || body.encodedTrack.isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "encodedTrack is required");
        }

        int chunkMs = body.chunkMs != null ? body.chunkMs : config.getChunkMs();
        int firstMs = body.firstMs != null ? body.firstMs : config.getFirstMs();
        String timingErr = validateTiming(firstMs, chunkMs);
        if (timingErr != null) {
            return error(HttpStatus.BAD_REQUEST, timingErr);
        }

        byte[] rawKey = decodeKeyHeader(keyHeader);
        if (rawKey == null) {
            return error(HttpStatus.BAD_REQUEST, "X-Weblink-Key must be 32 bytes encoded as base64url");
        }

        AudioTrack track = jobStore.decodeTrack(body.encodedTrack);
        if (track == null) {
            Arrays.fill(rawKey, (byte) 0);
            return error(HttpStatus.UNPROCESSABLE_ENTITY, "Unable to decode track");
        }
        if (track.getInfo().isStream) {
            Arrays.fill(rawKey, (byte) 0);
            return error(HttpStatus.UNPROCESSABLE_ENTITY, "Live streams are not supported");
        }
        if (track.getDuration() > config.getMaxTrackMs()) {
            Arrays.fill(rawKey, (byte) 0);
            return error(HttpStatus.UNPROCESSABLE_ENTITY, "Track exceeds maximum allowed length");
        }

        PrepareJob job = jobStore.startJob(track, rawKey, firstMs, chunkMs);
        if (job == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "2")
                .body(Map.of("error", "Encoding capacity reached", "code", "ENCODING_CAPACITY"));
        }

        if (!job.awaitFirstReady(PREPARE_WAIT_MS)) {
            return error(HttpStatus.GATEWAY_TIMEOUT, "Timed out waiting for FIRST packet");
        }
        if (job.state == PrepareJob.State.FAILED) {
            return error(HttpStatus.BAD_GATEWAY, job.errorMessage != null ? job.errorMessage : "Encoding failed");
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("jobId", job.jobId);
        res.put("state", job.state.name());
        res.put("durationMs", job.durationMs);
        res.put("chunkMs", job.chunkMs);
        res.put("firstMs", job.firstMs);
        res.put("segmentMs", job.segmentMs);
        res.put("preRollPackets", job.preRollPackets);
        res.put("firstUrl", "/v4/weblink/packets/" + job.jobId + "/first");
        res.put("secondUrl", "/v4/weblink/packets/" + job.jobId + "/second");
        res.put("segmentUrlTemplate", "/v4/weblink/packets/" + job.jobId + "/segments/{index}");
        res.put("expiresAt", job.expiresAt.toString());
        return ResponseEntity.ok(res);
    }

    @GetMapping("/v4/weblink/packets/{jobId}/first")
    public void getFirst(
        @PathVariable("jobId") String jobId,
        HttpServletRequest request,
        HttpServletResponse response
    ) throws IOException, InterruptedException {
        applyCors(request, response);
        PrepareJob job = jobStore.accessJob(jobId);
        if (job == null) {
            response.sendError(404, "Job not found");
            return;
        }
        if (job.firstPacket == null && job.state != PrepareJob.State.FAILED) {
            job.awaitFirstReady(PREPARE_WAIT_MS);
        }
        if (jobStore.accessJob(jobId) != job) {
            response.sendError(404, "Job not found");
            return;
        }
        if (job.state == PrepareJob.State.FAILED) {
            response.setHeader("X-Weblink-Job-Failed", "1");
            response.sendError(502, "Job failed");
            return;
        }
        byte[] packet = job.firstPacket;
        if (packet == null) {
            response.setHeader("Retry-After", "1");
            response.setStatus(202);
            return;
        }
        writePacketResponse(packet, job.getRemainingTtlSeconds(), request, response);
    }

    @GetMapping("/v4/weblink/packets/{jobId}/second")
    public void getSecond(
        @PathVariable("jobId") String jobId,
        HttpServletRequest request,
        HttpServletResponse response
    ) throws IOException, InterruptedException {
        applyCors(request, response);
        PrepareJob job = jobStore.accessJob(jobId);
        if (job == null) {
            response.sendError(404, "Job not found");
            return;
        }
        if (job.state != PrepareJob.State.DONE && job.state != PrepareJob.State.FAILED) {
            job.awaitDone(SECOND_WAIT_MS);
        }
        if (job.state == PrepareJob.State.FAILED) {
            response.setHeader("X-Weblink-Job-Failed", "1");
            response.sendError(502, "Job failed");
            return;
        }
        byte[] packet = job.buildSecondPacket();
        if (jobStore.accessJob(jobId) != job) {
            response.sendError(404, "Job not found");
            return;
        }
        if (packet == null) {
            response.setHeader("Retry-After", "2");
            response.setStatus(202);
            return;
        }
        job.markDownloaded();
        writePacketResponse(packet, job.getRemainingTtlSeconds(), request, response);
    }

    @GetMapping("/v4/weblink/packets/{jobId}/segments/{index}")
    public void getSegment(
        @PathVariable("jobId") String jobId,
        @PathVariable("index") int index,
        HttpServletRequest request,
        HttpServletResponse response
    ) throws IOException, InterruptedException {
        applyCors(request, response);
        PrepareJob job = jobStore.accessJob(jobId);
        if (job == null) {
            response.sendError(404, "Job not found");
            return;
        }
        if (index < 0) {
            response.sendError(400, "Segment index must be nonnegative");
            return;
        }
        byte[] packet = job.awaitSegment(index, PREPARE_WAIT_MS);
        PrepareJob.State state = job.state;
        if (packet == null && state == PrepareJob.State.DONE) {
            packet = job.getSegment(index);
        }
        if (jobStore.accessJob(jobId) != job) {
            response.sendError(404, "Job not found");
            return;
        }
        if (state == PrepareJob.State.FAILED) {
            response.setHeader("X-Weblink-Job-Failed", "1");
            response.sendError(502, "Job failed");
            return;
        }
        if (state == PrepareJob.State.DONE) {
            response.setHeader("X-Weblink-Total-Chunks", String.valueOf(job.totalChunks));
        }
        if (packet == null) {
            if (state == PrepareJob.State.DONE) {
                response.setStatus(204);
                return;
            }
            response.setHeader("Retry-After", "1");
            response.setStatus(202);
            return;
        }
        if (state == PrepareJob.State.DONE && index == job.segments.size() - 1) {
            job.markDownloaded();
        }
        writePacketResponse(packet, job.getRemainingTtlSeconds(), request, response);
    }

    @GetMapping("/v4/weblink/jobs/{jobId}")
    public ResponseEntity<Map<String, Object>> getJobStatus(
        @RequestHeader(value = "Authorization", defaultValue = "") String authHeader,
        @PathVariable("jobId") String jobId
    ) {
        if (!auth.isAuthorized(authHeader)) {
            return error(HttpStatus.UNAUTHORIZED, "Invalid authorization");
        }
        PrepareJob job = jobStore.getJob(jobId);
        if (job == null) {
            return error(HttpStatus.NOT_FOUND, "Job not found");
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("jobId", job.jobId);
        res.put("state", job.state.name());
        res.put("chunksDone", job.chunksDone);
        res.put("bytesStored", job.getBytesStored());
        res.put("pushState", job.pushState);
        res.put("expiresAt", job.expiresAt.toString());
        if (job.errorMessage != null) {
            res.put("error", job.errorMessage);
        }
        return ResponseEntity.ok(res);
    }

    @DeleteMapping("/v4/weblink/jobs/{jobId}")
    public ResponseEntity<Void> deleteJob(
        @RequestHeader(value = "Authorization", defaultValue = "") String authHeader,
        @PathVariable("jobId") String jobId
    ) {
        if (!auth.isAuthorized(authHeader)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (!jobStore.deleteJob(jobId)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.noContent().build();
    }

    private void applyCors(HttpServletRequest request, HttpServletResponse response) {
        String origin = request.getHeader("Origin");
        if (origin != null && config.getAllowedOrigins().contains(origin)) {
            response.setHeader("Access-Control-Allow-Origin", origin);
            response.setHeader("Access-Control-Expose-Headers", "X-Weblink-Total-Chunks, X-Weblink-Job-Failed, Retry-After");
            response.setHeader("Vary", "Origin");
        }
    }

    private static void writePacketResponse(
        byte[] packet,
        int maxAgeSeconds,
        HttpServletRequest request,
        HttpServletResponse response
    ) throws IOException {
        response.setContentType("application/vnd.weblink.packet");
        response.setHeader("Cache-Control", "private, max-age=" + maxAgeSeconds);
        response.setHeader("Accept-Ranges", "bytes");

        String rangeHeader = request.getHeader("Range");
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            long[] range = parseRange(rangeHeader.substring(6).trim(), packet.length);
            if (range == null) {
                response.setHeader("Content-Range", "bytes */" + packet.length);
                response.sendError(416, "Range Not Satisfiable");
                return;
            }
            int start = (int) range[0];
            int end = (int) range[1];
            int len = end - start + 1;
            response.setStatus(206);
            response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + packet.length);
            response.setContentLength(len);
            response.getOutputStream().write(packet, start, len);
            return;
        }

        response.setContentLength(packet.length);
        response.getOutputStream().write(packet);
    }

    private static long[] parseRange(String spec, int total) {
        if (total == 0 || spec.contains(",")) {
            return null;
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String left = spec.substring(0, dash).trim();
        String right = spec.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (left.isEmpty()) {
                long suffix = Long.parseLong(right);
                if (suffix <= 0) return null;
                start = Math.max(0L, total - suffix);
                end = total - 1L;
            } else {
                start = Long.parseLong(left);
                end = right.isEmpty() ? total - 1L : Math.min(total - 1L, Long.parseLong(right));
            }
            if (start < 0 || start > end || end >= total) {
                return null;
            }
            return new long[] { start, end };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }
}
