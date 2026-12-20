package com.personal.finance.security;

import com.personal.finance.common.Hashing;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** Dashboard sessions kept in memory. A restart signs everyone out, which is acceptable for a small personal service. */
@Component
public class AdminSessions {

    public static final Duration TTL = Duration.ofHours(12);

    /** Who a live session belongs to. */
    public record Who(long userId, String username, boolean owner) {
    }

    private record Session(Who who, Instant expiresAt) {
    }

    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

    public AdminSessions(Clock clock) {
        this.clock = clock;
    }

    /** Returns the new token; only its hash is stored. */
    public String create(long userId, String username, boolean owner) {
        sessions.values().removeIf(s -> s.expiresAt().isBefore(clock.instant()));
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(Hashing.sha256Hex(token), new Session(new Who(userId, username, owner), clock.instant().plus(TTL)));
        return token;
    }

    /** Who a live session belongs to, or null. */
    public Who whoFor(String token) {
        if (token == null || token.isBlank() || token.length() > 128) {
            return null;
        }
        Session s = sessions.get(Hashing.sha256Hex(token));
        return s != null && s.expiresAt().isAfter(clock.instant()) ? s.who() : null;
    }

    public void revoke(String token) {
        if (token != null) {
            sessions.remove(Hashing.sha256Hex(token));
        }
    }

    /** Signs a person out everywhere, for example when they are disabled. */
    public void revokeAllOf(long userId) {
        sessions.values().removeIf(s -> s.who().userId() == userId);
    }
}
