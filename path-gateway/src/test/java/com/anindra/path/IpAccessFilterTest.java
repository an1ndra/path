package com.anindra.path;

import com.anindra.path.gateway.IpAccessService;
import com.anindra.path.repo.IpObservationRepository;
import com.anindra.path.repo.IpRuleRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Rules are checked before authentication, so a blocked address never reaches a credential. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ipaccesstest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.admin-token=test-admin",
        "gateway.bootstrap-demo-key=false",
        "gateway.master-key-path=./target/test-master.key"
})
@AutoConfigureMockMvc
class IpAccessFilterTest {

    private static final String ADMIN = "test-admin";
    private static final RequestPostProcessor ADDRESS =
            request -> { request.setRemoteAddr("203.0.113.9"); return request; };

    @Autowired
    private MockMvc mvc;

    @Autowired
    private IpAccessService ipAccess;

    @Autowired
    private IpRuleRepository rules;

    @Autowired
    private IpObservationRepository observations;

    @BeforeEach
    @AfterEach
    void clean() {
        rules.deleteAll();
        observations.deleteAll();
        ipAccess.invalidate();
    }

    @Test
    void aDenyRuleBlocksTheConsoleBeforeTheTokenIsChecked() throws Exception {
        ipAccess.createRule("203.0.113.0/24", "admin", "deny", "test", null, "test");

        mvc.perform(get("/admin/settings").with(ADDRESS).header("X-Admin-Token", ADMIN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ip_blocked"));
    }

    @Test
    void anAllowlistBlocksEveryOtherAddress() throws Exception {
        ipAccess.createRule("10.0.0.0/8", "admin", "allow", "office", null, "test");

        mvc.perform(get("/admin/settings").with(ADDRESS).header("X-Admin-Token", ADMIN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ip_not_allowed"));
    }

    @Test
    void anAllowedAddressReachesTheApiAndStillNeedsAKey() throws Exception {
        ipAccess.createRule("203.0.113.0/24", "api", "allow", "test", null, "test");

        mvc.perform(get("/v1/models").with(ADDRESS).header("Authorization", "Bearer nope"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_api_key"));
    }

    @Test
    void everyRequestRecordsTheAddressOnce() throws Exception {
        mvc.perform(get("/admin/settings").with(ADDRESS).header("X-Admin-Token", ADMIN))
                .andExpect(status().isOk());

        assertThat(observations.findById("203.0.113.9")).isPresent();
        assertThat(observations.findById("203.0.113.9").orElseThrow().getRequests()).isEqualTo(1);
    }
}
