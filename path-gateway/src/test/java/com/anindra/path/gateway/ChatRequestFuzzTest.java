package com.anindra.path.gateway;

import com.anindra.path.api.ApiException;
import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The short fuzz run that every build pays for. The shared target lives in
 * {@link ChatRequestFuzzTarget}; the five-minute nightly run is
 * {@link ChatRequestDeepFuzzCheck}.
 */
class ChatRequestFuzzTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @FuzzTest(maxDuration = "10s")
    void parserAndTranslatorOnlyRejectWithApiExceptions(FuzzedDataProvider data) {
        ChatRequestFuzzTarget.exercise(data);
    }

    @Test
    void aDeeplyNestedBodyDoesNotOverflowTheStack() {
        StringBuilder json = new StringBuilder("{\"model\":\"x\",\"messages\":[{\"role\":\"user\",\"content\":");
        json.append("[".repeat(200)).append("\"x\"").append("]".repeat(200));
        json.append("}]}");

        try {
            JsonNode node = mapper.readTree(json.toString());
            ChatRequestSpec.parse((ObjectNode) node);
        } catch (ApiException | com.fasterxml.jackson.core.JacksonException expected) {
            // either a clean rejection or a parse failure is acceptable
        }
        assertThat(true).isTrue();
    }
}
