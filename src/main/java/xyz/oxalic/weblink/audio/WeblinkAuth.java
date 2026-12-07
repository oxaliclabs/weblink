package xyz.oxalic.weblink.audio;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class WeblinkAuth {
    private final byte[] authorization;

    public WeblinkAuth(@Value("${lavalink.server.password:}") String password) {
        this.authorization = password == null ? new byte[0] : password.getBytes(StandardCharsets.UTF_8);
    }

    public boolean isAuthorized(String headerValue) {
        if (authorization.length == 0 || headerValue == null || headerValue.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(authorization, headerValue.getBytes(StandardCharsets.UTF_8));
    }
}
