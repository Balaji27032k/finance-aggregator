package com.personal.finance.oauth;

import com.personal.finance.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Signed, self-contained tokens for the OAuth flow: client registrations, authorization codes, access tokens and
 * refresh tokens. Nothing is stored, so a restart does not sign anyone out. The signing key is derived from
 * MCP_ACCESS_TOKEN: changing that token invalidates every OAuth grant at once.
 */
@Component
public class OAuthTokens {

    public static final String PREFIX = "fa1.";
    public static final String CLIENT = "client";
    public static final String CODE = "code";
    public static final String ACCESS = "at";
    public static final String REFRESH = "rt";

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;
    private final Clock clock;
    private final JsonMapper mapper;

    public OAuthTokens(AppProperties properties, Clock clock, JsonMapper mapper) {
        this.clock = clock;
        this.mapper = mapper;
        AppProperties.Mcp mcp = properties.mcp();
        this.key = mcp != null && mcp.enabled() ? derive(mcp.accessToken()) : null;
    }

    public boolean enabled() {
        return key != null;
    }

    private static SecretKeySpec derive(String secret) {
        byte[] derived = hmac(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"),
                "finance-aggregator oauth signing v1".getBytes(StandardCharsets.UTF_8));
        return new SecretKeySpec(derived, "HmacSHA256");
    }

    private static byte[] hmac(SecretKeySpec key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(data);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is required", e);
        }
    }

    /** Creates a token of the given type; [claims] hold strings, booleans and lists of strings. */
    public String issue(String type, Duration ttl, Map<String, Object> claims) {
        long now = clock.instant().getEpochSecond();
        ObjectNode payload = mapper.createObjectNode();
        payload.put("typ", type);
        payload.put("iat", now);
        payload.put("exp", now + ttl.toSeconds());
        payload.put("jti", randomId());
        claims.forEach((k, v) -> payload.set(k, mapper.valueToTree(v)));
        String body = B64.encodeToString(mapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
        return PREFIX + body + "." + B64.encodeToString(hmac(key, body.getBytes(StandardCharsets.UTF_8)));
    }

    /** The claims when the token is genuine, of the expected type and not expired; otherwise null. */
    public JsonNode verify(String token, String type) {
        if (key == null || token == null || !token.startsWith(PREFIX) || token.length() > 4096) {
            return null;
        }
        String[] parts = token.substring(PREFIX.length()).split("\\.", -1);
        if (parts.length != 2) {
            return null;
        }
        try {
            byte[] expected = hmac(key, parts[0].getBytes(StandardCharsets.UTF_8));
            if (!MessageDigest.isEqual(expected, Base64.getUrlDecoder().decode(parts[1]))) {
                return null;
            }
            JsonNode claims = mapper.readTree(new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8));
            if (!type.equals(text(claims, "typ")) || !claims.path("exp").isIntegralNumber()
                    || claims.path("exp").asLong() <= clock.instant().getEpochSecond()) {
                return null;
            }
            return claims;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static String text(JsonNode claims, String name) {
        JsonNode n = claims.get(name);
        return n != null && n.isString() ? n.asString() : null;
    }

    public static String randomId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return B64.encodeToString(bytes);
    }

    /** A short stable fingerprint, so a code or token can be tied to its client without embedding the whole client id. */
    public static String fingerprint(String value) {
        try {
            return B64.encodeToString(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))).substring(0, 22);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }
}
