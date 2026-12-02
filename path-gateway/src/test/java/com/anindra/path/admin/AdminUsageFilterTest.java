package com.anindra.path.admin;

import com.anindra.path.domain.UsageRecord;
import com.anindra.path.gateway.ApiKeyService;
import com.anindra.path.repo.ClientKeyRepository;
import com.anindra.path.repo.UsageRecordRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The usage browser must filter in the database. Applying a key or end-user filter after
 * the row limit silently drops matching rows that are older than someone else's newest.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:adminusage;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.admin-token=test-admin",
        "gateway.bootstrap-demo-key=false",
        "gateway.master-key-path=./target/test-master.key"
})
@AutoConfigureMockMvc
class AdminUsageFilterTest {

    private static final String ADMIN = "test-admin";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UsageRecordRepository usage;

    @Autowired
    private ClientKeyRepository keys;

    @Autowired
    private ApiKeyService apiKeys;

    private Long keyOne;
    private Long keyTwo;

    @BeforeEach
    void seed() {
        usage.deleteAll();
        keys.deleteAll();
        keyOne = apiKeys.create("one", BigDecimal.TEN, 100).key().getId();
        keyTwo = apiKeys.create("two", BigDecimal.TEN, 100).key().getId();

        Instant now = Instant.now();
        usage.save(record(keyOne, "one", "alice", "key1-old",
                now.minus(Duration.ofDays(2))));
        usage.save(record(keyOne, "one", "alice", "key1-recent",
                now.minus(Duration.ofMinutes(30))));
        // Newer than Alice's rows, and not hers: a global LIMIT + Java filter would
        // return these two and then discard them, reporting zero Alice rows.
        usage.save(record(keyTwo, "two", "bob", "key2-bob",
                now.minus(Duration.ofMinutes(10))));
        usage.save(record(keyTwo, "two", "carol", "key2-carol",
                now.minus(Duration.ofMinutes(20))));
    }

    private static UsageRecord record(Long keyId, String keyName, String endUser,
                                      String model, Instant at) {
        UsageRecord record = new UsageRecord();
        record.setClientKeyId(keyId);
        record.setClientKeyName(keyName);
        record.setEndUser(endUser);
        record.setPublicModelId(model);
        record.setProviderSlug("openai");
        record.setCreatedAt(at);
        record.setCostUsd(new BigDecimal("0.001"));
        record.setTotalTokens(100);
        record.setStatus(UsageRecord.Status.SUCCESS);
        return record;
    }

    @Test
    void aKeyFilterAlsoAppliesTheWindow() throws Exception {
        // key1-old is two days back; the 1h window must exclude it.
        mvc.perform(get("/admin/usage")
                        .header("X-Admin-Token", ADMIN)
                        .param("keyId", String.valueOf(keyOne))
                        .param("window", "1h"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].model").value("key1-recent"));
    }

    @Test
    void anEndUserFilterRunsBeforeTheLimit() throws Exception {
        // Two newer rows belong to other users; Alice's two rows must still be found.
        mvc.perform(get("/admin/usage")
                        .header("X-Admin-Token", ADMIN)
                        .param("endUser", "alice")
                        .param("window", "30d")
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.data.length()").value(2));
    }

    @Test
    void thePageAndTotalDescribeTheWholeFilteredSet() throws Exception {
        mvc.perform(get("/admin/usage")
                        .header("X-Admin-Token", ADMIN)
                        .param("endUser", "alice")
                        .param("window", "30d")
                        .param("limit", "1")
                        .param("page", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.has_more").value(false))
                .andExpect(jsonPath("$.data[0].model").value("key1-old"));
    }

    @Test
    void aKeyScopedCsvDoesNotLoseRowsToTheGlobalLimit() throws Exception {
        mvc.perform(get("/admin/usage/export")
                        .header("X-Admin-Token", ADMIN)
                        .param("keyId", String.valueOf(keyOne))
                        .param("window", "30d")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("key1-old")))
                .andExpect(content().string(containsString("key1-recent")))
                .andExpect(content().string(not(containsString("key2-bob"))));
    }

    @Test
    void anEndUserScopedCsvFiltersInTheQuery() throws Exception {
        mvc.perform(get("/admin/usage/export")
                        .header("X-Admin-Token", ADMIN)
                        .param("endUser", "alice")
                        .param("window", "30d")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("key1-recent")))
                .andExpect(content().string(containsString("key1-old")))
                .andExpect(content().string(not(containsString("key2-bob"))));
    }
}
