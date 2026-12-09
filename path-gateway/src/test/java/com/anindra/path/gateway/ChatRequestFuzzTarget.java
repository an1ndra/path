package com.anindra.path.gateway;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.ModelRoute;
import com.anindra.path.domain.Provider;
import com.anindra.path.domain.ProviderType;
import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;

/**
 * The shared fuzz target: arbitrary JSON into {@link ChatRequestSpec} and then the
 * Anthropic translator. The only acceptable failure is {@link ApiException}; anything
 * else (NPE, ClassCastException, OOM) is a bug.
 *
 * <p>Kept out of the test classes so the short CI run and the long nightly run fuzz the
 * exact same code path.
 */
final class ChatRequestFuzzTarget {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AnthropicAdapter ADAPTER = new AnthropicAdapter(MAPPER);
    private static final Provider PROVIDER =
            new Provider("anthropic", "Anthropic", ProviderType.ANTHROPIC, "https://api.anthropic.com/v1");
    private static final ModelRoute ROUTE =
            new ModelRoute("claude-3.5-haiku", 1L, "claude-3-5-haiku-latest",
                    new BigDecimal("0.80"), new BigDecimal("4.00"), 10);

    private ChatRequestFuzzTarget() {
    }

    static void exercise(FuzzedDataProvider data) {
        String json = data.consumeString(4096);
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (Exception notJson) {
            return;
        }
        if (!(node instanceof ObjectNode object)) {
            return;
        }
        try {
            ChatRequestSpec spec = ChatRequestSpec.parse(object);
            ADAPTER.build(spec, ROUTE, PROVIDER, "test-key", data.consumeBoolean());
        } catch (ApiException expected) {
            // rejected input is fine; anything else would escape and fail the test
        }
    }
}
