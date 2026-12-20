package com.personal.finance.oauth;

import com.personal.finance.config.AppProperties;
import com.personal.finance.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A small OAuth 2.1 authorization server so chatbot apps that only support OAuth (Claude, ChatGPT) can connect to /mcp.
 * Clients register themselves (RFC 7591), the owner approves on a page protected by the dashboard login, and the app
 * gets short-lived access tokens with PKCE. Everything is signed, nothing is stored (see {@link OAuthTokens}).
 */
@RestController
public class OAuthController {

    public static final String SCOPE_READ = "mcp:read";
    public static final String SCOPE_WRITE = "mcp:write";

    private static final Logger log = LoggerFactory.getLogger(OAuthController.class);
    private static final Duration CODE_TTL = Duration.ofMinutes(5);
    private static final Duration ACCESS_TTL = Duration.ofHours(1);
    private static final Duration REFRESH_TTL = Duration.ofDays(30);
    private static final Duration CLIENT_TTL = Duration.ofDays(730);
    private static final int MAX_REDIRECTS = 20;
    private static final String FORM_CSP = "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'; "
            + "form-action 'self' https: http://localhost:* http://127.0.0.1:*";

    private final OAuthTokens tokens;
    private final PublicUrl publicUrl;
    private final AppProperties properties;
    private final UserService users;
    private final JsonMapper mapper;
    private final Clock clock;
    private final ConcurrentHashMap<String, Long> usedCodes = new ConcurrentHashMap<>();

    public OAuthController(OAuthTokens tokens, PublicUrl publicUrl, AppProperties properties, UserService users,
                           JsonMapper mapper, Clock clock) {
        this.tokens = tokens;
        this.publicUrl = publicUrl;
        this.properties = properties;
        this.users = users;
        this.mapper = mapper;
        this.clock = clock;
    }

    private boolean available() {
        return tokens.enabled();
    }

    private boolean writesOffered() {
        return properties.mcp() == null || properties.mcp().writes();
    }

    // ---------------------------------------------------------------- metadata

    @GetMapping({"/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp"})
    public ResponseEntity<String> protectedResource(HttpServletRequest request) {
        if (!available()) {
            return ResponseEntity.notFound().build();
        }
        String base = publicUrl.base(request);
        ObjectNode out = mapper.createObjectNode();
        out.put("resource", base + "/mcp");
        out.putArray("authorization_servers").add(base);
        out.putArray("bearer_methods_supported").add("header");
        out.putArray("scopes_supported").add(SCOPE_READ).add(SCOPE_WRITE);
        return json(HttpStatus.OK, out);
    }

    @GetMapping("/.well-known/oauth-authorization-server")
    public ResponseEntity<String> authorizationServer(HttpServletRequest request) {
        if (!available()) {
            return ResponseEntity.notFound().build();
        }
        String base = publicUrl.base(request);
        ObjectNode out = mapper.createObjectNode();
        out.put("issuer", base);
        out.put("authorization_endpoint", base + "/oauth/authorize");
        out.put("token_endpoint", base + "/oauth/token");
        out.put("registration_endpoint", base + "/oauth/register");
        out.putArray("response_types_supported").add("code");
        out.putArray("grant_types_supported").add("authorization_code").add("refresh_token");
        out.putArray("code_challenge_methods_supported").add("S256");
        out.putArray("token_endpoint_auth_methods_supported").add("none");
        if (staticClientOffered()) {
            ((ArrayNode) out.get("token_endpoint_auth_methods_supported")).add("client_secret_post").add("client_secret_basic");
        }
        out.putArray("scopes_supported").add(SCOPE_READ).add(SCOPE_WRITE);
        out.put("authorization_response_iss_parameter_supported", true);
        return json(HttpStatus.OK, out);
    }

    // ---------------------------------------------------------------- dynamic client registration

