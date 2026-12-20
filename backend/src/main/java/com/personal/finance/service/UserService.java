package com.personal.finance.service;

import com.personal.finance.common.Hashing;
import com.personal.finance.config.AppProperties;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The people who use the service. The owner is user 1 and takes the dashboard login and pairing code from the server
 * settings; everyone else is created by the owner and gets a pairing code and a first password, shown once.
 */
@Service
public class UserService {

    public static final long OWNER_ID = 1;
    public static final int MIN_PASSWORD_LENGTH = 10;

    private static final Logger log = LoggerFactory.getLogger(UserService.class);
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final String PASSWORD_ALPHABET = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    public record User(long id, String username, String displayName, boolean owner, boolean hasPassword, boolean disabled) {
    }

    /** What the owner is shown once after creating or resetting someone; it is never stored in this form. */
    public record Credentials(User user, String pairingCode, String temporaryPassword) {
    }

    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash;

    public UserService(JdbcTemplate jdbc, PasswordEncoder encoder, Clock clock) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.clock = clock;
        this.dummyHash = encoder.encode("not-a-real-password");
    }

    /** Keeps user 1 in step with the server settings (dashboard user name, password hash and pairing code). */
    @Transactional
    public void syncOwner(AppProperties properties) {
        AppProperties.Admin admin = properties.admin();
        if (admin != null && admin.configured()) {
            Integer clash = jdbc.queryForObject("SELECT COUNT(*) FROM app_users WHERE LOWER(username) = ? AND id <> ?", Integer.class,
                    admin.username().toLowerCase(Locale.ROOT), OWNER_ID);
            if (clash != null && clash > 0) {
                log.error("The configured dashboard user name is already used by another person; the owner keeps the old one");
            } else {
                jdbc.update("UPDATE app_users SET username = ?, password_hash = ? WHERE id = ?", admin.username(), admin.passwordHash(), OWNER_ID);
            }
        } else {
            jdbc.update("UPDATE app_users SET password_hash = NULL WHERE id = ?", OWNER_ID);
        }
        String code = properties.security() == null ? null : properties.security().pairingCode();
        jdbc.update("UPDATE app_users SET pairing_code_hash = ? WHERE id = ?",
                code == null || code.isBlank() ? null : Hashing.sha256Hex(code), OWNER_ID);
    }

    public Optional<User> find(long id) {
        return jdbc.query("SELECT id, username, display_name, is_owner, password_hash, disabled_at FROM app_users WHERE id = ?",
                (rs, i) -> map(rs), id).stream().findFirst();
    }

    public boolean isActive(long id) {
        return find(id).map(u -> !u.disabled()).orElse(false);
    }

    public List<User> list() {
        return jdbc.query("SELECT id, username, display_name, is_owner, password_hash, disabled_at FROM app_users ORDER BY id",
                (rs, i) -> map(rs));
    }

    private static User map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new User(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getString(5) != null, rs.getTimestamp(6) != null);
    }

    /** The person for this user name and password, or empty. A wrong user name takes as long as a wrong password. */
    public Optional<User> authenticate(String username, String password) {
        List<Object[]> rows = jdbc.query(
                "SELECT id, password_hash FROM app_users WHERE LOWER(username) = ? AND disabled_at IS NULL",
                (rs, i) -> new Object[] {rs.getLong(1), rs.getString(2)}, username == null ? "" : username.trim().toLowerCase(Locale.ROOT));
        String hash = rows.isEmpty() || rows.get(0)[1] == null ? dummyHash : (String) rows.get(0)[1];
        boolean matches = encoder.matches(password == null ? "" : password, hash);
        if (rows.isEmpty() || rows.get(0)[1] == null || !matches) {
            return Optional.empty();
        }
        return find((Long) rows.get(0)[0]);
    }

    /** The person whose pairing code this is, or empty. */
    public Optional<Long> userForPairingCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query("SELECT id FROM app_users WHERE pairing_code_hash = ? AND disabled_at IS NULL", (rs, i) -> rs.getLong(1),
                Hashing.sha256Hex(code.trim())).stream().findFirst();
    }

    @Transactional
    public Credentials create(String username, String displayName) {
        String name = cleanUsername(username);
        String display = cleanDisplayName(displayName);
        Integer taken = jdbc.queryForObject("SELECT COUNT(*) FROM app_users WHERE LOWER(username) = ?", Integer.class, name.toLowerCase(Locale.ROOT));
        if (taken != null && taken > 0) {
            throw new IllegalArgumentException("That user name is already taken");
        }
        String password = randomText(PASSWORD_ALPHABET, 16);
        String code = randomText(CODE_ALPHABET, 12);
        jdbc.update("INSERT INTO app_users (username, display_name, password_hash, is_owner, pairing_code_hash, created_at) VALUES (?, ?, ?, FALSE, ?, ?)",
                name, display, encoder.encode(password), Hashing.sha256Hex(code), now());
        long id = jdbc.queryForObject("SELECT id FROM app_users WHERE LOWER(username) = ?", Long.class, name.toLowerCase(Locale.ROOT));
        return new Credentials(find(id).orElseThrow(), code, password);
    }

    /** A new pairing code; the old one stops working. The owner's code comes from the server settings. */
    @Transactional
    public Optional<String> resetPairingCode(long id) {
        User user = find(id).orElse(null);
        if (user == null) {
            return Optional.empty();
        }
        if (user.owner()) {
            throw new IllegalArgumentException("The owner's pairing code is set in the server settings");
        }
        String code = randomText(CODE_ALPHABET, 12);
        jdbc.update("UPDATE app_users SET pairing_code_hash = ? WHERE id = ?", Hashing.sha256Hex(code), id);
        return Optional.of(code);
    }

    /** A new temporary password. The owner's password comes from the server settings. */
    @Transactional
    public Optional<String> resetPassword(long id) {
        User user = find(id).orElse(null);
        if (user == null) {
            return Optional.empty();
        }
        if (user.owner()) {
            throw new IllegalArgumentException("The owner's password is set in the server settings");
        }
        String password = randomText(PASSWORD_ALPHABET, 16);
        jdbc.update("UPDATE app_users SET password_hash = ? WHERE id = ?", encoder.encode(password), id);
        return Optional.of(password);
    }

    @Transactional
    public void changePassword(long id, String current, String next) {
        User user = find(id).orElseThrow(() -> new IllegalArgumentException("No such person"));
        if (user.owner()) {
            throw new IllegalArgumentException("The owner's password is set in the server settings");
        }
        if (next == null || next.length() < MIN_PASSWORD_LENGTH || next.length() > 100) {
            throw new IllegalArgumentException("The new password must be " + MIN_PASSWORD_LENGTH + " to 100 characters");
        }
        String hash = jdbc.queryForObject("SELECT password_hash FROM app_users WHERE id = ?", String.class, id);
        if (hash == null || !encoder.matches(current == null ? "" : current, hash)) {
            throw new IllegalArgumentException("The current password is wrong");
        }
        jdbc.update("UPDATE app_users SET password_hash = ? WHERE id = ?", encoder.encode(next), id);
    }

    /** Blocks sign-in and pairing; the caller revokes devices and sessions. The owner cannot be disabled. */
    @Transactional
    public boolean disable(long id) {
        User user = find(id).orElse(null);
        if (user == null) {
            return false;
        }
        if (user.owner()) {
            throw new IllegalArgumentException("The owner cannot be disabled");
        }
        return jdbc.update("UPDATE app_users SET disabled_at = ?, pairing_code_hash = NULL WHERE id = ? AND disabled_at IS NULL", now(), id) > 0;
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private String randomText(String alphabet, int length) {
        StringBuilder out = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            out.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return out.toString();
    }

    private static String cleanUsername(String value) {
        String v = value == null ? "" : value.trim();
        if (!v.matches("[A-Za-z0-9._-]{3,40}")) {
            throw new IllegalArgumentException("The user name must be 3 to 40 letters, digits, dots, dashes or underscores");
        }
        return v;
    }

    private static String cleanDisplayName(String value) {
        String v = value == null ? "" : value.replaceAll("\\p{Cntrl}", " ").trim();
        if (v.isEmpty() || v.length() > 60) {
            throw new IllegalArgumentException("The name must be 1 to 60 characters");
        }
        return v;
    }
}
