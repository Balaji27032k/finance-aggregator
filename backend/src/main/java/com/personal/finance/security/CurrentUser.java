package com.personal.finance.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** Whose data the current request is about. Every data query is limited to this person. */
public final class CurrentUser {

    private CurrentUser() {
    }

    public static long id() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Object principal = auth == null ? null : auth.getPrincipal();
        if (principal instanceof DevicePrincipal d) {
            return d.userId();
        }
        if (principal instanceof AdminPrincipal a) {
            return a.userId();
        }
        if (principal instanceof McpPrincipal m) {
            return m.userId();
        }
        throw new IllegalStateException("No signed-in person for this request");
    }

    public static boolean isOwner() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof AdminPrincipal a && a.owner();
    }
}
