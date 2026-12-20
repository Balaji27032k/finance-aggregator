package com.personal.finance.controller;

import com.personal.finance.security.AdminSessions;
import com.personal.finance.security.CurrentUser;
import com.personal.finance.service.DeviceService;
import com.personal.finance.service.UserService;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The owner adds the other people who use the service. Each gets a pairing code (to connect a phone) and a first password
 * (for the dashboard and chatbot sign-in), shown once. Everyone's data stays separate.
 */
@RestController
@RequestMapping("/api/admin/people")
public class PeopleController {

    private static final Logger log = LoggerFactory.getLogger(PeopleController.class);

    public record NewPerson(String username, String displayName) {
    }

    private final UserService users;
    private final DeviceService devices;
    private final AdminSessions sessions;

    public PeopleController(UserService users, DeviceService devices, AdminSessions sessions) {
        this.users = users;
        this.devices = devices;
        this.sessions = sessions;
    }

    private static ResponseEntity<Map<String, String>> notOwner() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Only the owner can manage people"));
    }

    @GetMapping
    public ResponseEntity<?> list() {
        return CurrentUser.isOwner() ? ResponseEntity.ok(users.list()) : notOwner();
    }

    @PostMapping
    public ResponseEntity<?> create(@RequestBody NewPerson body) {
        if (!CurrentUser.isOwner()) {
            return notOwner();
        }
        try {
            UserService.Credentials created = users.create(body.username(), body.displayName());
            log.info("owner added a person id={}", created.user().id());
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{id}/reset-pairing-code")
    public ResponseEntity<?> resetPairingCode(@PathVariable long id) {
        if (!CurrentUser.isOwner()) {
            return notOwner();
        }
        try {
            return users.resetPairingCode(id).<ResponseEntity<?>>map(code -> ResponseEntity.ok(Map.of("pairingCode", code)))
                    .orElseGet(() -> ResponseEntity.notFound().build());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{id}/reset-password")
    public ResponseEntity<?> resetPassword(@PathVariable long id) {
        if (!CurrentUser.isOwner()) {
            return notOwner();
        }
        try {
            return users.resetPassword(id).<ResponseEntity<?>>map(password -> {
                sessions.revokeAllOf(id);
                return ResponseEntity.ok(Map.of("temporaryPassword", password));
            }).orElseGet(() -> ResponseEntity.notFound().build());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /** Blocks sign-in and pairing and signs out their phones and browsers. Their data is kept. */
    @PostMapping("/{id}/disable")
    public ResponseEntity<?> disable(@PathVariable long id) {
        if (!CurrentUser.isOwner()) {
            return notOwner();
        }
        try {
            if (!users.disable(id)) {
                return ResponseEntity.notFound().build();
            }
            int revoked = devices.revokeAllOf(id);
            sessions.revokeAllOf(id);
            log.info("owner disabled person id={} revokedDevices={}", id, revoked);
            return ResponseEntity.ok(Map.of("disabled", true, "phonesSignedOut", revoked));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }
}
