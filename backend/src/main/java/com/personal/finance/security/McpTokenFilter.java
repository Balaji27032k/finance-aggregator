package com.personal.finance.security;

import com.personal.finance.common.Hashing;
import com.personal.finance.oauth.OAuthTokens;
import com.personal.finance.oauth.PublicUrl;
import com.personal.finance.service.UserService;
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
import tools.jackson.databind.JsonNode;

/**
 * Authenticates "Authorization: Bearer ..." on /mcp only: either the static access token or an OAuth access token
 * issued by this server. With no token configured nobody gets in.
 */
public class McpTokenFilter extends OncePerRequestFilter {

    public static final String PATH = "/mcp";
    private static final String BEARER = "Bearer ";
    private static final int MAX_TOKEN_LENGTH = 4096;

    private final String accessToken;
    private final OAuthTokens oauth;
    private final PublicUrl publicUrl;
    private final UserService users;

    public McpTokenFilter(String accessToken, OAuthTokens oauth, PublicUrl publicUrl, UserService users) {
        this.accessToken = accessToken;
        this.oauth = oauth;
        this.publicUrl = publicUrl;
        this.users = users;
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
            if (!token.isEmpty() && token.length() <= MAX_TOKEN_LENGTH) {
                McpPrincipal principal = principalFor(token, request);
                if (principal != null) {
                    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                            principal, null, List.of(new SimpleGrantedAuthority("ROLE_MCP"))));
                }
            }
        }
        chain.doFilter(request, response);
    }

    /**
     * Null when the token is not valid. The static token belongs to the owner. An OAuth token belongs to the person who
     * approved it (older ones, made before there were several people, to the owner) and stops working if they are disabled.
     */
    private McpPrincipal principalFor(String token, HttpServletRequest request) {
        if (token.startsWith(OAuthTokens.PREFIX)) {
            JsonNode claims = oauth.verify(token, OAuthTokens.ACCESS);
            if (claims == null || !(publicUrl.base(request) + PATH).equals(OAuthTokens.text(claims, "aud"))) {
                return null;
            }
            long userId = claims.path("uid").isIntegralNumber() ? claims.path("uid").asLong() : UserService.OWNER_ID;
            return users.isActive(userId) ? new McpPrincipal(userId, claims.path("w").asBoolean(false)) : null;
        }
        return Hashing.secretsMatch(token, accessToken) ? new McpPrincipal(UserService.OWNER_ID, true) : null;
    }
}
