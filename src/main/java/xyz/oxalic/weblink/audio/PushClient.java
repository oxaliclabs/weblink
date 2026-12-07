package xyz.oxalic.weblink.audio;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public final class PushClient {
    private static final int MAX_RETRIES = 2;
    private final WeblinkConfig config;
    private final HttpClient httpClient;

    public PushClient(WeblinkConfig config) {
        this.config = config;
        this.httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    }

    String validateTargetUrl(String rawUrl) {
        if (config.getPushAllowlist().isEmpty()) {
            return "Push mode is disabled";
        }
        if (rawUrl == null || rawUrl.isBlank()) {
            return "url is required";
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException e) {
            return "Invalid URL";
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return "Push URL must use HTTPS";
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return "Push URL must have a valid host";
        }
        boolean allowlisted = config.getPushAllowlist().stream()
            .anyMatch(allowed -> allowed.equalsIgnoreCase(host));
        if (!allowlisted) {
            return "Host is not in push-allowlist";
        }
        try {
            validateResolvedAddresses(host);
        } catch (SecurityException | UnknownHostException e) {
            return e.getMessage();
        }
        return null;
    }

    void validateResolvedAddresses(String host) throws UnknownHostException {
        InetAddress[] addresses = InetAddress.getAllByName(host);
        if (addresses.length == 0) {
            throw new UnknownHostException("Unable to resolve host");
        }
        for (InetAddress addr : addresses) {
            if (isDisallowedAddress(addr)) {
                throw new SecurityException("Resolved address is not permitted: " + addr.getHostAddress());
            }
        }
    }

    static boolean isDisallowedAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress()
            || addr.isLoopbackAddress()
            || addr.isLinkLocalAddress()
            || addr.isSiteLocalAddress()
            || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xff;
            int b1 = bytes[1] & 0xff;
            // 0.0.0.0/8
            if (b0 == 0) return true;
            // 100.64.0.0/10 (CGNAT)
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
            // 169.254.0.0/16 (link-local / cloud metadata)
            if (b0 == 169 && b1 == 254) return true;
        } else if (bytes.length == 16) {
            int b0 = bytes[0] & 0xff;
            // fc00::/7 unique local address
            if ((b0 & 0xfe) == 0xfc) return true;
        }
        return false;
    }

    void deliverJob(PrepareJob job, String targetUrl) {
        job.pushState = "PENDING";
        try {
            job.firstReadyFuture.get();
            if (job.state == PrepareJob.State.FAILED || job.firstPacket == null) {
                job.pushState = "FAILED: job encoding failed";
                return;
            }
            postWithRetry(targetUrl, job.jobId, "first", job.firstPacket);
            job.pushState = "FIRST_SENT";

            job.doneFuture.get();
            if (job.state == PrepareJob.State.FAILED || job.secondPacket == null) {
                job.pushState = "FAILED: job encoding failed";
                return;
            }
            postWithRetry(targetUrl, job.jobId, "second", job.secondPacket);
            job.pushState = "SENT";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            job.pushState = "FAILED: interrupted";
        } catch (Exception e) {
            job.pushState = "FAILED: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private void postWithRetry(String targetUrl, String jobId, String packetType, byte[] body)
        throws IOException, InterruptedException {
        URI uri = URI.create(targetUrl);
        IOException lastError = null;

        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            validateResolvedAddresses(uri.getHost());

            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/vnd.weblink.packet")
                .header("X-Weblink-Packet", packetType)
                .header("X-Weblink-Job", jobId)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));

            String secret = config.getPushSecret();
            if (secret != null && !secret.isEmpty()) {
                builder.header("X-Weblink-Signature", hmacSha256Hex(secret, body));
            }

            try {
                HttpResponse<Void> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.discarding());
                int code = resp.statusCode();
                if (code >= 200 && code < 300) {
                    return;
                }
                if (code >= 300 && code < 400) {
                    throw new IOException("Redirects are not allowed (HTTP " + code + ")");
                }
                if (code < 500) {
                    throw new IOException("Push rejected with HTTP " + code);
                }
                lastError = new IOException("Push failed with HTTP " + code);
            } catch (IOException e) {
                lastError = e;
            }

            if (attempt < MAX_RETRIES) {
                Thread.sleep(500L * (attempt + 1));
            }
        }
        throw lastError != null ? lastError : new IOException("Push failed");
    }

    static String hmacSha256Hex(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal(body);
            return HexFormat.of().formatHex(sig);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}
