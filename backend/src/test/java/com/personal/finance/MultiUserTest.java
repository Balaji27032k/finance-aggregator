package com.personal.finance;

import static com.personal.finance.TestSupport.event;
import static com.personal.finance.TestSupport.ingest;
import static com.personal.finance.TestSupport.register;
import static com.personal.finance.TestSupport.registerWith;
import static com.personal.finance.TestSupport.uniqueSourceId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.personal.finance.TestSupport.Device;
import jakarta.servlet.http.Cookie;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Several people on one server: nobody can see or change anyone else's data, on any surface. */
class MultiUserTest extends AdminTestBase {

    private static final String OWNER_TOKEN = "Bearer test-mcp-access-token-0123456789abcdef";
    private static final String RANGE = "from=2026-10-01&to=2026-11-30";
    private static final String CALLBACK = "https://claude.ai/api/mcp/auth_callback";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";

    @Autowired
    JsonMapper json;

    record Person(long id, String username, String password, String pairingCode) {
    }

    private Person addPerson(Cookie owner) throws Exception {
        String username = "zz-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode created = json.readTree(mvc.perform(post("/api/admin/people").cookie(owner).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"displayName\":\"Test Person\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        return new Person(created.get("user").get("id").asLong(), username, created.get("temporaryPassword").asString(),
                created.get("pairingCode").asString());
    }

    private Cookie signInAs(String username, String password) throws Exception {
        String header = loginSetCookie(username, password);
        assertThat(header).as("login for " + username).isNotNull();
        String pair = header.substring(0, header.indexOf(';'));
        return new Cookie(com.personal.finance.security.AdminSessionFilter.COOKIE, pair.substring(pair.indexOf('=') + 1));
    }

    private JsonNode fetch(Cookie cookie, String path) throws Exception {
        return json.readTree(mvc.perform(get(path).cookie(cookie))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode mcp(String bearer, String tool, String arguments) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(json.readTree(body).get("result").get("content").get(0).get("text").asString());
    }

    private String oauthTokenFor(Person person) throws Exception {
        String registered = mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"redirect_uris\":[\"" + CALLBACK + "\"],\"client_name\":\"Test Chatbot\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String clientId = json.readTree(registered).get("client_id").asString();
        String challenge = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(VERIFIER.getBytes(StandardCharsets.US_ASCII)));
        String location = mvc.perform(post("/oauth/authorize").param("response_type", "code").param("client_id", clientId)
                        .param("redirect_uri", CALLBACK).param("code_challenge", challenge).param("code_challenge_method", "S256")
                        .param("state", "s").param("username", person.username()).param("password", person.password())
                        .param("decision", "approve").param("allow_writes", "on"))
                .andExpect(status().isFound()).andReturn().getResponse().getHeader(HttpHeaders.LOCATION);
        Matcher m = Pattern.compile("[?&]code=([^&]+)").matcher(location);
        assertThat(m.find()).isTrue();
        String tokens = mvc.perform(post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("grant_type", "authorization_code")
                        .param("client_id", clientId).param("code", URLDecoder.decode(m.group(1), StandardCharsets.UTF_8))
                        .param("redirect_uri", CALLBACK).param("code_verifier", VERIFIER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer " + json.readTree(tokens).get("access_token").asString();
    }

    @Test
    void onlyTheOwnerManagesPeopleAndTheOwnerCannotBeRemoved() throws Exception {
        Cookie owner = signIn();
        Person bela = addPerson(owner);
        Cookie belaCookie = signInAs(bela.username(), bela.password());

        mvc.perform(get("/api/admin/people").cookie(belaCookie)).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/people").cookie(belaCookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"zz-sneaky\",\"displayName\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/people/" + bela.id() + "/disable").cookie(belaCookie)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/people").cookie(owner)).andExpect(status().isOk());

        // The owner cannot be disabled or reset, and names are unique.
        mvc.perform(post("/api/admin/people/1/disable").cookie(owner)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/people/1/reset-password").cookie(owner)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/people").cookie(owner).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + bela.username().toUpperCase() + "\",\"displayName\":\"Again\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/people").cookie(owner).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"a b\",\"displayName\":\"Bad name\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/me").cookie(belaCookie)).andExpect(jsonPath("$.owner").value(false));
        mvc.perform(get("/api/admin/me").cookie(owner)).andExpect(jsonPath("$.owner").value(true));
    }

    @Test
    void twoPeopleNeverSeeEachOthersTransactionsNotEvenForIdenticalPayments() throws Exception {
        Cookie owner = signIn();
        Person bela = addPerson(owner);
        Cookie belaCookie = signInAs(bela.username(), bela.password());
        Device ownersPhone = register(mvc);
        Device belasPhone = registerWith(mvc, bela.pairingCode());

        // Same reference number, amount and payee: if the two were ever grouped, one would leak into the other.
        mvc.perform(ingest(ownersPhone, event("mu-own", uniqueSourceId(), "1111.11", "ZZ Mu Shared Payee"))).andExpect(status().isOk());
        mvc.perform(ingest(belasPhone, event("mu-bela", uniqueSourceId(), "1111.11", "ZZ Mu Shared Payee"))).andExpect(status().isOk());

        JsonNode ownersList = fetch(owner, "/api/admin/transactions?" + RANGE + "&q=zz mu shared");
        JsonNode belasList = fetch(belaCookie, "/api/admin/transactions?" + RANGE + "&q=zz mu shared");
        assertThat(ownersList.get("total").asInt()).isEqualTo(1);
        assertThat(belasList.get("total").asInt()).isEqualTo(1);
        assertThat(ownersList.get("items").get(0).get("groupId").asLong()).isNotEqualTo(belasList.get("items").get(0).get("groupId").asLong());
        assertThat(ownersList.get("items").get(0).get("sources").size()).isEqualTo(1);

        // The phone API is limited the same way: a phone only ever gets its own person's transactions.
        for (Device phone : new Device[] {ownersPhone, belasPhone}) {
            JsonNode own = json.readTree(mvc.perform(get("/api/v1/transactions").header("Authorization", phone.bearer()))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            int shared = 0;
            for (JsonNode t : own) {
                shared += "ZZ Mu Shared Payee".equals(t.get("counterparty").asString()) ? 1 : 0;
            }
            assertThat(shared).isEqualTo(1);
        }

        // Her totals contain only her own payment.
        JsonNode belasTotals = fetch(belaCookie, "/api/admin/summary?" + RANGE).get("totals");
        assertThat(belasTotals.get("spend").decimalValue()).isEqualByComparingTo("1111.11");
        assertThat(belasTotals.get("count").asInt()).isEqualTo(1);
        assertThat(fetch(belaCookie, "/api/admin/health").get("transactions").asInt()).isEqualTo(1);

        // Labels cannot cross over either: her phone cannot label his event, and her dashboard cannot reach his group.
        mvc.perform(post("/api/v1/transactions/labels").header("Authorization", belasPhone.bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"labels\":[{\"localEventId\":\"mu-own\",\"category\":\"Hacked\",\"label\":null}]}"))
                .andExpect(jsonPath("$.updated").value(0)).andExpect(jsonPath("$.missing[0]").value("mu-own"));
        assertThat(fetch(owner, "/api/admin/transactions?" + RANGE + "&q=zz mu shared").get("items").get(0).get("category").asString())
                .isNotEqualTo("Hacked");
    }

    @Test
    void profilesAndAccountsAreSeparate() throws Exception {
        Cookie owner = signIn();
        Person bela = addPerson(owner);
        Cookie belaCookie = signInAs(bela.username(), bela.password());
        Device ownersPhone = register(mvc);
        Device belasPhone = registerWith(mvc, bela.pairingCode());

        mvc.perform(put("/api/v1/profile").header("Authorization", ownersPhone.bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Zz Owner Name\",\"monthlyIncome\":123456,\"notes\":\"owner private note\"}"))
                .andExpect(status().isOk());

        // A brand new person starts with an empty profile, on the phone and on the dashboard.
        mvc.perform(get("/api/v1/profile").header("Authorization", belasPhone.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").doesNotExist()).andExpect(jsonPath("$.notes").doesNotExist());
        mvc.perform(get("/api/admin/profile").cookie(belaCookie)).andExpect(jsonPath("$.monthlyIncome").doesNotExist());
        mvc.perform(put("/api/v1/profile").header("Authorization", belasPhone.bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Zz Bela\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/profile").header("Authorization", ownersPhone.bearer())).andExpect(jsonPath("$.name").value("Zz Owner Name"));

        // Accounts entered by hand are private too, and one person cannot touch another's by id.
        JsonNode ownersWorth = json.readTree(mvc.perform(post("/api/admin/accounts").cookie(owner).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ZZ Mu Post Office\",\"kind\":\"POST_OFFICE_SAVINGS\",\"balance\":9000}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        long ownersAccountId = 0;
        for (JsonNode line : ownersWorth.get("accounts")) {
            if ("ZZ Mu Post Office".equals(line.get("name").asString())) {
                ownersAccountId = line.get("id").asLong();
            }
        }
        assertThat(ownersAccountId).isPositive();
        assertThat(fetch(belaCookie, "/api/admin/networth").get("accounts").toString()).doesNotContain("ZZ Mu Post Office");
        mvc.perform(post("/api/admin/accounts/" + ownersAccountId + "/balance").cookie(belaCookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"balance\":1}"))
                .andExpect(status().isNotFound());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/admin/accounts/" + ownersAccountId).cookie(belaCookie))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/admin/accounts").cookie(belaCookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ZZ Mu Post Office\",\"kind\":\"CASH\",\"balance\":5}"))
                .andExpect(status().isCreated());
        assertThat(fetch(owner, "/api/admin/networth").get("accounts").toString()).contains("9000");
    }

    @Test
    void chatbotConnectionsAndAskAreLimitedToTheirOwnPerson() throws Exception {
        Cookie owner = signIn();
        Person bela = addPerson(owner);
        Device ownersPhone = register(mvc);
        Device belasPhone = registerWith(mvc, bela.pairingCode());
        mvc.perform(ingest(ownersPhone, event("mu-z", uniqueSourceId(), "313.00", "ZZ Mu Zebra Stores"))).andExpect(status().isOk());
        mvc.perform(ingest(belasPhone, event("mu-y", uniqueSourceId(), "717.00", "ZZ Mu Yak Traders"))).andExpect(status().isOk());

        String belasBearer = oauthTokenFor(bela);
        String range = "\"from\":\"2026-10-01\",\"to\":\"2026-11-30\",\"query\":\"zz mu\"";
        JsonNode ownersView = mcp(OWNER_TOKEN, "search_transactions", "{" + range + "}");
        JsonNode belasView = mcp(belasBearer, "search_transactions", "{" + range + "}");
        assertThat(ownersView.toString()).contains("ZZ Mu Zebra Stores").doesNotContain("ZZ Mu Yak Traders");
        assertThat(belasView.toString()).contains("ZZ Mu Yak Traders").doesNotContain("ZZ Mu Zebra Stores");
        assertThat(mcp(belasBearer, "export_transactions", "{" + range + "}").toString()).doesNotContain("Zebra");

        // She cannot label his transaction by guessing its id, and her chatbot sees her own empty profile.
        long ownersGroup = ownersView.get("items").get(0).get("groupId").asLong();
        String attempt = mvc.perform(post("/mcp").header("Authorization", belasBearer).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"label_transaction\",\"arguments\":{\"groupId\":"
                                + ownersGroup + ",\"category\":\"Hacked\"}}}"))
                .andReturn().getResponse().getContentAsString();
        assertThat(attempt).contains("\"isError\":true").contains("No transaction");
        assertThat(mcp(belasBearer, "get_money_profile", "{}").toString()).doesNotContain("monthlyIncome\":1");

        // The phone's Ask feature only reasons over the person's own payments.
        String ask = "{\"question\":\"how much did I spend on zebra this year\",\"history\":[]}";
        String ownersAnswer = mvc.perform(post("/api/v1/ask").header("Authorization", ownersPhone.bearer()).contentType(MediaType.APPLICATION_JSON).content(ask))
                .andReturn().getResponse().getContentAsString();
        String belasAnswer = mvc.perform(post("/api/v1/ask").header("Authorization", belasPhone.bearer()).contentType(MediaType.APPLICATION_JSON).content(ask))
                .andReturn().getResponse().getContentAsString();
        assertThat(ownersAnswer).contains("313");
        assertThat(belasAnswer).doesNotContain("313");
    }

    @Test
    void pairingCodesDecideWhoseNewPhoneItIs() throws Exception {
        Cookie owner = signIn();
        Person bela = addPerson(owner);
        mvc.perform(post("/api/v1/devices/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pairingCode\":\"definitely-not-a-code\",\"deviceName\":\"x\",\"appVersion\":\"0.1\"}"))
                .andExpect(status().isUnauthorized());

        // A new code replaces the old one at once.
        String fresh = json.readTree(mvc.perform(post("/api/admin/people/" + bela.id() + "/reset-pairing-code").cookie(owner))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("pairingCode").asString();
        assertThat(fresh).isNotEqualTo(bela.pairingCode());
        mvc.perform(post("/api/v1/devices/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pairingCode\":\"" + bela.pairingCode() + "\",\"deviceName\":\"x\",\"appVersion\":\"0.1\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/devices/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pairingCode\":\"" + fresh + "\",\"deviceName\":\"x\",\"appVersion\":\"0.1\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void passwordsCanBeChangedByTheirPersonAndAreCheckedAtSignIn() throws Exception {
        Cookie owner = signIn();
        Person bela = addPerson(owner);
        Cookie belaCookie = signInAs(bela.username(), bela.password());
        mvc.perform(put("/api/admin/me/password").cookie(belaCookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"current\":\"wrong-password-here\",\"next\":\"a-much-better-password\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/me/password").cookie(belaCookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"current\":\"" + bela.password() + "\",\"next\":\"short\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/me/password").cookie(belaCookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"current\":\"" + bela.password() + "\",\"next\":\"a-much-better-password\"}"))
                .andExpect(status().isNoContent());
        assertThat(loginSetCookie(bela.username(), bela.password())).isNull();
        assertThat(loginSetCookie(bela.username(), "a-much-better-password")).isNotNull();
        // The owner's password lives in the server settings, so it cannot be changed here; a wrong user name signs nobody in.
        mvc.perform(put("/api/admin/me/password").cookie(owner).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"current\":\"" + ADMIN_PASSWORD + "\",\"next\":\"a-much-better-password\"}"))
                .andExpect(status().isBadRequest());
        assertThat(loginSetCookie("nobody-here", "whatever-password")).isNull();
    }

    @Test
    void disablingSomeoneEndsEveryWayTheyHadIn() throws Exception {
        Cookie owner = signIn();
        Person bela = addPerson(owner);
        Cookie belaCookie = signInAs(bela.username(), bela.password());
        Device belasPhone = registerWith(mvc, bela.pairingCode());
        String belasBearer = oauthTokenFor(bela);
        mvc.perform(ingest(belasPhone, event("mu-d", uniqueSourceId(), "818.00", "ZZ Mu Disabled Payee"))).andExpect(status().isOk());
        mvc.perform(get("/api/admin/summary?" + RANGE).cookie(belaCookie)).andExpect(status().isOk());

        mvc.perform(post("/api/admin/people/" + bela.id() + "/disable").cookie(owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$.phonesSignedOut").value(1));

        mvc.perform(get("/api/admin/summary?" + RANGE).cookie(belaCookie)).andExpect(status().isUnauthorized());
        assertThat(loginSetCookie(bela.username(), bela.password())).isNull();
        mvc.perform(ingest(belasPhone, event("mu-d2", uniqueSourceId(), "1.00", "ZZ Mu Disabled Payee"))).andExpect(status().isUnauthorized());
        mvc.perform(post("/mcp").header("Authorization", belasBearer).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/devices/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pairingCode\":\"" + bela.pairingCode() + "\",\"deviceName\":\"x\",\"appVersion\":\"0.1\"}"))
                .andExpect(status().isUnauthorized());
        // Her data is kept but is still not the owner's.
        assertThat(fetch(owner, "/api/admin/transactions?" + RANGE + "&q=zz mu disabled").get("total").asInt()).isZero();
    }
}
