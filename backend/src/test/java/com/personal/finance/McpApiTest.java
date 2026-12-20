package com.personal.finance;

import static com.personal.finance.TestSupport.event;
import static com.personal.finance.TestSupport.ingest;
import static com.personal.finance.TestSupport.register;
import static com.personal.finance.TestSupport.uniqueSourceId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.personal.finance.TestSupport.Device;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class McpApiTest extends AdminTestBase {

    private static final String TOKEN = "Bearer test-mcp-access-token-0123456789abcdef";
    private static final String RANGE = "\"from\":\"2026-10-01\",\"to\":\"2026-11-30\"";

    @Autowired
    JsonMapper json;

    private String rpc(String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}";
    }

    private JsonNode call(String tool, String arguments) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON)
                        .content(rpc("tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("result");
    }

    private JsonNode data(JsonNode result) {
        assertThat(result.get("isError").asBoolean()).as(result.toString()).isFalse();
        return json.readTree(result.get("content").get(0).get("text").asString());
    }

    @Test
    void onlyTheConfiguredTokenGetsIn() throws Exception {
        String ping = rpc("ping", "{}");
        mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON).content(ping))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Bearer resource_metadata=\"http://localhost/.well-known/oauth-protected-resource\"")));
        mvc.perform(post("/mcp").header("Authorization", "Bearer wrong-token-wrong-token-wrong-token-1")
                        .contentType(MediaType.APPLICATION_JSON).content(ping))
                .andExpect(status().isUnauthorized());
        // A phone's own token must not open the chatbot door, and the admin cookie must not either.
        Device device = register(mvc);
        mvc.perform(post("/mcp").header("Authorization", device.bearer()).contentType(MediaType.APPLICATION_JSON).content(ping))
                .andExpect(status().isForbidden());
        mvc.perform(post("/mcp").cookie(signIn()).contentType(MediaType.APPLICATION_JSON).content(ping))
                .andExpect(status().isForbidden());
        mvc.perform(post("/mcp").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON).content(ping))
                .andExpect(status().isOk());
        // The connector token opens nothing else.
        mvc.perform(get("/api/admin/summary").header("Authorization", TOKEN)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/transactions").header("Authorization", TOKEN)).andExpect(status().isUnauthorized());
    }

    @Test
    void handshakeListsTheTools() throws Exception {
        mvc.perform(post("/mcp").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON)
                        .content(rpc("initialize", "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.protocolVersion").value("2025-03-26"))
                .andExpect(jsonPath("$.result.capabilities.tools").exists())
                .andExpect(jsonPath("$.result.serverInfo.name").value("finance-aggregator"));
        mvc.perform(post("/mcp").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted());
        mvc.perform(post("/mcp").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON).content(rpc("tools/list", "{}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.tools[?(@.name=='search_transactions')].annotations.readOnlyHint").value(true))
                .andExpect(jsonPath("$.result.tools[?(@.name=='label_transaction')]").isNotEmpty());
        mvc.perform(post("/mcp").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON).content(rpc("nope", "{}")))
                .andExpect(jsonPath("$.error.code").value(-32601));
        mvc.perform(post("/mcp").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value(-32700));
    }

    @Test
    void aChatbotCanFindAndCorrectATransaction() throws Exception {
        Device device = register(mvc);
        mvc.perform(ingest(device, event("mcp-1", uniqueSourceId(), "300.00", "ZZ Mcp Cafe"))).andExpect(status().isOk());

        JsonNode found = data(call("search_transactions", "{" + RANGE + ",\"query\":\"zz mcp\"}"));
        assertThat(found.get("total").asInt()).isEqualTo(1);
        long groupId = found.get("items").get(0).get("groupId").asLong();
        assertThat(found.get("items").get(0).get("category").asString()).isEqualTo("Food & drinks");

        JsonNode labelled = data(call("label_transaction", "{\"groupId\":" + groupId + ",\"category\":\"Groceries\",\"label\":\"milk run\"}"));
        assertThat(labelled.get("transaction").get("category").asString()).isEqualTo("Groceries");
        assertThat(labelled.get("transaction").get("label").asString()).isEqualTo("milk run");

        // Leaving a field out keeps it; an empty string clears it.
        JsonNode kept = data(call("label_transaction", "{\"groupId\":" + groupId + ",\"label\":\"\"}"));
        assertThat(kept.get("transaction").get("category").asString()).isEqualTo("Groceries");
        assertThat(kept.get("transaction").get("label").isNull()).isTrue();

        JsonNode split = data(call("split_transaction", "{\"groupId\":" + groupId
                + ",\"splits\":[{\"category\":\"Zzcuppa\",\"amount\":100.00},{\"category\":\"Zzbiscuits\",\"name\":\"Rusk\",\"amount\":200.00}]}"));
        assertThat(split.get("transaction").get("splits").size()).isEqualTo(2);

        JsonNode spend = data(call("spend_on", "{\"term\":\"zzbiscuits\"," + RANGE + "}"));
        assertThat(spend.get("total").decimalValue()).isEqualByComparingTo("200");

        JsonNode wrongSum = call("split_transaction", "{\"groupId\":" + groupId
                + ",\"splits\":[{\"category\":\"A\",\"amount\":100.00},{\"category\":\"B\",\"amount\":100.00}]}");
        assertThat(wrongSum.get("isError").asBoolean()).isTrue();
        assertThat(wrongSum.get("content").get(0).get("text").asString()).contains("add up");

        JsonNode cleared = data(call("split_transaction", "{\"groupId\":" + groupId + ",\"splits\":[]}"));
        assertThat(cleared.get("transaction").get("splits").size()).isZero();

        JsonNode missing = call("label_transaction", "{\"groupId\":999999999,\"category\":\"Other\"}");
        assertThat(missing.get("isError").asBoolean()).isTrue();

        assertThat(data(call("list_categories", "{}")).get("builtIn").toString()).contains("Groceries");
        assertThat(data(call("get_summary", "{" + RANGE + "}")).get("totals")).isNotNull();
        assertThat(data(call("get_data_health", "{}")).get("transactions")).isNotNull();
    }

    @Test
    void exportPagesThroughEverythingAcrossLongDateRanges() throws Exception {
        Device device = register(mvc);
        String[] names = {"ZZ Export One", "ZZ Export Two", "ZZ Export Three"};
        String[] amounts = {"11.00", "12.00", "13.00"};
        for (int i = 0; i < names.length; i++) {
            mvc.perform(ingest(device, event("exp-" + i, uniqueSourceId(), amounts[i], names[i]))).andExpect(status().isOk());
        }
        // More than 800 days, so the server has to split it into windows itself.
        String filters = "\"from\":\"2023-01-01\",\"to\":\"2026-12-31\",\"query\":\"zz export\",\"limit\":2";

        JsonNode first = data(call("export_transactions", "{" + filters + "}"));
        assertThat(first.get("total").asInt()).isEqualTo(3);
        assertThat(first.get("rows").size()).isEqualTo(2);
        assertThat(first.get("done").asBoolean()).isFalse();
        assertThat(first.get("columns").toString()).contains("counterparty").contains("amount").contains("direction");
        assertThat(first.get("totalDebit").decimalValue()).isEqualByComparingTo("36");

        // Only the cursor is needed to continue; the filters travel inside it.
        JsonNode second = data(call("export_transactions", "{\"cursor\":\"" + first.get("nextCursor").asString() + "\",\"limit\":2}"));
        assertThat(second.get("rows").size()).isEqualTo(1);
        assertThat(second.get("done").asBoolean()).isTrue();
        assertThat(second.has("nextCursor")).isFalse();

        java.util.Set<Long> ids = new java.util.HashSet<>();
        first.get("rows").forEach(r -> ids.add(r.get(0).asLong()));
        second.get("rows").forEach(r -> ids.add(r.get(0).asLong()));
        assertThat(ids).hasSize(3);
        assertThat(first.get("rows").get(0).get(5).asString()).startsWith("ZZ Export");

        JsonNode badCursor = call("export_transactions", "{\"cursor\":\"not-a-cursor\"}");
        assertThat(badCursor.get("isError").asBoolean()).isTrue();
        // Defaults (earliest data to today) work without any arguments.
        JsonNode defaults = data(call("export_transactions", "{\"limit\":1}"));
        assertThat(defaults.get("returned").asInt()).as(defaults.toString()).isEqualTo(1);
    }

    @Test
    void theServerLearnsHowAPayeeIsLabelledAndHelpsClearTheReviewQueue() throws Exception {
        Device device = register(mvc);
        String[] amounts = {"21.00", "22.00", "23.00", "24.00"};
        for (int i = 0; i < amounts.length; i++) {
            mvc.perform(ingest(device, event("learn-" + i, uniqueSourceId(), amounts[i], "ZZ Mentor Joy"))).andExpect(status().isOk());
        }
        String range = "\"from\":\"2026-10-01\",\"to\":\"2026-11-30\"";

        // Nothing is labelled yet: all four show up for review.
        JsonNode queue = data(call("list_needs_review", "{" + range + ",\"limit\":100}"));
        long before = queue.get("totalNeedingReview").asLong();
        java.util.List<Long> ids = new java.util.ArrayList<>();
        queue.get("items").forEach(i -> {
            if ("ZZ Mentor Joy".equals(i.get("counterparty").asString())) {
                ids.add(i.get("groupId").asLong());
            }
        });
        assertThat(ids).hasSize(4);

        // A dry run changes nothing.
        JsonNode dry = data(call("categorize_by_payee", "{\"payee\":\"mentor joy\",\"category\":\"Tuition\"," + range + "}"));
        assertThat(dry.get("dryRun").asBoolean()).isTrue();
        assertThat(dry.get("matched").asInt()).isEqualTo(4);
        assertThat(data(call("list_needs_review", "{" + range + ",\"limit\":100}")).get("totalNeedingReview").asLong()).isEqualTo(before);

        // The owner labels two of them; the server then applies it to the rest.
        JsonNode bulk = data(call("label_transactions", "{\"items\":[{\"groupId\":" + ids.get(0) + ",\"category\":\"Tuition\"},"
                + "{\"groupId\":" + ids.get(1) + ",\"category\":\"Tuition\"},{\"groupId\":999999999,\"category\":\"X\"}]}"));
        assertThat(bulk.get("updated").asInt()).isEqualTo(2);
        assertThat(bulk.get("results").get(2).get("ok").asBoolean()).isFalse();
        JsonNode learned = data(call("search_transactions", "{" + range + ",\"query\":\"zz mentor joy\"}"));
        assertThat(learned.get("total").asInt()).isEqualTo(4);
        learned.get("items").forEach(i -> assertThat(i.get("category").asString()).isEqualTo("Tuition"));
        long sources = 0;
        for (JsonNode i : learned.get("items")) {
            sources += "LEARNED".equals(i.get("categorySource").asString()) ? 1 : 0;
        }
        assertThat(sources).isEqualTo(2);

        // The review queue now has only what is still unexplained.
        assertThat(data(call("list_needs_review", "{" + range + ",\"limit\":100}")).get("totalNeedingReview").asLong()).isEqualTo(before - 4);

        // Applying a category to a payee changes the unlabelled ones and leaves hand-labelled ones alone.
        JsonNode applied = data(call("categorize_by_payee", "{\"payee\":\"mentor joy\",\"category\":\"Coaching\",\"dryRun\":false," + range + "}"));
        assertThat(applied.get("matched").asInt()).isEqualTo(2);
        assertThat(applied.get("updated").asInt()).isEqualTo(2);
    }

    @Test
    void aChatbotCanRecordAnAccountBalanceAndSeeNetWorth() throws Exception {
        JsonNode created = data(call("set_account_balance", "{\"name\":\"ZZ Chat Post Office\",\"kind\":\"POST_OFFICE_SAVINGS\",\"balance\":12000}"));
        assertThat(created.get("created").asBoolean()).isTrue();
        JsonNode again = data(call("set_account_balance", "{\"name\":\"zz chat post office\",\"balance\":15000.25}"));
        assertThat(again.get("created").asBoolean()).isFalse();
        assertThat(again.get("accountId").asLong()).isEqualTo(created.get("accountId").asLong());

        JsonNode worth = data(call("get_net_worth", "{\"months\":3}"));
        boolean listed = false;
        for (JsonNode line : worth.get("accounts")) {
            if ("ZZ Chat Post Office".equals(line.get("name").asString())) {
                listed = true;
                assertThat(line.get("balance").decimalValue()).isEqualByComparingTo("15000.25");
            }
        }
        assertThat(listed).isTrue();
        assertThat(worth.get("history").size()).isEqualTo(3);
        assertThat(call("set_account_balance", "{\"name\":\"x\"}").get("isError").asBoolean()).isTrue();
    }

    @Test
    void badArgumentsComeBackAsToolErrorsTheModelCanFix() throws Exception {
        assertThat(call("search_transactions", "{\"from\":\"yesterday\"}").get("isError").asBoolean()).isTrue();
        assertThat(call("search_transactions", "{\"from\":\"2026-11-30\",\"to\":\"2026-10-01\"}").get("isError").asBoolean()).isTrue();
        mvc.perform(post("/mcp").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON)
                        .content(rpc("tools/call", "{\"name\":\"no_such_tool\"}")))
                .andExpect(jsonPath("$.error.code").value(-32602));
    }
}
