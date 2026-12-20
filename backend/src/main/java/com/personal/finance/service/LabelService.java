package com.personal.finance.service;

import com.personal.finance.dto.LabelItem;
import com.personal.finance.dto.TransactionView;
import com.personal.finance.entity.Direction;
import com.personal.finance.entity.FinancialTransaction;
import com.personal.finance.repository.FinancialTransactionRepository;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LabelService {

    private final FinancialTransactionRepository ledger;
    private final PayeeMemory memory;

    public LabelService(FinancialTransactionRepository ledger, PayeeMemory memory) {
        this.ledger = ledger;
        this.memory = memory;
    }

    /** Events the server has not received yet are reported back so the phone can try again after uploading them. */
    @Transactional
    public LabelItem.Result apply(Long deviceId, List<LabelItem> items) {
        int updated = 0;
        List<String> missing = new ArrayList<>();
        for (LabelItem item : items) {
            int rows = ledger.applyLabel(deviceId, item.localEventId(), clean(item.category()), clean(item.label()), splitsOf(item));
            if (rows == 0) {
                missing.add(item.localEventId());
            } else {
                updated++;
            }
        }
        memory.invalidate();
        return new LabelItem.Result(updated, missing);
    }

    /**
     * Changes the category and/or description of one merged transaction. A field that is not set keeps its value;
     * a set field that is blank clears it. Empty when no such transaction exists.
     */
    @Transactional
    public Optional<TransactionView> editGroup(long groupId, boolean setCategory, String category, boolean setLabel, String label) {
        List<FinancialTransaction> rows = rowsOf(groupId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        String newCategory = setCategory ? bounded(category, 40, "category") : current(rows, FinancialTransaction::getUserCategory);
        String newLabel = setLabel ? bounded(label, 100, "label") : current(rows, FinancialTransaction::getUserLabel);
        ledger.applyLabelToGroup(groupId, newCategory, newLabel, current(rows, FinancialTransaction::getUserSplits));
        memory.invalidate();
        return Optional.of(TransactionQueryService.merge(rowsOf(groupId)));
    }

    /**
     * Splits one payment across categories; the parts must add up to the payment. An empty list removes an earlier
     * split. Empty when no such transaction exists.
     */
    @Transactional
    public Optional<TransactionView> splitGroup(long groupId, List<TransactionView.Split> parts) {
        List<FinancialTransaction> rows = rowsOf(groupId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        String encoded = null;
        if (parts != null && !parts.isEmpty()) {
            FinancialTransaction first = rows.get(0);
            if (first.getDirection() != Direction.DEBIT) {
                throw new IllegalArgumentException("Only a payment you made (a debit) can be split");
            }
            if (parts.size() < 2 || parts.size() > 6) {
                throw new IllegalArgumentException("A split needs between 2 and 6 parts");
            }
            List<TransactionView.Split> cleaned = new ArrayList<>();
            BigDecimal sum = BigDecimal.ZERO;
            for (TransactionView.Split p : parts) {
                String category = bounded(p.category(), 40, "split category");
                if (category == null || p.amount() == null || p.amount().signum() <= 0 || p.amount().scale() > 2) {
                    throw new IllegalArgumentException("Each part needs a category and a positive amount with at most 2 decimals");
                }
                cleaned.add(new TransactionView.Split(category, bounded(p.name(), 60, "split name"), p.amount()));
                sum = sum.add(p.amount());
            }
            if (sum.compareTo(first.getAmount()) != 0) {
                throw new IllegalArgumentException("The parts add up to " + sum.toPlainString() + " but the payment is "
                        + first.getAmount().toPlainString());
            }
            encoded = Splits.encode(cleaned);
        }
        ledger.applyLabelToGroup(groupId, current(rows, FinancialTransaction::getUserCategory),
                current(rows, FinancialTransaction::getUserLabel), encoded);
        return Optional.of(TransactionQueryService.merge(rowsOf(groupId)));
    }

    private List<FinancialTransaction> rowsOf(long groupId) {
        return ledger.findByGroupIdIn(List.of(groupId)).stream().sorted(Comparator.comparing(FinancialTransaction::getId)).toList();
    }

    private static String current(List<FinancialTransaction> rows, Function<FinancialTransaction, String> field) {
        return rows.stream().map(field).filter(v -> v != null).findFirst().orElse(null);
    }

    private static String bounded(String value, int max, String field) {
        String text = clean(value);
        if (text != null && text.length() > max) {
            throw new IllegalArgumentException("The " + field + " is longer than " + max + " characters");
        }
        return text;
    }

    private static String splitsOf(LabelItem item) {
        if (item.splits() == null) {
            return null;
        }
        List<TransactionView.Split> parts = new ArrayList<>();
        for (LabelItem.Part p : item.splits()) {
            String category = clean(p.category());
            if (category != null) {
                parts.add(new TransactionView.Split(category, clean(p.name()), p.amount()));
            }
        }
        return Splits.encode(parts);
    }

    /** Free text is stored as plain text only: control characters are dropped and blank means none. */
    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String text = value.replaceAll("\\p{Cntrl}", " ").trim();
        return text.isEmpty() ? null : text;
    }
}
