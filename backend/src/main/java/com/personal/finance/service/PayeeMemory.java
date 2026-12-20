package com.personal.finance.service;

import com.personal.finance.entity.Direction;
import com.personal.finance.repository.FinancialTransactionRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * Remembers how each person labelled each payee, so an unlabelled payment to the same payee gets the same category.
 * A category is learned only when the person chose it at least twice for that payee and at least 80% of their choices
 * agree. What one person labels never affects anyone else.
 */
@Service
public class PayeeMemory {

    private static final Duration TTL = Duration.ofSeconds(60);
    static final int MIN_LABELS = 2;
    static final int MIN_AGREEMENT_PERCENT = 80;

    private record Learned(Instant loadedAt, Map<String, String> categories) {
    }

    private final FinancialTransactionRepository ledger;
    private final Clock clock;
    private final ConcurrentHashMap<Long, Learned> byUser = new ConcurrentHashMap<>();

    public PayeeMemory(FinancialTransactionRepository ledger, Clock clock) {
        this.ledger = ledger;
        this.clock = clock;
    }

    public Optional<String> categoryFor(long userId, Direction direction, String counterparty) {
        if (counterparty == null || counterparty.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(current(userId).get(key(direction, counterparty)));
    }

    /** Forget what was learned for one person so the next read starts again from their labels. */
    public void invalidate(long userId) {
        byUser.remove(userId);
    }

    private Map<String, String> current(long userId) {
        Instant now = clock.instant();
        Learned cached = byUser.get(userId);
        if (cached != null && Duration.between(cached.loadedAt(), now).compareTo(TTL) < 0) {
            return cached.categories();
        }
        Learned fresh = new Learned(now, load(userId));
        byUser.put(userId, fresh);
        return fresh.categories();
    }

    private static String key(Direction direction, String counterparty) {
        return direction.name() + "|" + Payees.key(counterparty);
    }

    private Map<String, String> load(long userId) {
        Map<String, Map<String, Long>> tally = new HashMap<>();
        for (Object[] row : ledger.countUserCategoriesByPayee(userId)) {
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
