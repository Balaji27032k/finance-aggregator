package com.personal.finance.security;

/** The chatbot connection. [writes] is false for an OAuth grant where the owner left "allow changes" unticked. */
public record McpPrincipal(boolean writes) {
}
