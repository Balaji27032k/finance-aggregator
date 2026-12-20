package com.personal.finance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OAuthFlowTest extends AdminTestBase {

    private static final String REDIRECT = "https://claude.ai/api/mcp/auth_callback";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";

    @Autowired
    JsonMapper json;

    private static String challenge(String verifier) throws Exception {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    private String register() throws Exception {
        String body = mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"redirect_uris\":[\"" + REDIRECT + "\"],\"client_name\":\"Test Chatbot\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token_endpoint_auth_method").value("none"))
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("client_id").asString();
    }

    private MockHttpServletRequestBuilder authorize(MockHttpServletRequestBuilder request, String clientId) throws Exception {
        return request.param("response_type", "code").param("client_id", clientId).param("redirect_uri", REDIRECT)
                .param("code_challenge", challenge(VERIFIER)).param("code_challenge_method", "S256").param("state", "xyz")
                .param("resource", "http://localhost/mcp");
    }

    private String approve(String clientId, boolean allowWrites) throws Exception {
        MockHttpServletRequestBuilder request = authorize(post("/oauth/authorize"), clientId)
                .param("username", ADMIN_USER).param("password", ADMIN_PASSWORD).param("decision", "approve");
        if (allowWrites) {
            request.param("allow_writes", "on");
        }
        String location = mvc.perform(request).andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith(REDIRECT + "?code=").contains("state=xyz").contains("iss=http%3A%2F%2Flocalhost");
        Matcher m = Pattern.compile("[?&]code=([^&]+)").matcher(location);
        assertThat(m.find()).isTrue();
        return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
    }

    private MockHttpServletRequestBuilder tokenRequest(String grant) {
        return post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("grant_type", grant);
    }

    private JsonNode exchange(String clientId, String code) throws Exception {
        String body = mvc.perform(tokenRequest("authorization_code").param("client_id", clientId).param("code", code)
                        .param("redirect_uri", REDIRECT).param("code_verifier", VERIFIER))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    private JsonNode mcp(String accessToken, String method, String params) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", "Bearer " + accessToken).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    @Test
    void metadataPointsClientsAtTheEndpoints() throws Exception {
        mvc.perform(get("/.well-known/oauth-protected-resource"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resource").value("http://localhost/mcp"))
                .andExpect(jsonPath("$.authorization_servers[0]").value("http://localhost"));
        mvc.perform(get("/.well-known/oauth-protected-resource/mcp")).andExpect(status().isOk());
        mvc.perform(get("/.well-known/oauth-authorization-server"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorization_endpoint").value("http://localhost/oauth/authorize"))
                .andExpect(jsonPath("$.token_endpoint").value("http://localhost/oauth/token"))
                .andExpect(jsonPath("$.registration_endpoint").value("http://localhost/oauth/register"))
                .andExpect(jsonPath("$.code_challenge_methods_supported[0]").value("S256"));
    }

    @Test
    void registrationOnlyAcceptsSafeRedirectAddresses() throws Exception {
        for (String bad : new String[] {"http://evil.example/cb", "javascript:alert(1)", "https://x.example/cb#frag", "ftp://x.example/cb"}) {
            mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON).content("{\"redirect_uris\":[\"" + bad + "\"]}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_redirect_uri"));
        }
        mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());
        mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON).content("{\"redirect_uris\":[\"http://localhost:8123/cb\"]}"))
                .andExpect(status().isCreated());
    }

    @Test
    void registrationKeepsGoodAddressesWhenAnAppAlsoListsUnusableOnes() throws Exception {
        mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"redirect_uris\":[\"com.example.app:/cb\",\"https://chat.example/cb\",\"http://evil.example/cb\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.redirect_uris.length()").value(1))
                .andExpect(jsonPath("$.redirect_uris[0]").value("https://chat.example/cb"));
    }

    @Test
    void theOwnerApprovesAndTheChatbotGetsWorkingTokens() throws Exception {
        String clientId = register();

        mvc.perform(authorize(get("/oauth/authorize"), clientId))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Test Chatbot")))
                .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("form-action 'self' https:")));

        mvc.perform(authorize(post("/oauth/authorize"), clientId).param("username", ADMIN_USER).param("password", "wrong")
                        .param("decision", "approve"))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist("Location"));

        JsonNode tokens = exchange(clientId, approve(clientId, true));
        assertThat(tokens.get("token_type").asString()).isEqualTo("Bearer");
        assertThat(tokens.get("scope").asString()).isEqualTo("mcp:read mcp:write");
        String access = tokens.get("access_token").asString();
        assertThat(mcp(access, "tools/list", "{}").toString()).contains("search_transactions").contains("label_transaction");

        JsonNode refreshed = json.readTree(mvc.perform(tokenRequest("refresh_token").param("client_id", clientId)
                        .param("refresh_token", tokens.get("refresh_token").asString()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(mcp(refreshed.get("access_token").asString(), "tools/list", "{}").toString()).contains("search_transactions");
    }

    @Test
    void aGrantWithoutChangesCannotChangeAnything() throws Exception {
        String clientId = register();
        String access = exchange(clientId, approve(clientId, false)).get("access_token").asString();
        assertThat(mcp(access, "tools/list", "{}").toString()).contains("\"name\":\"search_transactions\"").doesNotContain("\"name\":\"label_transaction\"")
                .doesNotContain("\"name\":\"split_transaction\"");
        JsonNode result = mcp(access, "tools/call", "{\"name\":\"label_transaction\",\"arguments\":{\"groupId\":1,\"category\":\"Other\"}}").get("result");
        assertThat(result.get("isError").asBoolean()).isTrue();
    }

    @Test
    void aCodeWorksOnceAndOnlyWithTheRightVerifierAndRedirect() throws Exception {
        String clientId = register();
        String code = approve(clientId, true);

        mvc.perform(tokenRequest("authorization_code").param("client_id", clientId).param("code", code)
                        .param("redirect_uri", REDIRECT).param("code_verifier", "x".repeat(43)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_grant"));
        mvc.perform(tokenRequest("authorization_code").param("client_id", clientId).param("code", code)
                        .param("redirect_uri", "https://claude.ai/other").param("code_verifier", VERIFIER))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_grant"));

        exchange(clientId, code);
        mvc.perform(tokenRequest("authorization_code").param("client_id", clientId).param("code", code)
                        .param("redirect_uri", REDIRECT).param("code_verifier", VERIFIER))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_grant"));
    }

    @Test
    void badAuthorizeRequestsNeverRedirectToAnUnregisteredAddress() throws Exception {
        String clientId = register();
        mvc.perform(get("/oauth/authorize").param("response_type", "code").param("client_id", clientId)
                        .param("redirect_uri", "https://evil.example/cb").param("code_challenge", challenge(VERIFIER))
                        .param("code_challenge_method", "S256").param("state", "xyz"))
                .andExpect(status().isBadRequest()).andExpect(header().doesNotExist("Location"));
        mvc.perform(authorize(get("/oauth/authorize"), "not-a-client"))
                .andExpect(status().isBadRequest()).andExpect(header().doesNotExist("Location"));

        // Problems with a genuine client go back to it.
        mvc.perform(get("/oauth/authorize").param("response_type", "code").param("client_id", clientId).param("redirect_uri", REDIRECT)
                        .param("state", "xyz"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", org.hamcrest.Matchers.containsString("error=invalid_request")));

        mvc.perform(authorize(post("/oauth/authorize"), clientId).param("decision", "deny"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", org.hamcrest.Matchers.containsString("error=access_denied")));
    }

    @Test
    void forgedOrWrongKindOfTokensAreRejected() throws Exception {
        String clientId = register();
        String access = exchange(clientId, approve(clientId, true)).get("access_token").asString();
        String ping = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";

        String tampered = access.substring(0, access.length() - 2) + (access.endsWith("AA") ? "BB" : "AA");
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + tampered).contentType(MediaType.APPLICATION_JSON).content(ping))
                .andExpect(status().isUnauthorized());
        // A registration or refresh token is not an access token, and an access token opens nothing but /mcp.
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + clientId).contentType(MediaType.APPLICATION_JSON).content(ping))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/summary").header("Authorization", "Bearer " + access)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/transactions").header("Authorization", "Bearer " + access)).andExpect(status().isUnauthorized());
    }
}
