package com.personal.finance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Gemini asks for a client ID and secret instead of registering itself. */
@TestPropertySource(properties = {
        "app.mcp.oauth-client-id=finance-gemini",
        "app.mcp.oauth-client-secret=a-long-client-secret-for-tests-123"})
class OAuthStaticClientTest extends AdminTestBase {

    private static final String ID = "finance-gemini";
    private static final String SECRET = "a-long-client-secret-for-tests-123";
    private static final String REDIRECT = "https://gemini.google.com/mcp/oauth/callback";

    @Autowired
    JsonMapper json;

    private MockHttpServletRequestBuilder authorize(MockHttpServletRequestBuilder request, String redirect) {
        return request.param("response_type", "code").param("client_id", ID).param("redirect_uri", redirect).param("state", "s1");
    }

    private String approve() throws Exception {
        String location = mvc.perform(authorize(post("/oauth/authorize"), REDIRECT)
                        .param("username", ADMIN_USER).param("password", ADMIN_PASSWORD).param("decision", "approve"))
                .andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        Matcher m = Pattern.compile("[?&]code=([^&]+)").matcher(location);
        assertThat(location).startsWith(REDIRECT + "?code=");
        assertThat(m.find()).isTrue();
        return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
    }

    @Test
    void metadataOffersClientSecretLogin() throws Exception {
        mvc.perform(get("/.well-known/oauth-authorization-server"))
                .andExpect(jsonPath("$.token_endpoint_auth_methods_supported[1]").value("client_secret_post"));
    }

    @Test
    void theClientIdAndSecretGetTokensWithoutPkce() throws Exception {
        String code = approve();
        String basic = Base64.getEncoder().encodeToString((ID + ":" + SECRET).getBytes(StandardCharsets.UTF_8));
        String body = mvc.perform(post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .header("Authorization", "Basic " + basic).param("grant_type", "authorization_code")
                        .param("code", code).param("redirect_uri", REDIRECT))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode tokens = json.readTree(body);

        mvc.perform(post("/mcp").header("Authorization", "Bearer " + tokens.get("access_token").asString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .andExpect(status().isOk());

        mvc.perform(post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("grant_type", "refresh_token").param("client_id", ID).param("client_secret", SECRET)
                        .param("refresh_token", tokens.get("refresh_token").asString()))
                .andExpect(status().isOk());
    }

    @Test
    void aWrongSecretGetsNothing() throws Exception {
        String code = approve();
        mvc.perform(post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("grant_type", "authorization_code").param("client_id", ID).param("client_secret", "wrong-secret-wrong-secret-1")
                        .param("code", code).param("redirect_uri", REDIRECT))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_client"));
        mvc.perform(post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("grant_type", "authorization_code").param("client_id", ID)
                        .param("code", code).param("redirect_uri", REDIRECT))
                .andExpect(status().isBadRequest());
    }

    @Test
    void onlyGoogleAddressesAreAllowedUntilOthersAreConfigured() throws Exception {
        mvc.perform(authorize(get("/oauth/authorize"), "https://evil.example/cb")).andExpect(status().isBadRequest());
        mvc.perform(authorize(get("/oauth/authorize"), "https://google.com.evil.example/cb")).andExpect(status().isBadRequest());
        mvc.perform(authorize(get("/oauth/authorize"), REDIRECT)).andExpect(status().isOk());
    }
}
