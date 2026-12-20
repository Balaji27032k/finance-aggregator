package com.personal.finance.security;

import com.personal.finance.common.Hashing;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Authenticates "Authorization: Bearer <access token>" on /mcp only. With no token configured nobody gets in. */
public class McpTokenFilter extends OncePerRequestFilter {

    public static final String PATH = "/mcp";
    private static final String BEARER = "Bearer ";
    private static final int MAX_TOKEN_LENGTH = 256;

    private final String accessToken;

    public McpTokenFilter(String accessToken) {
        this.accessToken = accessToken;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !PATH.equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (accessToken != null && header != null && header.startsWith(BEARER)) {
            String token = header.substring(BEARER.length()).trim();
            if (!token.isEmpty() && token.length() <= MAX_TOKEN_LENGTH && Hashing.secretsMatch(token, accessToken)) {
                SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                        new McpPrincipal(), null, List.of(new SimpleGrantedAuthority("ROLE_MCP"))));
            }
        }
        chain.doFilter(request, response);
    }
}
