package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.ModelRoute;
import com.anindra.path.domain.Provider;
import com.anindra.path.domain.ProviderType;
import com.anindra.path.gateway.ProviderCredentials;
import com.anindra.path.gateway.UpstreamClient;
import com.anindra.path.config.GatewayProperties;
import com.anindra.path.repo.ModelRouteRepository;
import com.anindra.path.repo.ProviderRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The picker endpoint is read-only, so the tests guard that it writes nothing, that it
 * reads Gemini and OpenAI shapes, and — the regression that cost real time — that an
 * upstream 401 comes back as 502 instead of signing the operator out of the console.
 */
class ProviderModelsServiceTest {

    private HttpServer server;
    private ProviderRepository providers;
    private ModelRouteRepository routes;
    private ProviderCredentials credentials;
    private ProviderModelsService service;

    /** What the fake provider answers on /models. */
    private int status = 200;
    private String body = "{}";
    private volatile String lastPath;
    private volatile String lastApiKeyHeader;
    private volatile String lastAuthorization;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();

        providers = mock(ProviderRepository.class);
        routes = mock(ModelRouteRepository.class);
        credentials = mock(ProviderCredentials.class);
        service = new ProviderModelsService(providers, routes, credentials,
                new UpstreamClient(new GatewayProperties(), mock(Tracer.class)), new ObjectMapper());
    }

    private void handle(HttpExchange exchange) throws IOException {
        lastPath = exchange.getRequestURI().toString();
        lastApiKeyHeader = exchange.getRequestHeaders().getFirst("api-key");
        lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private Provider provider(ProviderType type) {
        Provider p = new Provider();
        p.setId(7L);
        p.setSlug("acme");
        p.setDisplayName("Acme");
        p.setType(type);
        p.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        when(providers.findById(7L)).thenReturn(Optional.of(p));
        when(credentials.apiKey(p)).thenReturn("sk-test");
        return p;
    }

    @Test
    @SuppressWarnings("unchecked")
    void listsOpenAiIdsAndFlagsRoutedAndNonChat() {
        provider(ProviderType.OPENAI);
        body = """
                {"object":"list","data":[
                  {"id":"gpt-4o"},{"id":"gpt-4o-mini"},{"id":"text-embedding-3-small"}]}
                """;
        ModelRoute routed = new ModelRoute("gpt-4o", 7L, "gpt-4o",
                BigDecimal.ONE, BigDecimal.ONE, 100);
        when(routes.findByProviderId(7L)).thenReturn(List.of(routed));

        Map<String, Object> out = service.list(7L);

        assertThat(out.get("provider")).isEqualTo("acme");
        assertThat(out.get("count")).isEqualTo(3);
        List<Map<String, Object>> models = (List<Map<String, Object>>) out.get("models");
        assertThat(models).extracting(m -> m.get("id"))
                .containsExactly("gpt-4o", "gpt-4o-mini", "text-embedding-3-small");
        assertThat(models.get(0).get("routed")).isEqualTo(true);
        assertThat(models.get(1).get("routed")).isEqualTo(false);
        assertThat(models.get(2).get("chat")).isEqualTo(false);
        assertThat(out).doesNotContainKey("note");
        // Read-only: the picker never creates a route.
        verify(routes, never()).save(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void azureUsesTheModelsPathAndApiKeyHeader() {
        Provider azure = provider(ProviderType.OPENAI);
        azure.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        azure.setApiVersion("2024-10-21");
        body = "{\"data\":[{\"id\":\"gpt-4o\"}]}";

        Map<String, Object> out = service.list(7L);

        assertThat(lastPath).isEqualTo("/openai/models?api-version=2024-10-21");
        assertThat(lastApiKeyHeader).isEqualTo("sk-test");
        assertThat(lastAuthorization).isNull();
        assertThat((String) out.get("note")).contains("deployment");
    }

    @Test
    @SuppressWarnings("unchecked")
    void geminiModelNamesLoseTheirPrefix() {
        provider(ProviderType.GEMINI);
        body = "{\"models\":[{\"name\":\"models/gemini-2.5-pro\"},{\"name\":\"gemini-2.5-flash\"}]}";

        List<Map<String, Object>> models = (List<Map<String, Object>>) service.list(7L).get("models");

        assertThat(models).extracting(m -> m.get("id"))
                .containsExactly("gemini-2.5-pro", "gemini-2.5-flash");
    }

    @Test
    void aRejectedKeyIsANoteNotAnErrorSoTheConsoleCanShowIt() {
        provider(ProviderType.OPENAI);
        status = 401;
        body = "{\"error\":{\"type\":\"authentication_error\",\"code\":\"api_key_expired\","
                + "\"message\":\"This API key is expired\"}}";

        Map<String, Object> out = service.list(7L);

        assertThat(out.get("count")).isEqualTo(0);
        assertThat((String) out.get("note"))
                .contains("rejected the stored credential", "401", "api_key_expired");
    }

    @Test
    void anUpstreamServerErrorIs502() {
        provider(ProviderType.OPENAI);
        status = 500;
        body = "{\"error\":{\"message\":\"boom\"}}";

        assertThatThrownBy(() -> service.list(7L))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(502);
                    assertThat(e.code()).isEqualTo("models_fetch_failed");
                    assertThat(e.getMessage()).contains("boom");
                });
    }

    @Test
    void vertexReturnsANoteInsteadOfCallingOut() {
        provider(ProviderType.VERTEX);

        Map<String, Object> out = service.list(7L);

        assertThat(out.get("count")).isEqualTo(0);
        assertThat(out.get("models")).isEqualTo(List.of());
        assertThat((String) out.get("note")).contains("deployment name");
        assertThat(lastPath).isNull();
    }

    @Test
    void missingCredentialReturnsANoteAndDoesNotCallOut() {
        Provider p = provider(ProviderType.OPENAI);
        when(credentials.apiKey(p)).thenReturn(null);

        Map<String, Object> out = service.list(7L);

        assertThat(out.get("count")).isEqualTo(0);
        assertThat((String) out.get("note")).contains("No credential");
        assertThat(lastPath).isNull();
    }

    @Test
    void unknownProviderIs404() {
        when(providers.findById(404L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.list(404L))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(404));
    }
}
