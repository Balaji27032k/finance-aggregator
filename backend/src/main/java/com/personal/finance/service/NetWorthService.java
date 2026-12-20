package com.personal.finance.service;

import com.personal.finance.dto.NetWorth;
import com.personal.finance.dto.NetWorth.AccountLine;
import com.personal.finance.dto.NetWorth.OwnTransferGap;
import com.personal.finance.dto.NetWorth.Point;
import com.personal.finance.dto.TransactionView;
import com.personal.finance.entity.Direction;
import com.personal.finance.service.ManualAccountService.Entry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Net worth from the latest balance of every bank account seen in messages plus the accounts entered by hand. History is
 * rebuilt from the balances printed in past messages and from the dated entries, so it needs no stored snapshots.
 * A LIABILITY account counts against net worth.
 */
@Service
public class NetWorthService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int MAX_GROUPS = 10_000;
    private static final int GAP_DAYS = 90;

    private record Reading(Instant at, BigDecimal balance) {
    }

    private record Series(String key, String name, List<Reading> readings) {
        Reading latest() {
            return readings.get(readings.size() - 1);
        }

        /** The balance after the last message before [limit], or null when none had been seen yet. */
        BigDecimal at(Instant limit) {
            BigDecimal found = null;
            for (Reading r : readings) {
                if (r.at().isBefore(limit)) {
                    found = r.balance();
                } else {
                    break;
                }
            }
            return found;
        }
    }

    private final TransactionQueryService transactions;
    private final ManualAccountService manual;
    private final Clock clock;

    public NetWorthService(TransactionQueryService transactions, ManualAccountService manual, Clock clock) {
        this.transactions = transactions;
        this.manual = manual;
        this.clock = clock;
    }

    public NetWorth compute(long userId, int requestedMonths) {
        int months = Math.max(1, Math.min(24, requestedMonths));
        LocalDate today = LocalDate.now(clock.withZone(IST));
        LocalDate wideFrom = today.minusMonths(months + 6L).withDayOfMonth(1);
        List<TransactionView> wide = transactions.list(userId,
                wideFrom.minusDays(1).atStartOfDay(IST).toInstant(), today.plusDays(2).atStartOfDay(IST).toInstant(), MAX_GROUPS);

        List<Series> found = series(wide);
        Set<String> excluded = manual.excludedAutoKeys(userId);
        List<ManualAccountService.Account> accounts = manual.list(userId);
        Map<Long, List<Entry>> entries = manual.history(userId);

        List<AccountLine> lines = new ArrayList<>();
        BigDecimal fromMessages = BigDecimal.ZERO;
        for (Series s : found) {
            boolean included = !excluded.contains(s.key());
            Reading latest = s.latest();
            lines.add(new AccountLine(s.key(), null, s.name(), "BANK", "AUTO", latest.balance(), latest.at().atZone(IST).toLocalDate(), included));
            if (included) {
                fromMessages = fromMessages.add(latest.balance());
            }
        }
        BigDecimal entered = BigDecimal.ZERO;
        for (ManualAccountService.Account a : accounts) {
            lines.add(new AccountLine(null, a.id(), a.name(), a.kind(), "MANUAL", a.balance(), a.asOf(), a.includeInNetWorth()));
            if (a.includeInNetWorth() && a.balance() != null) {
                entered = entered.add(signed(a.kind(), a.balance()));
            }
        }
        lines.sort(Comparator.comparing(AccountLine::included).reversed()
                .thenComparing(l -> l.balance() == null ? BigDecimal.ZERO : l.balance().abs(), Comparator.reverseOrder()));

        List<Point> history = new ArrayList<>();
        for (int i = months - 1; i >= 0; i--) {
            YearMonth month = YearMonth.from(today).minusMonths(i);
            LocalDate date = i == 0 ? today : month.atEndOfMonth();
            Instant limit = date.plusDays(1).atStartOfDay(IST).toInstant();
            BigDecimal auto = BigDecimal.ZERO;
            for (Series s : found) {
                BigDecimal b = excluded.contains(s.key()) ? null : s.at(limit);
                if (b != null) {
                    auto = auto.add(b);
                }
            }
            BigDecimal hand = BigDecimal.ZERO;
            for (ManualAccountService.Account a : accounts) {
                if (!a.includeInNetWorth()) {
                    continue;
                }
                BigDecimal b = null;
                for (Entry e : entries.getOrDefault(a.id(), List.of())) {
                    if (!e.asOf().isAfter(date)) {
                        b = e.balance();
                    }
                }
                if (b != null) {
                    hand = hand.add(signed(a.kind(), b));
                }
            }
            history.add(new Point(date, auto.add(hand), auto, hand));
        }
        return new NetWorth(fromMessages.add(entered), fromMessages, entered, lines, history, ownTransfers(wide, today));
    }

    private static BigDecimal signed(String kind, BigDecimal balance) {
        return "LIABILITY".equals(kind) ? balance.negate() : balance;
    }

    /** One series per bank account: a card number in a message is not an account, so card payments are left out. */
    private static List<Series> series(List<TransactionView> wide) {
        Map<String, List<Reading>> byKey = new HashMap<>();
        Map<String, String> names = new HashMap<>();
        for (TransactionView v : wide) {
            if (v.balanceAfter() == null || v.accountLast4() == null || v.sources().isEmpty() || "CARD".equalsIgnoreCase(v.paymentMode())) {
                continue;
            }
            String brand = BankBrand.of(v.sources().get(0).bankCode());
            String key = brand + "|" + v.accountLast4();
            names.put(key, brand + " ending " + v.accountLast4());
            byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(new Reading(v.eventTimestamp(), v.balanceAfter()));
        }
        List<Series> out = new ArrayList<>();
        byKey.forEach((key, readings) -> {
            readings.sort(Comparator.comparing(Reading::at));
            out.add(new Series(key, names.get(key), readings));
        });
        return out;
    }

    private static OwnTransferGap ownTransfers(List<TransactionView> wide, LocalDate today) {
        LocalDate from = today.minusDays(GAP_DAYS - 1);
        BigDecimal sent = BigDecimal.ZERO;
        BigDecimal received = BigDecimal.ZERO;
        for (TransactionView v : wide) {
            LocalDate d = AnalyticsService.dateOf(v);
            if (!Categorizer.OWN_TRANSFER.equals(v.category()) || d.isBefore(from) || d.isAfter(today)) {
                continue;
            }
            if (v.direction() == Direction.DEBIT) {
                sent = sent.add(v.amount());
            } else {
                received = received.add(v.amount());
            }
        }
        BigDecimal gap = sent.subtract(received);
        String hint = null;
        if (gap.signum() > 0) {
            hint = gap.toPlainString() + " rupees were sent to your own accounts in the last " + GAP_DAYS
                    + " days without a matching receipt in the accounts the app can see. An account that sends no messages (for example the post office) "
                    + "is probably missing: add it as an account and enter its balance.";
        } else if (gap.signum() < 0) {
            hint = gap.negate().toPlainString() + " rupees arrived from your own accounts in the last " + GAP_DAYS
                    + " days without a matching payment out of the accounts the app can see. An account is probably missing.";
        }
        return new OwnTransferGap(from, today, sent, received, gap, hint);
    }
}
