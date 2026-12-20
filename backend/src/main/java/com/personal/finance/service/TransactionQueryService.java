package com.personal.finance.service;

import com.personal.finance.dto.TransactionView;
import com.personal.finance.entity.FinancialTransaction;
import com.personal.finance.entity.SourceType;
import com.personal.finance.repository.FinancialTransactionRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

/** Reads transactions as the user sees them: one entry per real transaction, details merged across channels. */
@Service
public class TransactionQueryService {

    private final FinancialTransactionRepository ledger;
    private final PayeeMemory memory;

    public TransactionQueryService(FinancialTransactionRepository ledger, PayeeMemory memory) {
        this.ledger = ledger;
        this.memory = memory;
    }

    public List<TransactionView> list(long userId, Instant from, Instant to, int limit) {
        List<Long> ids = ledger.findGroupIds(userId, from, to, PageRequest.of(0, limit));
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<Long, List<FinancialTransaction>> byGroup = new LinkedHashMap<>();
        for (FinancialTransaction t : ledger.findByUserIdAndGroupIdIn(userId, ids)) {
            byGroup.computeIfAbsent(t.getGroupId(), k -> new ArrayList<>()).add(t);
        }
        return ids.stream().map(byGroup::get).filter(rows -> rows != null).map(TransactionQueryService::merge).map(v -> learn(userId, v)).toList();
    }

    /** A payment the rules could only call generic takes the category the person has repeatedly chosen for that payee. */
    private TransactionView learn(long userId, TransactionView v) {
        if (!"AUTO".equals(v.categorySource()) || !Categorizer.GENERIC.contains(v.category())) {
            return v;
        }
        return memory.categoryFor(userId, v.direction(), v.counterparty()).map(c -> v.withCategory(c, "LEARNED")).orElse(v);
    }

    /** E-mail first (it carries the payee and your remark), then SMS, then notifications. Values are used as received. */
    static TransactionView merge(List<FinancialTransaction> rows) {
        List<FinancialTransaction> ordered = rows.stream()
                .sorted(Comparator.comparingInt((FinancialTransaction t) -> rank(t.getSourceType())).thenComparing(FinancialTransaction::getId))
                .toList();
        FinancialTransaction first = ordered.get(0);
        Instant earliest = rows.stream().map(FinancialTransaction::getEventTimestamp).min(Comparator.naturalOrder()).orElseThrow();
        List<TransactionView.Source> sources = ordered.stream()
                .map(t -> new TransactionView.Source(t.getSourceType() == null ? "UNKNOWN" : t.getSourceType().name(), t.getBankCode()))
                .toList();
        String counterparty = pick(ordered, FinancialTransaction::getCounterparty);
        String mode = pick(ordered, FinancialTransaction::getPaymentMode);
        String note = pick(ordered, FinancialTransaction::getNote);
        String userCategory = pick(ordered, FinancialTransaction::getUserCategory);
        String category = userCategory != null ? userCategory : Categorizer.categorize(first.getDirection(), counterparty, mode, note);
        return new TransactionView(
                first.getGroupId(), first.getDirection(), first.getAmount(), first.getCurrency(),
                pick(ordered, FinancialTransaction::getTransactionDate), earliest,
                counterparty, pick(ordered, FinancialTransaction::getCounterpartyAccountLast4),
                pick(ordered, FinancialTransaction::getAccountLast4), mode,
                pick(ordered, FinancialTransaction::getReferenceNo), pick(ordered, FinancialTransaction::getBalanceAfter),
                note, category, pick(ordered, FinancialTransaction::getUserLabel), sources,
                first.getDirection() == com.personal.finance.entity.Direction.DEBIT
                        ? Splits.decode(pick(ordered, FinancialTransaction::getUserSplits), first.getAmount()) : List.of(),
                userCategory != null ? "USER" : "AUTO");
    }

    private static int rank(SourceType type) {
        if (type == SourceType.GMAIL) {
            return 0;
        }
        return type == SourceType.SMS ? 1 : 2;
    }

    private static <T> T pick(List<FinancialTransaction> ordered, Function<FinancialTransaction, T> field) {
        for (FinancialTransaction t : ordered) {
            T value = field.apply(t);
            if (value != null) {
                return value;
            }
        }
        return null;
    }
}
