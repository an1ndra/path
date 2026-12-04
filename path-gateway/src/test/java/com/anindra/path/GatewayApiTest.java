package com.anindra.path;

import com.anindra.path.gateway.ApiKeyService;
import com.anindra.path.repo.ClientKeyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:gwtest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.admin-token=test-admin",
        "gateway.bootstrap-demo-key=false",
        "gateway.seed-defaults=true",
        "gateway.master-key-path=./target/test-master.key"
})
@AutoConfigureMockMvc
class GatewayApiTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ApiKeyService apiKeys;

    @Autowired
    private ClientKeyRepository clientKeys;

    @Autowired
    private com.anindra.path.admin.TenancyService tenancy;

    @Autowired
    private com.anindra.path.admin.SystemPromptService systemPrompts;

    private String key;

    @BeforeEach
    void setUp() {
        clientKeys.deleteAll();
        systemPrompts.save("", false);
        key = apiKeys.create("unit-test", null, 1000).plaintext();
    }

    @Test
    void catalogueIsSeededAndServedToAnAuthenticatedCaller() throws Exception {
        mvc.perform(get("/v1/models").header("Authorization", "Bearer " + key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data[?(@.id == 'gpt-4o-mini')]").exists())
                .andExpect(jsonPath("$.data[?(@.id == 'claude-3.5-haiku')]").exists());
    }

    @Test
    void catalogueRequiresAKeyByDefault() throws Exception {
        // The catalogue names every model and alias, so it is gated by default; a deployment
        // that wants it keyless sets gateway.public-models=true.
        mvc.perform(get("/v1/models"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_api_key"));
    }

    @Test
    void onlyLivenessIsPublicOnActuator() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());

        mvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health/providers"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/actuator/metrics").header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk());
    }

    @Test
    void chatRequiresAKey() throws Exception {
        mvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini","messages":[{"role":"user","content":"hi"}]}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_api_key"));
    }

    @Test
    void badKeyIsRejected() throws Exception {
        mvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer sk-gw-does-not-exist")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini","messages":[{"role":"user","content":"hi"}]}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_api_key"));
    }

    @Test
    void unknownModelIs404() throws Exception {
        mvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"no-such-model","messages":[{"role":"user","content":"hi"}]}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("model_not_found"));
    }

    @Test
    void invalidMessageRoleIs400() throws Exception {
        mvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"gpt-4o-mini","messages":[{"role":"wizard","content":"hi"}]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"));
    }

    @Test
    void oversizedBodyIsRejectedBeforeParsing() throws Exception {
        String big = "x".repeat(1_100_000);
        mvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\""
                                + big + "\"}]}"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error.code").value("payload_too_large"));
    }

    @Test
    void openApiSpecIsPublished() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths").exists())
                .andExpect(jsonPath("$.paths['/v1/chat/completions']").exists());
    }

    @Test
    void everyKeyRejectionIsByteForByteIdentical() throws Exception {
        String missing = mvc.perform(get("/v1/models"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();
        String invalid = mvc.perform(get("/v1/models")
                        .header("Authorization", "Bearer sk-gw-nope"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();

        // An attacker must not be able to tell "no key" from "wrong key" from the body.
        assertThat(invalid).isEqualTo(missing);
    }

    @Test
    void apiResponsesAreNotCacheable() throws Exception {
        // A CDN caches by URL, so "…/actuator/health/x.css" can be stored and served to
        // anonymous clients unless the origin says otherwise.
        mvc.perform(get("/actuator/health"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));

        mvc.perform(get("/v1/models"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    }

    @Test
    void everyResponseCarriesARequestId() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().exists("X-Request-Id"));
    }

    @Test
    void readOnlyAdminTokensCannotMutate() throws Exception {
        String readOnly = tenancy.createToken("read-only-test", "read").plaintext();

        mvc.perform(get("/admin/providers").header("X-Admin-Token", readOnly))
                .andExpect(status().isOk());

        mvc.perform(post("/admin/keys")
                        .header("X-Admin-Token", readOnly)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"nope\"}"))
                .andExpect(status().isForbidden());

        String full = tenancy.createToken("full-test", "write").plaintext();
        mvc.perform(post("/admin/keys")
                        .header("X-Admin-Token", full)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"allowed\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void adminSettingsReportsTheTokenScopesAndSubject() throws Exception {
        // A read-scoped token must be able to learn that it is read-only, so the console can
        // hide the write controls instead of failing with a 403 after the click.
        String readOnly = tenancy.createToken("settings-viewer", "read").plaintext();
        mvc.perform(get("/admin/settings").header("X-Admin-Token", readOnly))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subject").value("settings-viewer"))
                .andExpect(jsonPath("$.scopes.length()").value(1))
                .andExpect(jsonPath("$.scopes[0]").value("read"))
                .andExpect(jsonPath("$.can_write").value(false));

        mvc.perform(get("/admin/settings").header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subject").value("bootstrap"))
                .andExpect(jsonPath("$.scopes[?(@ == 'write')]").exists())
                .andExpect(jsonPath("$.can_write").value(true));
    }

    @Test
    void cryptoPostureIsReadableWithAReadScopedToken() throws Exception {
        // The inventory is what a read-only auditor needs, so read scope must suffice.
        String readOnly = tenancy.createToken("posture-viewer", "read").plaintext();
        mvc.perform(get("/admin/crypto-posture").header("X-Admin-Token", readOnly))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tls.enabled_protocols").isArray())
                .andExpect(jsonPath("$.tls.hybrid_key_exchange").isBoolean())
                .andExpect(jsonPath("$.pqc.ml_kem").isBoolean())
                .andExpect(jsonPath("$.warnings").isArray())
                .andExpect(jsonPath("$.reference").value("docs/CRYPTO.md"));
    }

    @Test
    void systemPromptIsEditableThroughTheAdminApi() throws Exception {
        mvc.perform(get("/admin/system-prompt").header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.text").value(""));

        mvc.perform(put("/admin/system-prompt")
                        .header("X-Admin-Token", "test-admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"text\":\"Be brief.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.text").value("Be brief."));

        mvc.perform(get("/admin/system-prompt").header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("Be brief."));

        mvc.perform(put("/admin/system-prompt")
                        .header("X-Admin-Token", "test-admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.text").value("Be brief."));
    }

    @Test
    void adminRequiresToken() throws Exception {
        mvc.perform(get("/admin/providers"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/providers").header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.slug == 'openai')]").exists());
    }

    @Test
    void creatingALimitedKeyStoresTheLimit() throws Exception {
        mvc.perform(post("/admin/keys")
                        .header("X-Admin-Token", "test-admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"limited","credit_limit_usd":2.5,"rpm_limit":7}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credit_limit_usd").value(2.5))
                .andExpect(jsonPath("$.rpm_limit").value(7))
                .andExpect(jsonPath("$.key").isNotEmpty());
    }

    @Test
    void creditsEndpointReportsUnlimitedKeys() throws Exception {
        mvc.perform(get("/v1/credits").header("Authorization", "Bearer " + key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unlimited").value(true))
                .andExpect(jsonPath("$.used_usd").value(0));
    }
}
