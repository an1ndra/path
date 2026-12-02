package com.anindra.path.gateway;

import com.anindra.path.api.ApiException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The caller must see the gateway's own error, not the provider's. Provider text can
 * echo part of a credential or an internal hostname; the full cause goes to the log.
 */
class UpstreamErrorMappingTest {

    private static final String LEAKY_KEY_BODY =
            "{\"error\":{\"message\":\"Incorrect API key provided: sk-proj-SECRET123. "
                    + "Check your key at https://platform.openai.com\",\"type\":\"invalid_request_error\"}}";

    @Test
    void anExpiredProviderKeyIsTheGatewaysProblemAndDoesNotEchoTheCredential() {
        ApiException mapped = ChatService.toApiException(
                UpstreamClient.mapError(401, LEAKY_KEY_BODY, Map.of()));

        assertThat(mapped.status()).isEqualTo(502);
        assertThat(mapped.code()).isEqualTo("provider_auth_error");
        assertThat(mapped.getMessage())
                .contains("gateway configuration problem")
                .doesNotContain("sk-proj-SECRET123")
                .doesNotContain("Incorrect API key")
                .doesNotContain("platform.openai.com");
    }

    @Test
    void aProviderServerErrorKeepsItsCodeButNotItsText() {
        ApiException mapped = ChatService.toApiException(UpstreamClient.mapError(
                500, "{\"error\":{\"message\":\"internal shard 7 exploded at 10.0.0.4\"}}"));

        assertThat(mapped.status()).isEqualTo(502);
        assertThat(mapped.code()).isEqualTo("upstream_error");
        assertThat(mapped.getMessage())
                .isEqualTo("The provider returned an error. Retry shortly.")
                .doesNotContain("10.0.0.4");
    }

    @Test
    void anInvalidRequestBodyKeepsItsActionableDetail() {
        // 400/422 is about the caller's own body, so the reason survives.
        ApiException mapped = ChatService.toApiException(UpstreamClient.mapError(
                400, "{\"error\":{\"message\":\"context length exceeded\"}}"));

        assertThat(mapped.status()).isEqualTo(400);
        assertThat(mapped.code()).isEqualTo("upstream_invalid_request");
        assertThat(mapped.getMessage()).isEqualTo("context length exceeded");
    }

    @Test
    void aMissingModelAndATimeoutStayActionable() {
        ApiException notFound = ChatService.toApiException(
                UpstreamClient.mapError(404, "{\"error\":{\"message\":\"model 'x' does not exist\"}}"));
        assertThat(notFound.status()).isEqualTo(404);
        assertThat(notFound.code()).isEqualTo("model_not_found");

        ApiException timeout = ChatService.toApiException(
                UpstreamClient.mapError(408, "{\"error\":{\"message\":\"read timed out\"}}"));
        assertThat(timeout.status()).isEqualTo(504);
        assertThat(timeout.code()).isEqualTo("upstream_timeout");
        assertThat(timeout.getMessage()).doesNotContain("read timed out");
    }

    @Test
    void aProviderRateLimitPreservesTheRetryHint() {
        ApiException mapped = ChatService.toApiException(UpstreamClient.mapError(
                429, "{\"error\":{\"message\":\"mock rate limit\"}}", Map.of("retry-after", "7")));

        assertThat(mapped.status()).isEqualTo(429);
        assertThat(mapped.code()).isEqualTo("rate_limit_exceeded");
        assertThat(mapped.retryAfterSeconds()).isEqualTo(7);
        assertThat(mapped.getMessage()).doesNotContain("mock rate limit");
    }

    @Test
    void anUnreachableProviderDoesNotLeakItsHostname() {
        ApiException mapped = ChatService.networkError(
                "openai", "Connection refused: 10.0.0.4:443", false);

        assertThat(mapped.status()).isEqualTo(502);
        assertThat(mapped.code()).isEqualTo("upstream_network_error");
        assertThat(mapped.getMessage())
                .contains("currently unreachable")
                .doesNotContain("10.0.0.4")
                .doesNotContain("Connection refused");
    }

    @Test
    void operatorsCanOptIntoTheRawDetail() {
        ApiException mapped = ChatService.toApiException(
                UpstreamClient.mapError(401, LEAKY_KEY_BODY, Map.of()), true);

        assertThat(mapped.getMessage()).contains("sk-proj-SECRET123");
    }
}
