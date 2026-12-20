package com.personal.finance.controller;

import com.personal.finance.security.AdminPrincipal;
import com.personal.finance.security.AdminSessionFilter;
import com.personal.finance.security.AdminSessions;
import com.personal.finance.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
public class AdminAuthController {

    public record LoginRequest(@NotBlank @Size(max = 100) String username, @NotBlank @Size(max = 200) String password) {
    }

    public record PasswordChange(@NotBlank @Size(max = 200) String current, @NotBlank @Size(max = 200) String next) {
    }

    private final UserService users;
    private final AdminSessions sessions;

    public AdminAuthController(UserService users, AdminSessions sessions) {
        this.users = users;
        this.sessions = sessions;
    }

    @PostMapping("/login")
    ResponseEntity<?> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
        var user = users.authenticate(body.username(), body.password());
        if (user.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Wrong user name or password"));
        }
        var who = user.get();
        String token = sessions.create(who.id(), who.username(), who.owner());
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(token, request, AdminSessions.TTL.toSeconds()).toString())
                .body(me(who));
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(HttpServletRequest request) {
        sessions.revoke(AdminSessionFilter.tokenFrom(request));
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", request, 0).toString()).build();
    }

    @GetMapping("/me")
    Map<String, Object> me(@AuthenticationPrincipal AdminPrincipal principal) {
        return users.find(principal.userId()).map(AdminAuthController::me)
                .orElse(Map.of("username", principal.username(), "displayName", principal.username(), "owner", principal.owner()));
    }

    @PutMapping("/me/password")
    ResponseEntity<?> changePassword(@AuthenticationPrincipal AdminPrincipal principal, @Valid @RequestBody PasswordChange body) {
        try {
            users.changePassword(principal.userId(), body.current(), body.next());
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    private static Map<String, Object> me(UserService.User u) {
        return Map.of("username", u.username(), "displayName", u.displayName(), "owner", u.owner());
    }

    private static ResponseCookie cookie(String value, HttpServletRequest request, long maxAgeSeconds) {
        boolean secure = request.isSecure() || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"));
        return ResponseCookie.from(AdminSessionFilter.COOKIE, value).httpOnly(true).secure(secure).sameSite("Strict")
                .path("/").maxAge(maxAgeSeconds).build();
    }
}
