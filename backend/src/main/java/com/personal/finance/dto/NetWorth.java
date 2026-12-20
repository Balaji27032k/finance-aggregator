package com.personal.finance.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** What the owner has across bank accounts seen in messages and accounts entered by hand, now and over time. */
public record NetWorth(
        BigDecimal total,
        BigDecimal fromMessages,
        BigDecimal entered,
        List<AccountLine> accounts,
        List<Point> history,
        OwnTransferGap ownTransfers) {

    /** [source] is AUTO for an account found in bank messages and MANUAL for one entered by hand; [id] is set only for MANUAL. */
    public record AccountLine(String key, Long id, String name, String kind, String source, BigDecimal balance, LocalDate asOf,
                              boolean included) {
    }

    public record Point(LocalDate date, BigDecimal total, BigDecimal fromMessages, BigDecimal entered) {
    }

    /** Money moved between own accounts over a period: if more left than arrived, an account is probably not tracked yet. */
    public record OwnTransferGap(LocalDate from, LocalDate to, BigDecimal sent, BigDecimal received, BigDecimal notReceived, String hint) {
    }
}
