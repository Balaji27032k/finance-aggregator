package com.personal.finance.controller;

import com.personal.finance.dto.NetWorth;
import com.personal.finance.security.CurrentUser;
import com.personal.finance.service.ManualAccountService;
import com.personal.finance.service.NetWorthService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Net worth and the accounts the signed-in person enters by hand. Requires the admin session cookie. */
@RestController
@RequestMapping("/api/admin")
public class AccountsController {

    public record NewAccount(String name, String kind, BigDecimal balance, LocalDate asOf) {
    }

    public record AccountChange(String name, String kind, Boolean includeInNetWorth) {
    }

    public record BalanceEntry(BigDecimal balance, LocalDate asOf) {
    }

    public record AutoIncluded(String key, boolean included) {
    }

    private static final int DEFAULT_MONTHS = 12;

    private final NetWorthService netWorth;
    private final ManualAccountService accounts;

    public AccountsController(NetWorthService netWorth, ManualAccountService accounts) {
        this.netWorth = netWorth;
        this.accounts = accounts;
    }

    @GetMapping("/networth")
    public NetWorth networth(@RequestParam(defaultValue = "12") int months) {
        return netWorth.compute(CurrentUser.id(), months);
    }

    @PostMapping("/accounts")
    public ResponseEntity<?> create(@RequestBody NewAccount body) {
        long userId = CurrentUser.id();
        try {
            accounts.create(userId, body.name(), body.kind(), true, body.balance(), body.asOf());
            return ResponseEntity.status(HttpStatus.CREATED).body(netWorth.compute(userId, DEFAULT_MONTHS));
        } catch (IllegalArgumentException e) {
            return bad(e);
        }
    }

    @PutMapping("/accounts/{id}")
    public ResponseEntity<?> update(@PathVariable long id, @RequestBody AccountChange body) {
        long userId = CurrentUser.id();
        try {
            return accounts.update(userId, id, body.name(), body.kind(), body.includeInNetWorth()).isPresent()
                    ? ResponseEntity.ok(netWorth.compute(userId, DEFAULT_MONTHS)) : ResponseEntity.notFound().build();
        } catch (IllegalArgumentException e) {
            return bad(e);
        }
    }

    @PostMapping("/accounts/{id}/balance")
    public ResponseEntity<?> balance(@PathVariable long id, @RequestBody BalanceEntry body) {
        long userId = CurrentUser.id();
        try {
            return accounts.setBalance(userId, id, body.balance(), body.asOf()) ? ResponseEntity.ok(netWorth.compute(userId, DEFAULT_MONTHS))
                    : ResponseEntity.notFound().build();
        } catch (IllegalArgumentException e) {
            return bad(e);
        }
    }

    @DeleteMapping("/accounts/{id}")
    public ResponseEntity<?> archive(@PathVariable long id) {
        long userId = CurrentUser.id();
        return accounts.archive(userId, id) ? ResponseEntity.ok(netWorth.compute(userId, DEFAULT_MONTHS)) : ResponseEntity.notFound().build();
    }

    @PutMapping("/accounts/auto/included")
    public ResponseEntity<?> autoIncluded(@RequestBody AutoIncluded body) {
        long userId = CurrentUser.id();
        try {
            accounts.setAutoIncluded(userId, body.key(), body.included());
            return ResponseEntity.ok(netWorth.compute(userId, DEFAULT_MONTHS));
        } catch (IllegalArgumentException e) {
            return bad(e);
        }
    }

    private static ResponseEntity<Map<String, String>> bad(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
}
