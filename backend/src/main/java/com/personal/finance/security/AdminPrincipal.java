package com.personal.finance.security;

/** A signed-in dashboard user. [owner] may manage the other people. */
public record AdminPrincipal(long userId, String username, boolean owner) {
}
