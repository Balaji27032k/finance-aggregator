package com.personal.finance.service;

import com.personal.finance.dto.Profile;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** Keeps each person's profile as JSON in one row; the row id is the person's id, so nobody sees anyone else's. */
@Service
public class ProfileService {

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public ProfileService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Optional<Profile> find(long userId) {
        List<String> rows = jdbc.queryForList("SELECT body FROM money_profile WHERE id = ?", String.class, userId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(rows.get(0), Profile.class));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public Profile get(long userId) {
        return find(userId).orElseGet(Profile::empty);
    }

    public void save(long userId, Profile profile) {
        String body = mapper.writeValueAsString(profile);
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int updated = jdbc.update("UPDATE money_profile SET body = ?, updated_at = ? WHERE id = ?", body, now, userId);
        if (updated == 0) {
            jdbc.update("INSERT INTO money_profile (id, body, updated_at) VALUES (?, ?, ?)", userId, body, now);
        }
    }
}
