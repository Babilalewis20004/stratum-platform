package com.workflow.definition;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ConditionTest {

    static final JsonMapper json = JsonMapper.builder().build();
    static final JsonNode payload = json.readTree("""
            {"currency": "GBP", "description": null, "reversesTransactionId": null,
             "entries": [ {"direction": "DEBIT", "amountMinorUnits": 150000},
                          {"direction": "CREDIT", "amountMinorUnits": 150000} ]}""");

    static Condition c(String path, String op, String valueJson) {
        return new Condition(path, op, json.readTree(valueJson));
    }

    @Test
    void comparesNumbersByValue() {
        assertThat(c("/entries/0/amountMinorUnits", "gte", "150000").test(payload)).isTrue();
        assertThat(c("/entries/0/amountMinorUnits", "gt", "150000").test(payload)).isFalse();
        assertThat(c("/entries/0/amountMinorUnits", "lt", "150000.5").test(payload)).isTrue();
        assertThat(c("/entries/0/amountMinorUnits", "lte", "149999").test(payload)).isFalse();
        assertThat(c("/entries/0/amountMinorUnits", "eq", "150000.0").test(payload)).isTrue();
    }

    @Test
    void comparesStringsForEqualityAndMembership() {
        assertThat(c("/currency", "eq", "\"GBP\"").test(payload)).isTrue();
        assertThat(c("/currency", "ne", "\"GBP\"").test(payload)).isFalse();
        assertThat(c("/currency", "in", "[\"USD\", \"GBP\"]").test(payload)).isTrue();
        assertThat(c("/currency", "in", "[\"USD\", \"EUR\"]").test(payload)).isFalse();
        assertThat(c("/entries/1/direction", "eq", "\"CREDIT\"").test(payload)).isTrue();
    }

    @Test
    void aMissingOrNullFieldFailsEveryTestExceptExistsFalse() {
        for (String path : new String[] {"/nope", "/description", "/entries/5/amountMinorUnits"}) {
            assertThat(c(path, "eq", "1").test(payload)).as(path).isFalse();
            assertThat(c(path, "ne", "1").test(payload)).as(path).isFalse();
            assertThat(c(path, "gte", "0").test(payload)).as(path).isFalse();
            assertThat(c(path, "exists", "true").test(payload)).as(path).isFalse();
            assertThat(c(path, "exists", "false").test(payload)).as(path).isTrue();
        }
        assertThat(c("/currency", "exists", "true").test(payload)).isTrue();
    }

    @Test
    void orderingAStringIsFalseRatherThanAnError() {
        assertThat(c("/currency", "gt", "0").test(payload)).isFalse();
    }

    @Test
    void reportsMalformedConditions() {
        assertThat(c("currency", "eq", "1").problem()).contains("JSON Pointer");
        assertThat(c("/currency", "like", "1").problem()).contains("op must be one of");
        assertThat(new Condition("/currency", "eq", null).problem()).contains("value is required");
        assertThat(c("/amount", "gt", "\"100\"").problem()).contains("must be a number");
        assertThat(c("/currency", "in", "[]").problem()).contains("non-empty array");
        assertThat(c("/currency", "in", "\"GBP\"").problem()).contains("non-empty array");
        assertThat(c("/currency", "exists", "1").problem()).contains("true or false");
        assertThat(c("/currency", "eq", "{\"a\": 1}").problem()).contains("single value");
        assertThat(c("/currency", "eq", "\"GBP\"").problem()).isNull();
    }
}