    @PostMapping("/oauth/register")
    public ResponseEntity<String> register(@RequestBody String body) {
        if (!available()) {
            return ResponseEntity.notFound().build();
        }
        JsonNode in;
        try {
            in = mapper.readTree(body);
        } catch (RuntimeException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_client_metadata", "Body must be JSON");
        }
        JsonNode uris = in.get("redirect_uris");
        if (uris == null || !uris.isArray() || uris.isEmpty() || uris.size() > MAX_REDIRECTS) {
            return error(HttpStatus.BAD_REQUEST, "invalid_redirect_uri", "Give 1 to " + MAX_REDIRECTS + " redirect_uris");
        }
        List<String> redirects = new java.util.ArrayList<>();
        List<String> ignored = new java.util.ArrayList<>();
        for (JsonNode u : uris) {
            if (u.isString() && acceptableRedirect(u.asString())) {
                redirects.add(u.asString());
            } else {
                ignored.add(u.isString() ? describe(u.asString()) : "(not a string)");
            }
        }
        if (!ignored.isEmpty()) {
            log.warn("oauth register: ignored {} unacceptable redirect address(es): {}", ignored.size(), ignored);
        }
        if (redirects.isEmpty()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_redirect_uri",
                    "Redirect addresses must be https, or http on localhost, without a fragment");
        }
        String name = cleanName(in.get("client_name"));
        String clientId = tokens.issue(OAuthTokens.CLIENT, CLIENT_TTL, Map.of("name", name, "uris", redirects));
        ObjectNode out = mapper.createObjectNode();
        out.put("client_id", clientId);
        out.put("client_id_issued_at", clock.instant().getEpochSecond());
        out.put("client_name", name);
        ArrayNode ru = out.putArray("redirect_uris");
        redirects.forEach(ru::add);
        out.putArray("grant_types").add("authorization_code").add("refresh_token");
        out.putArray("response_types").add("code");
        out.put("token_endpoint_auth_method", "none");
        return json(HttpStatus.CREATED, out);
    }

    private static String cleanName(JsonNode node) {
        String name = node != null && node.isString() ? node.asString().replaceAll("\\p{Cntrl}", " ").trim() : "";
        if (name.isEmpty()) {
            return "An application";
        }
        return name.length() > 80 ? name.substring(0, 80) : name;
    }

    /** Scheme and host only, so a rejected address can be diagnosed from the logs without logging query strings. */
    private static String describe(String uri) {
        try {
            URI u = new URI(uri);
            return u.getScheme() + "://" + u.getHost() + " (" + uri.length() + " chars" + (u.getFragment() != null ? ", fragment" : "") + ")";
        } catch (java.net.URISyntaxException e) {
            return "(unparseable, " + uri.length() + " chars)";
        }
    }

    static boolean acceptableRedirect(String uri) {
        if (uri.length() > 600) {
            return false;
        }
        try {
            URI u = new URI(uri);
            if (u.getHost() == null || u.getFragment() != null || u.getUserInfo() != null || u.getScheme() == null) {
                return false;
            }
            String host = u.getHost().toLowerCase(java.util.Locale.ROOT);
            boolean loopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
            return u.getScheme().equalsIgnoreCase("https") || (u.getScheme().equalsIgnoreCase("http") && loopback);
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- authorization (consent)

    private record AuthRequest(String clientId, String clientName, String redirectUri, String challenge, String state,
                               String scope, String resource) {
    }

    /** The request cannot be trusted enough to send the user back to the client; show a message instead. */
    private static final class PageError extends RuntimeException {
        PageError(String message) {
            super(message);
        }
    }

    /** The client and redirect address are genuine, so the problem is reported back to the client. */
    private static final class RedirectError extends RuntimeException {
        final String redirectUri;
        final String state;
        final String code;

        RedirectError(String redirectUri, String state, String code, String description) {
            super(description);
            this.redirectUri = redirectUri;
            this.state = state;
            this.code = code;
        }
    }

    private AuthRequest parse(Map<String, String> p, String base) {
        String clientId = p.get("client_id");
        String redirect = p.get("redirect_uri");
        String clientName;
        boolean preRegistered = isStaticClient(clientId);
        if (preRegistered) {
            if (!staticRedirectAllowed(redirect)) {
                log.warn("oauth authorize: redirect address not allowed for the pre-registered client: {}", redirect == null ? null : describe(redirect));
                throw new PageError("The return address is not allowed for this client. Set OAUTH_REDIRECT_URIS to the address the app shows under \"Copy redirect URI\".");
            }
            clientName = "Your chatbot app (" + describe(redirect).replaceAll(" \\(.*", "") + ")";
        } else {
            JsonNode client = tokens.verify(clientId, OAuthTokens.CLIENT);
            if (client == null) {
                throw new PageError("This application is not registered with the server. Remove the connector and add it again.");
            }
            boolean registered = false;
            JsonNode uris = client.get("uris");
            if (redirect != null && uris != null && uris.isArray()) {
                for (JsonNode u : uris) {
                    registered |= u.isString() && u.asString().equals(redirect);
                }
            }
            if (!registered) {
                throw new PageError("The return address does not match the one this application registered.");
            }
            clientName = OAuthTokens.text(client, "name");
        }
        String state = p.get("state");
        if (!"code".equals(p.get("response_type"))) {
            throw new RedirectError(redirect, state, "unsupported_response_type", "Only response_type=code is supported");
        }
        String challenge = p.get("code_challenge");
        if (preRegistered && (challenge == null || challenge.isBlank())) {
            challenge = "";
        } else if (challenge == null || !challenge.matches("[A-Za-z0-9_-]{43}") || !"S256".equals(p.get("code_challenge_method"))) {
            throw new RedirectError(redirect, state, "invalid_request", "PKCE with code_challenge_method=S256 is required");
        }
        String resource = p.get("resource");
        if (resource != null && !resource.isBlank() && !resource.equals(base) && !resource.equals(base + "/mcp")) {
            throw new RedirectError(redirect, state, "invalid_target", "Unknown resource");
        }
        return new AuthRequest(clientId, clientName, redirect, challenge, state, p.get("scope"), resource);
    }

    // ---------------------------------------------------------------- pre-registered client (client ID and secret)

    private boolean staticClientOffered() {
        return properties.mcp() != null && properties.mcp().staticClientConfigured();
    }

    private static boolean sameText(String a, String b) {
        return a != null && b != null
                && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private boolean isStaticClient(String clientId) {
        return staticClientOffered() && sameText(clientId, properties.mcp().oauthClientId());
    }

    private boolean staticRedirectAllowed(String redirect) {
        if (redirect == null || !acceptableRedirect(redirect)) {
            return false;
        }
        List<String> configured = properties.mcp().staticRedirects();
        if (!configured.isEmpty()) {
            return configured.contains(redirect);
        }
        URI u = URI.create(redirect);
        String host = u.getHost().toLowerCase(java.util.Locale.ROOT);
        return "https".equalsIgnoreCase(u.getScheme()) && (host.equals("google.com") || host.endsWith(".google.com"));
    }

    /** Client ID and secret from the form body or an HTTP Basic header. */
    private static String[] clientCredentials(Map<String, String> form, HttpServletRequest request) {
        String id = form.get("client_id");
        String secret = form.get("client_secret");
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                String decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                if (colon > 0) {
                    id = java.net.URLDecoder.decode(decoded.substring(0, colon), StandardCharsets.UTF_8);
                    secret = java.net.URLDecoder.decode(decoded.substring(colon + 1), StandardCharsets.UTF_8);
                }
            } catch (IllegalArgumentException ignored) {
                // a malformed header is treated as no credentials
            }
        }
        return new String[] {id, secret};
    }

    @GetMapping("/oauth/authorize")
    public ResponseEntity<String> authorizeForm(@RequestParam Map<String, String> p, HttpServletRequest request) {
        if (!available()) {
            return ResponseEntity.notFound().build();
        }
        try {
            return html(HttpStatus.OK, consentPage(parse(p, publicUrl.base(request)), null));
        } catch (PageError e) {
            return html(HttpStatus.BAD_REQUEST, messagePage(e.getMessage()));
        } catch (RedirectError e) {
            return redirect(e.redirectUri, e.state, publicUrl.base(request), "error", e.code, e.getMessage());
        }
    }

    @PostMapping("/oauth/authorize")
    public ResponseEntity<String> authorizeSubmit(@RequestParam Map<String, String> p, HttpServletRequest request) {
        if (!available()) {
            return ResponseEntity.notFound().build();
        }
        String base = publicUrl.base(request);
        AuthRequest req;
        try {
            req = parse(p, base);
        } catch (PageError e) {
            return html(HttpStatus.BAD_REQUEST, messagePage(e.getMessage()));
        } catch (RedirectError e) {
            return redirect(e.redirectUri, e.state, base, "error", e.code, e.getMessage());
        }
        if ("deny".equals(p.get("decision"))) {
            return redirect(req.redirectUri(), req.state(), base, "error", "access_denied", "The owner declined");
        }
        var person = users.authenticate(p.get("username"), p.get("password"));
        if (person.isEmpty()) {
            log.warn("oauth authorize: wrong credentials for client={}", req.clientName());
            return html(HttpStatus.UNAUTHORIZED, consentPage(req, "Wrong user name or password."));
        }
        boolean writes = writesOffered() && p.get("allow_writes") != null;
        String code = tokens.issue(OAuthTokens.CODE, CODE_TTL, Map.of(
                "cid", OAuthTokens.fingerprint(req.clientId()), "ruri", req.redirectUri(), "cc", req.challenge(),
                "w", writes, "aud", base + "/mcp", "uid", person.get().id()));
        log.info("oauth authorize approved client={} writes={}", req.clientName(), writes);
        return redirect(req.redirectUri(), req.state(), base, "code", code, null);
    }

    private ResponseEntity<String> redirect(String redirectUri, String state, String base, String key, String value, String description) {
        StringBuilder url = new StringBuilder(redirectUri).append(redirectUri.contains("?") ? '&' : '?')
                .append(key).append('=').append(enc(value));
        if (description != null) {
            url.append("&error_description=").append(enc(description));
        }
        if (state != null) {
            url.append("&state=").append(enc(state));
        }
        url.append("&iss=").append(enc(base));
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, url.toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store").header("Referrer-Policy", "no-referrer").build();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String consentPage(AuthRequest req, String problem) {
        String host = URI.create(req.redirectUri()).getHost();
        boolean writeRequested = req.scope() != null && req.scope().contains(SCOPE_WRITE);
        StringBuilder b = new StringBuilder();
        b.append("<h1>Connect to your finance data</h1>");
        b.append("<p><strong>").append(esc(req.clientName())).append("</strong> wants to read your transactions, summaries and money profile.</p>");
        b.append("<p class=\"small\">After you approve it, you will be sent back to <strong>").append(esc(host)).append("</strong>.</p>");
        if (problem != null) {
            b.append("<p class=\"error\">").append(esc(problem)).append("</p>");
        }
        b.append("<form method=\"post\" action=\"/oauth/authorize\">");
        hidden(b, "response_type", "code");
        hidden(b, "client_id", req.clientId());
        hidden(b, "redirect_uri", req.redirectUri());
        hidden(b, "code_challenge", req.challenge());
        hidden(b, "code_challenge_method", "S256");
        hidden(b, "state", req.state());
        hidden(b, "scope", req.scope());
        hidden(b, "resource", req.resource());
        b.append("<label>User name<input name=\"username\" autocomplete=\"username\" required></label>");
        b.append("<label>Password<input name=\"password\" type=\"password\" autocomplete=\"current-password\" required></label>");
        if (writesOffered()) {
            b.append("<label class=\"check\"><input type=\"checkbox\" name=\"allow_writes\" checked> Also allow it to change categories, descriptions and splits")
                    .append(writeRequested ? " (requested)" : "").append("</label>");
        }
        b.append("<div class=\"row\"><button name=\"decision\" value=\"approve\">Allow</button>");
        b.append("<button class=\"deny\" name=\"decision\" value=\"deny\" formnovalidate>Deny</button></div>");
        b.append("</form>");
        return page(b.toString());
    }

    private static void hidden(StringBuilder b, String name, String value) {
        if (value != null) {
            b.append("<input type=\"hidden\" name=\"").append(name).append("\" value=\"").append(esc(value)).append("\">");
        }
    }

    private static String messagePage(String message) {
        return page("<h1>Cannot continue</h1><p>" + esc(message) + "</p>");
    }

    private static String page(String body) {
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Finance Aggregator</title><style>"
                + "body{font:16px system-ui,sans-serif;background:#0f172a;color:#e2e8f0;margin:0;display:grid;place-items:center;min-height:100vh}"
                + "main{background:#1e293b;padding:28px;border-radius:12px;max-width:420px;width:calc(100% - 32px)}"
                + "h1{font-size:20px;margin:0 0 12px}label{display:block;margin:12px 0}input:not([type=checkbox]){display:block;width:100%;box-sizing:border-box;"
                + "margin-top:4px;padding:10px;border-radius:8px;border:1px solid #475569;background:#0f172a;color:inherit}"
                + ".check{display:flex;gap:8px;align-items:center}.row{display:flex;gap:12px;margin-top:16px}button{flex:1;padding:12px;border:0;border-radius:8px;"
                + "background:#22c55e;color:#052e16;font-weight:600;cursor:pointer}.deny{background:#475569;color:#e2e8f0}.small{color:#94a3b8;font-size:14px}"
                + ".error{color:#fca5a5}</style></head><body><main>" + body + "</main></body></html>";
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    private ResponseEntity<String> html(HttpStatus status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_HTML).header("Content-Security-Policy", FORM_CSP)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").header("Referrer-Policy", "no-referrer").body(body);
    }

    // ---------------------------------------------------------------- token endpoint

    @PostMapping("/oauth/token")
    public ResponseEntity<String> token(@RequestParam Map<String, String> form, HttpServletRequest request) {
        if (!available()) {
            return ResponseEntity.notFound().build();
        }
        String grant = form.get("grant_type");
        if ("authorization_code".equals(grant)) {
            return exchangeCode(form, publicUrl.base(request), request);
        }
        if ("refresh_token".equals(grant)) {
            return refresh(form, request);
        }
        return tokenError("unsupported_grant_type", "Use authorization_code or refresh_token");
    }

    /** The pre-registered client must prove itself with its secret; registered public clients rely on PKCE. */
    private boolean clientAccepted(String clientId, String secret) {
        if (isStaticClient(clientId)) {
            return sameText(secret, properties.mcp().oauthClientSecret());
        }
        return tokens.verify(clientId, OAuthTokens.CLIENT) != null;
    }

    private ResponseEntity<String> exchangeCode(Map<String, String> form, String base, HttpServletRequest request) {
        String[] credentials = clientCredentials(form, request);
        String clientId = credentials[0];
        if (!clientAccepted(clientId, credentials[1])) {
            return tokenError("invalid_client", "Unknown client or wrong secret");
        }
        JsonNode code = tokens.verify(form.get("code"), OAuthTokens.CODE);
        if (code == null || !OAuthTokens.fingerprint(clientId).equals(OAuthTokens.text(code, "cid"))
                || !String.valueOf(form.get("redirect_uri")).equals(OAuthTokens.text(code, "ruri"))
                || !(base + "/mcp").equals(OAuthTokens.text(code, "aud"))) {
            return tokenError("invalid_grant", "The code is invalid or expired");
        }
        String challenge = OAuthTokens.text(code, "cc");
        boolean pkceSkipped = challenge != null && challenge.isEmpty() && isStaticClient(clientId);
        if (!pkceSkipped && !pkceMatches(form.get("code_verifier"), challenge)) {
            return tokenError("invalid_grant", "PKCE verification failed");
        }
        if (!markUsed(code)) {
            return tokenError("invalid_grant", "The code was already used");
        }
        return issueTokens(clientId, code.path("w").asBoolean(false), base + "/mcp", code.path("uid").asLong(UserService.OWNER_ID));
    }

    private ResponseEntity<String> refresh(Map<String, String> form, HttpServletRequest request) {
        String[] credentials = clientCredentials(form, request);
        String clientId = credentials[0];
        if (isStaticClient(clientId) && !clientAccepted(clientId, credentials[1])) {
            return tokenError("invalid_client", "Unknown client or wrong secret");
        }
        JsonNode refresh = tokens.verify(form.get("refresh_token"), OAuthTokens.REFRESH);
        if (refresh == null || clientId == null || !OAuthTokens.fingerprint(clientId).equals(OAuthTokens.text(refresh, "cid"))) {
            return tokenError("invalid_grant", "The refresh token is invalid or expired");
        }
        long userId = refresh.path("uid").isIntegralNumber() ? refresh.path("uid").asLong() : UserService.OWNER_ID;
        if (!users.isActive(userId)) {
            return tokenError("invalid_grant", "This person no longer has access");
        }
        return issueTokens(clientId, refresh.path("w").asBoolean(false), OAuthTokens.text(refresh, "aud"), userId);
    }

    private ResponseEntity<String> issueTokens(String clientId, boolean writes, String resource, long userId) {
        Map<String, Object> claims = Map.of("cid", OAuthTokens.fingerprint(clientId), "w", writes, "aud", resource, "uid", userId);
        ObjectNode out = mapper.createObjectNode();
        out.put("access_token", tokens.issue(OAuthTokens.ACCESS, ACCESS_TTL, claims));
        out.put("token_type", "Bearer");
        out.put("expires_in", ACCESS_TTL.toSeconds());
        out.put("refresh_token", tokens.issue(OAuthTokens.REFRESH, REFRESH_TTL, claims));
        out.put("scope", writes ? SCOPE_READ + " " + SCOPE_WRITE : SCOPE_READ);
        return noStore(ResponseEntity.ok()).contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(out));
    }

    private static boolean pkceMatches(String verifier, String challenge) {
        if (verifier == null || challenge == null || !verifier.matches("[A-Za-z0-9._~-]{43,128}")) {
            return false;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            String expected = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), challenge.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    /** A code works once. The record lives only as long as the code could still be valid. */
    private boolean markUsed(JsonNode code) {
        long now = clock.instant().getEpochSecond();
        if (usedCodes.size() > 1000) {
            usedCodes.values().removeIf(exp -> exp <= now);
        }
        return usedCodes.putIfAbsent(OAuthTokens.text(code, "jti"), code.path("exp").asLong()) == null;
    }

    private ResponseEntity<String> tokenError(String code, String description) {
        ObjectNode out = mapper.createObjectNode();
        out.put("error", code);
        out.put("error_description", description);
        return noStore(ResponseEntity.status(HttpStatus.BAD_REQUEST)).contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(out));
    }

    private ResponseEntity<String> error(HttpStatus status, String code, String description) {
        ObjectNode out = mapper.createObjectNode();
        out.put("error", code);
        out.put("error_description", description);
        return json(status, out);
    }

    private static ResponseEntity.BodyBuilder noStore(ResponseEntity.BodyBuilder builder) {
        return builder.header(HttpHeaders.CACHE_CONTROL, "no-store").header(HttpHeaders.PRAGMA, "no-cache");
    }

    private ResponseEntity<String> json(HttpStatus status, JsonNode body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body));
    }
}
