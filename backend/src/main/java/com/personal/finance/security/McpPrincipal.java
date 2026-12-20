package com.personal.finance.security;

/** A chatbot connection for one person. [writes] is false for an OAuth grant where "allow changes" was left unticked. */
public record McpPrincipal(long userId, boolean writes) {
}
