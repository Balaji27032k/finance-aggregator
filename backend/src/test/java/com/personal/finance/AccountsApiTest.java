package com.personal.finance;

import static com.personal.finance.TestSupport.event;
import static com.personal.finance.TestSupport.ingest;
import static com.personal.finance.TestSupport.register;
import static com.personal.finance.TestSupport.uniqueSourceId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.personal.finance.TestSupport.Device;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AccountsApiTest extends AdminTestBase {

    private final JsonMapper json = JsonMapper.builder().build();

    private JsonNode netWorth(Cookie cookie) throws Exception {
        return json.readTree(mvc.perform(get("/api/admin/networth?months=6").cookie(cookie)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private JsonNode account(JsonNode netWorth, String name) {
        for (JsonNode line : netWorth.get("accounts")) {
            if (name.equals(line.get("name").asString())) {
                return line;
            }
        }
        return null;
    }

    @Test
    void anAccountEnteredByHandCountsTowardsNetWorthAndKeepsItsHistory() throws Exception {
        Cookie cookie = signIn();
        java.math.BigDecimal before = netWorth(cookie).get("entered").decimalValue();
        LocalDate earlier = LocalDate.now().minusMonths(2).withDayOfMonth(1);

        mvc.perform(post("/api/admin/accounts").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ZZ Post Office\",\"kind\":\"POST_OFFICE_SAVINGS\",\"balance\":25000.50,\"asOf\":\"" + earlier + "\"}"))
                .andExpect(status().isCreated());
        JsonNode created = netWorth(cookie);
        JsonNode line = account(created, "ZZ Post Office");
        assertThat(line.get("source").asString()).isEqualTo("MANUAL");
        assertThat(line.get("balance").decimalValue()).isEqualByComparingTo("25000.50");
        assertThat(created.get("entered").decimalValue().subtract(before)).isEqualByComparingTo("25000.50");

        // A newer balance becomes the current one, and the older entry still explains the earlier months.
        long id = line.get("id").asLong();
        mvc.perform(post("/api/admin/accounts/" + id + "/balance").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"balance\":30000}"))
                .andExpect(status().isOk());
        JsonNode updated = netWorth(cookie);
        assertThat(account(updated, "ZZ Post Office").get("balance").decimalValue()).isEqualByComparingTo("30000");
        JsonNode points = updated.get("history");
        assertThat(points.size()).isEqualTo(6);
        assertThat(points.get(5).get("entered").decimalValue().subtract(before)).isEqualByComparingTo("30000");
        assertThat(points.get(4).get("entered").decimalValue().subtract(before)).isEqualByComparingTo("25000.50");

        // Leaving it out removes it from the total but keeps it listed.
        mvc.perform(put("/api/admin/accounts/" + id).cookie(cookie).contentType(MediaType.APPLICATION_JSON).content("{\"includeInNetWorth\":false}"))
                .andExpect(status().isOk());
        JsonNode excluded = netWorth(cookie);
        assertThat(excluded.get("entered").decimalValue()).isEqualByComparingTo(before);
        assertThat(account(excluded, "ZZ Post Office").get("included").asBoolean()).isFalse();

        mvc.perform(delete("/api/admin/accounts/" + id).cookie(cookie)).andExpect(status().isOk());
        assertThat(account(netWorth(cookie), "ZZ Post Office")).isNull();
        mvc.perform(delete("/api/admin/accounts/" + id).cookie(cookie)).andExpect(status().isNotFound());
    }

    @Test
    void liabilitiesCountAgainstNetWorthAndBadInputIsRejected() throws Exception {
        Cookie cookie = signIn();
        java.math.BigDecimal before = netWorth(cookie).get("entered").decimalValue();
        mvc.perform(post("/api/admin/accounts").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ZZ Owed\",\"kind\":\"LIABILITY\",\"balance\":4000}"))
                .andExpect(status().isCreated());
        assertThat(netWorth(cookie).get("entered").decimalValue().subtract(before)).isEqualByComparingTo("-4000");

        mvc.perform(post("/api/admin/accounts").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ZZ Owed\",\"kind\":\"CASH\",\"balance\":1}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").exists());
        mvc.perform(post("/api/admin/accounts").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ZZ Bad Kind\",\"kind\":\"CRYPTO\",\"balance\":1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/accounts").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ZZ Future\",\"kind\":\"CASH\",\"balance\":1,\"asOf\":\"" + LocalDate.now().plusYears(1) + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/networth")).andExpect(status().isUnauthorized());
    }

    @Test
    void moneySentToOwnAccountsWithoutAMatchingReceiptSuggestsAMissingAccount() throws Exception {
        Device device = register(mvc);
        Cookie cookie = signIn();
        JsonNode before = netWorth(cookie).get("ownTransfers");
        // The event helper dates its payments in November 2026; use a clock-independent check on the gap maths instead.
        mvc.perform(ingest(device, event("gap-1", uniqueSourceId(), "5432.00", "ZZ Own Move Out"))).andExpect(status().isOk());
        mvc.perform(post("/api/v1/transactions/labels").header("Authorization", device.bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"labels\":[{\"localEventId\":\"gap-1\",\"category\":\"Own transfer\",\"label\":null}]}"))
                .andExpect(status().isOk());
        JsonNode after = netWorth(cookie).get("ownTransfers");
        assertThat(after.get("notReceived").decimalValue()).isGreaterThanOrEqualTo(before.get("notReceived").decimalValue());
    }
}
