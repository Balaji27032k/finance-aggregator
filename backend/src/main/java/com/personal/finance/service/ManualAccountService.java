package com.personal.finance.service;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Accounts entered by hand (post office, RD, PPF, cash...) with a dated balance history, and which found accounts to leave out. */
@Service
public class ManualAccountService {

    public static final Set<String> KINDS = Set.of("SAVINGS", "POST_OFFICE_SAVINGS", "RECURRING_DEPOSIT", "TIME_DEPOSIT", "PPF",
            "NSC_KVP", "MONTHLY_INCOME_SCHEME", "MUTUAL_FUNDS", "STOCKS", "GOLD", "CASH", "LIABILITY", "OTHER");
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final BigDecimal LIMIT = new BigDecimal("1000000000000");

    /** [balance] and [asOf] are the latest entry; null when none has been entered yet. */
    public record Account(long id, String name, String kind, boolean includeInNetWorth, BigDecimal balance, LocalDate asOf) {
    }

    public record Entry(LocalDate asOf, BigDecimal balance) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public ManualAccountService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public List<Account> list() {
        Map<Long, Entry> latest = new HashMap<>();
        jdbc.query("SELECT b.account_id, b.as_of, b.balance FROM manual_account_balances b WHERE b.as_of = "
                + "(SELECT MAX(b2.as_of) FROM manual_account_balances b2 WHERE b2.account_id = b.account_id)",
                rs -> {
                    latest.put(rs.getLong(1), new Entry(rs.getDate(2).toLocalDate(), rs.getBigDecimal(3)));
                });
        return jdbc.query("SELECT id, name, kind, include_in_net_worth FROM manual_accounts WHERE archived_at IS NULL ORDER BY id",
                (rs, i) -> {
                    Entry e = latest.get(rs.getLong(1));
                    return new Account(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4),
                            e == null ? null : e.balance(), e == null ? null : e.asOf());
                });
    }

    /** Every balance entry of every active account, oldest first. */
    public Map<Long, List<Entry>> history() {
        Map<Long, List<Entry>> out = new HashMap<>();
        jdbc.query("SELECT b.account_id, b.as_of, b.balance FROM manual_account_balances b "
                + "JOIN manual_accounts a ON a.id = b.account_id WHERE a.archived_at IS NULL ORDER BY b.as_of",
                rs -> {
                    out.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new Entry(rs.getDate(2).toLocalDate(), rs.getBigDecimal(3)));
                });
        return out;
    }

    public Optional<Account> findByName(String name) {
        String wanted = clean(name, 60, "name").toLowerCase(Locale.ROOT);
        return list().stream().filter(a -> a.name().toLowerCase(Locale.ROOT).equals(wanted)).findFirst();
    }

    @Transactional
    public Account create(String name, String kind, boolean include, BigDecimal balance, LocalDate asOf) {
        String cleaned = clean(name, 60, "name");
        String normalizedKind = kind(kind);
        if (findByName(cleaned).isPresent()) {
            throw new IllegalArgumentException("An account named " + cleaned + " already exists");
        }
        jdbc.update("INSERT INTO manual_accounts (name, kind, include_in_net_worth, created_at) VALUES (?, ?, ?, ?)",
                cleaned, normalizedKind, include, now());
        long id = jdbc.queryForObject("SELECT MAX(id) FROM manual_accounts WHERE name = ?", Long.class, cleaned);
        if (balance != null) {
            setBalance(id, balance, asOf);
        }
        return list().stream().filter(a -> a.id() == id).findFirst().orElseThrow();
    }

    @Transactional
    public Optional<Account> update(long id, String name, String kind, Boolean include) {
        if (!exists(id)) {
            return Optional.empty();
        }
        if (name != null) {
            jdbc.update("UPDATE manual_accounts SET name = ? WHERE id = ?", clean(name, 60, "name"), id);
        }
        if (kind != null) {
            jdbc.update("UPDATE manual_accounts SET kind = ? WHERE id = ?", kind(kind), id);
        }
        if (include != null) {
            jdbc.update("UPDATE manual_accounts SET include_in_net_worth = ? WHERE id = ?", include, id);
        }
        return list().stream().filter(a -> a.id() == id).findFirst();
    }

    /** Records the balance on a date; entering a balance for a date again replaces it. */
    @Transactional
    public boolean setBalance(long id, BigDecimal balance, LocalDate asOf) {
        if (!exists(id)) {
            return false;
        }
        if (balance == null || balance.abs().compareTo(LIMIT) >= 0 || balance.scale() > 2) {
            throw new IllegalArgumentException("The balance must be a number with at most 2 decimals");
        }
        LocalDate date = asOf == null ? LocalDate.now(clock.withZone(IST)) : asOf;
        if (date.isAfter(LocalDate.now(clock.withZone(IST)).plusDays(1))) {
            throw new IllegalArgumentException("The date cannot be in the future");
        }
        int updated = jdbc.update("UPDATE manual_account_balances SET balance = ?, created_at = ? WHERE account_id = ? AND as_of = ?",
                balance, now(), id, Date.valueOf(date));
        if (updated == 0) {
            jdbc.update("INSERT INTO manual_account_balances (account_id, as_of, balance, created_at) VALUES (?, ?, ?, ?)",
                    id, Date.valueOf(date), balance, now());
        }
        return true;
    }

    /** Hides an account from lists and net worth; its entries stay in the database. */
    @Transactional
    public boolean archive(long id) {
        return jdbc.update("UPDATE manual_accounts SET archived_at = ? WHERE id = ? AND archived_at IS NULL", now(), id) > 0;
    }

    public Set<String> excludedAutoKeys() {
        return new HashSet<>(jdbc.queryForList("SELECT account_key FROM auto_account_settings WHERE included = FALSE", String.class));
    }

    @Transactional
    public void setAutoIncluded(String key, boolean included) {
        String cleaned = clean(key, 80, "key");
        if (jdbc.update("UPDATE auto_account_settings SET included = ? WHERE account_key = ?", included, cleaned) == 0) {
            jdbc.update("INSERT INTO auto_account_settings (account_key, included) VALUES (?, ?)", cleaned, included);
        }
    }

    private boolean exists(long id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM manual_accounts WHERE id = ? AND archived_at IS NULL", Long.class, id) > 0;
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String kind(String kind) {
        String k = kind == null ? "OTHER" : kind.trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(k)) {
            throw new IllegalArgumentException("kind must be one of " + new java.util.TreeSet<>(KINDS));
        }
        return k;
    }

    private static String clean(String value, int max, String field) {
        String text = value == null ? "" : value.replaceAll("\\p{Cntrl}", " ").trim();
        if (text.isEmpty() || text.length() > max) {
            throw new IllegalArgumentException("The " + field + " must be 1 to " + max + " characters");
        }
        return text;
    }
}
