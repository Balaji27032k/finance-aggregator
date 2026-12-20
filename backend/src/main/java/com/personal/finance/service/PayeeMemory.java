package com.personal.finance.service;

import com.personal.finance.entity.Direction;
import com.personal.finance.repository.FinancialTransactionRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Remembers how the owner labelled each payee, so an unlabelled payment to the same payee gets the same category.
 * A category is learned only when the owner chose it at least twice for that payee and at least 80% of their choices agree.
 */
@Service
public class PayeeMemory {

    private static final Duration TTL = Duration.ofSeconds(60);
    static final int MIN_LABELS = 2;
    static final int MIN_AGREEMENT_PERCENT = 80;

    private final FinancialTransactionRepository ledger;
    private final Clock clock;
    private volatile Map<String, String> learned = Map.of();
    private volatile Instant loadedAt = Instant.EPOCH;

    public PayeeMemory(FinancialTransactionRepository ledger, Clock clock) {
        this.ledger = ledger;
        this.clock = clock;
    }

    public Optional<String> categoryFor(Direction direction, String counterparty) {
        if (counterparty == null || counterparty.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(current().get(key(direction, counterparty)));
    }

    /** Forget what was learned so the next read starts again from the labels in the database. */
    public void invalidate() {
        loadedAt = Instant.EPOCH;
    }

    private Map<String, String> current() {
        Instant now = clock.instant();
        if (Duration.between(loadedAt, now).compareTo(TTL) >= 0) {
            synchronized (this) {
                if (Duration.between(loadedAt, now).compareTo(TTL) >= 0) {
                    learned = load();
                    loadedAt = now;
                }
            }
        }
        return learned;
    }

    private static String key(Direction direction, String counterparty) {
        return direction.name() + "|" + Payees.key(counterparty);
    }

    private Map<String, String> load() {
        Map<String, Map<String, Long>> tally = new HashMap<>();
        for (Object[] row : ledger.countUserCategoriesByPayee()) {
            String category = row[2] == null ? null : row[2].toString().trim();
            if (category == null || category.isEmpty()) {
                continue;
            }
            tally.computeIfAbsent(key((Direction) row[1], (String) row[0]), k -> new HashMap<>())
                    .merge(category, ((Number) row[3]).longValue(), Long::sum);
        }
        Map<String, String> out = new HashMap<>();
        tally.forEach((key, counts) -> {
            long total = counts.values().stream().mapToLong(Long::longValue).sum();
            counts.entrySet().stream().max(Map.Entry.comparingByValue()).ifPresent(top -> {
                if (top.getValue() >= MIN_LABELS && top.getValue() * 100 >= total * MIN_AGREEMENT_PERCENT) {
                    out.put(key, top.getKey());
                }
            });
        });
        return Map.copyOf(out);
    }
}
