package xyz.oxalic.weblink.audio;

import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.io.MessageInput;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class WebAudioController {
    private static final long MAX_TRACK_MS = Duration.ofMinutes(15).toMillis();
    private static final long FRAME_TIMEOUT_NS = Duration.ofSeconds(12).toNanos();
    private static final long PACKET_INTERVAL_NS = Duration.ofMillis(20).toNanos();
    private final Semaphore streams = new Semaphore(4);
    private final AudioPlayerManager manager;
    private final byte[] authorization;

    public WebAudioController(AudioPlayerManager manager, @Value("${lavalink.server.password}") String password) {
        this.manager = manager;
        this.authorization = password.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/v4/weblink/audio")
    public void stream(
        @RequestHeader(value = "Authorization", defaultValue = "") String key,
        @RequestParam("encodedTrack") String encoded,
        HttpServletRequest request,
        HttpServletResponse response
    ) throws IOException {
        if (authorization.length == 0 || !MessageDigest.isEqual(authorization, key.getBytes(StandardCharsets.UTF_8))) {
            response.sendError(401, "Invalid authorization");
            return;
        }
        if ("HEAD".equals(request.getMethod())) {
            response.setContentType("audio/ogg");
            return;
        }
        if (encoded.isEmpty() || encoded.length() > 8192) {
            response.sendError(400, "Invalid encoded track");
            return;
        }
        if (!streams.tryAcquire()) {
            response.sendError(503, "Audio stream capacity reached");
            return;
        }

        try {
            AudioTrack track = decodeTrack(encoded);
            if (track == null || track.getSourceManager() == null
                || !"jiosaavn".equalsIgnoreCase(track.getSourceManager().getSourceName())
                || track.getInfo().isStream || track.getDuration() <= 0 || track.getDuration() > MAX_TRACK_MS) {
                response.sendError(422, "Expected a finite JioSaavn track");
                return;
            }

            AudioPlayer player = manager.createPlayer();
            try {
                player.playTrack(track);
                writeStream(player, response);
            } finally {
                player.destroy();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            streams.release();
        }
    }

    private AudioTrack decodeTrack(String encoded) {
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            var decoded = manager.decodeTrack(new MessageInput(new ByteArrayInputStream(bytes)));
            return decoded == null ? null : decoded.decodedTrack;
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    private static void writeStream(AudioPlayer player, HttpServletResponse response)
        throws IOException, InterruptedException {
        AudioFrame frame = awaitFrame(player);
        if (frame == null || !StandardAudioDataFormats.DISCORD_OPUS.equals(frame.getFormat())) {
            response.sendError(502, "No Opus audio available");
            return;
        }

        response.setContentType("audio/ogg");
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Accept-Ranges", "none");
        response.setHeader("X-Accel-Buffering", "no");
        OggOpusOutput stream = new OggOpusOutput(response.getOutputStream());

        long nextPacket = System.nanoTime();
        long stopAt = nextPacket + Duration.ofMillis(MAX_TRACK_MS).toNanos();
        do {
            stream.writePacket(frame.getData());
            nextPacket = Math.max(nextPacket + PACKET_INTERVAL_NS, System.nanoTime());
            long wait = nextPacket - System.nanoTime();
            if (wait > 0) Thread.sleep(Duration.ofNanos(wait));
            frame = awaitFrame(player);
        } while (frame != null && System.nanoTime() < stopAt);
        stream.finish();
    }

    private static AudioFrame awaitFrame(AudioPlayer player) throws InterruptedException {
        long deadline = System.nanoTime() + FRAME_TIMEOUT_NS;
        do {
            AudioFrame frame = player.provide();
            if (frame != null) return frame.isTerminator() ? null : frame;
            if (player.getPlayingTrack() == null) return null;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        return null;
    }
}
