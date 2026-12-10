package com.anindra.path.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The recycle bin: deletes and revokes snapshot first, restore brings the record
 * (and, for providers, its routes) back, and payloads can live in a configured
 * backup database instead of the primary table.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:gwtest-del;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.admin-token=test-admin",
        "gateway.bootstrap-demo-key=false",
        "gateway.seed-defaults=true",
        "gateway.master-key-path=./target/test-master-del.key"
})
@AutoConfigureMockMvc
class DeletedRecordsTest {

    private static final String ADMIN = "test-admin";

    @Autowired
    private MockMvc mvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void disableBackupDb() throws Exception {
        // Never leak backup settings into other tests sharing this context.
        mvc.perform(put("/admin/backup-db").header("X-Admin-Token", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"));
    }

    @Test
    void providerAndItsRoutesComeBackOnRestore() throws Exception {
        long providerId = createProvider("trash-bin-p1");
        createRoute(providerId, "trash-model-p1");

        mvc.perform(delete("/admin/providers/" + providerId).header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk());
        mvc.perform(get("/admin/providers").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.slug == 'trash-bin-p1')]").doesNotExist());

        long deletedId = findDeletedId("provider", String.valueOf(providerId));
        mvc.perform(post("/admin/deleted/" + deletedId + "/restore").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restored").value(true));

        mvc.perform(get("/admin/providers").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.slug == 'trash-bin-p1')]").exists());
        mvc.perform(get("/admin/routes").param("model", "trash-model-p1").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.public_model_id == 'trash-model-p1')]").exists());
    }

    @Test
    void routeRestoresAloneWhenProviderStillExists() throws Exception {
        long providerId = createProvider("trash-bin-p2");
        long routeId = createRoute(providerId, "trash-model-p2");

        mvc.perform(delete("/admin/routes/" + routeId).header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk());
        long deletedId = findDeletedId("route", String.valueOf(routeId));
        mvc.perform(post("/admin/deleted/" + deletedId + "/restore").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk());
        mvc.perform(get("/admin/routes").param("model", "trash-model-p2").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.public_model_id == 'trash-model-p2')]").exists());
    }

    @Test
    void revokedKeyComesBackEnabled() throws Exception {
        MvcResult created = mvc.perform(post("/admin/keys").header("X-Admin-Token", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"trash-key\"}"))
                .andExpect(status().isOk()).andReturn();
        long keyId = json(created).get("id").asLong();

        mvc.perform(post("/admin/keys/" + keyId + "/revoke").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk());
        long deletedId = findDeletedId("key", String.valueOf(keyId));
        mvc.perform(post("/admin/deleted/" + deletedId + "/restore").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk());

        JsonNode keys = json(mvc.perform(get("/admin/keys").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk()).andReturn());
        boolean enabled = false;
        for (JsonNode k : keys) {
            if (k.get("id").asLong() == keyId) {
                enabled = k.get("enabled").asBoolean();
                assertThat(k.hasNonNull("revoked_at")).isFalse();
            }
        }
        assertThat(enabled).isTrue();
    }

    @Test
    void slugConflictBlocksRestore() throws Exception {
        long first = createProvider("trash-bin-p3");
        mvc.perform(delete("/admin/providers/" + first).header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk());
        createProvider("trash-bin-p3");

        long deletedId = findDeletedId("provider", String.valueOf(first));
        mvc.perform(post("/admin/deleted/" + deletedId + "/restore").header("X-Admin-Token", ADMIN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("provider_exists"));
    }

    @Test
    void snapshotsGoToTheConfiguredBackupDatabase() throws Exception {
        mvc.perform(put("/admin/backup-db").header("X-Admin-Token", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"host\":\"db.internal\",\"port\":5432,\"database\":\"path_backup\","
                                + "\"username\":\"backup\",\"password\":\"s3cret-test\",\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.has_password").value(true))
                .andExpect(jsonPath("$.password").doesNotExist());

        mvc.perform(post("/admin/backup-db/test").header("X-Admin-Token", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdbc_url\":\"jdbc:h2:mem:backupdb-del-test;DB_CLOSE_DELAY=-1\","
                                + "\"username\":\"sa\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        // Point the saved settings at the same throwaway H2 via its JDBC URL.
        mvc.perform(put("/admin/backup-db").header("X-Admin-Token", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdbc_url\":\"jdbc:h2:mem:backupdb-del-test;DB_CLOSE_DELAY=-1\","
                                + "\"username\":\"sa\",\"enabled\":true}"))
                .andExpect(status().isOk());

        long providerId = createProvider("trash-bin-p4");
        mvc.perform(delete("/admin/providers/" + providerId).header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk());

        long deletedId = findDeletedId("provider", String.valueOf(providerId));
        MvcResult detail = mvc.perform(get("/admin/deleted/" + deletedId).header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk()).andReturn();
        assertThat(json(detail).get("storage").asText()).isEqualTo("backup");

        mvc.perform(post("/admin/deleted/" + deletedId + "/restore").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restored").value(true));
        mvc.perform(get("/admin/providers").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.slug == 'trash-bin-p4')]").exists());
    }

    // ------------------------------------------------------------------ helpers

    private long createProvider(String slug) throws Exception {
        MvcResult r = mvc.perform(post("/admin/providers").header("X-Admin-Token", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"" + slug + "\",\"display_name\":\"" + slug + "\","
                                + "\"type\":\"OPENAI\",\"base_url\":\"https://api.openai.com/v1\","
                                + "\"api_key\":\"sk-secret-value-1234\"}"))
                .andExpect(status().isOk()).andReturn();
        return json(r).get("id").asLong();
    }

    private long createRoute(long providerId, String publicModelId) throws Exception {
        MvcResult r = mvc.perform(post("/admin/routes").header("X-Admin-Token", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"public_model_id\":\"" + publicModelId + "\",\"provider_id\":" + providerId
                                + ",\"upstream_model_id\":\"m1\",\"input_price_per_million\":1.5,"
                                + "\"output_price_per_million\":3.0}"))
                .andExpect(status().isOk()).andReturn();
        return json(r).get("id").asLong();
    }

    private long findDeletedId(String type, String entityId) throws Exception {
        MvcResult r = mvc.perform(get("/admin/deleted").param("entity_type", type)
                        .param("include_restored", "true").header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk()).andReturn();
        for (JsonNode row : json(r)) {
            if (entityId.equals(row.get("entity_id").asText()) && !row.hasNonNull("restored_at")) {
                return row.get("id").asLong();
            }
        }
        throw new AssertionError("no unrestored deleted record for " + type + ":" + entityId);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString());
    }
}
