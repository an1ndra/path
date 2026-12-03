package com.anindra.path;

import com.anindra.path.admin.AdminAuthService;
import com.anindra.path.repo.AdminSessionRepository;
import com.anindra.path.repo.AdminUserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:adminauthfilter;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.admin-token=test-admin",
        "gateway.bootstrap-demo-key=false",
        "gateway.master-key-path=./target/test-master.key"
})
@AutoConfigureMockMvc
class AdminAuthFilterTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private AdminAuthService auth;

    @Autowired
    private AdminUserRepository users;

    @Autowired
    private AdminSessionRepository sessions;

    @BeforeEach
    void clean() {
        sessions.deleteAll();
        users.deleteAll();
    }

    private String setupSession() throws Exception {
        String body = mvc.perform(post("/admin/auth/setup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"owner\",\"password\":\"correct horse battery\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(body).path("session").asText();
    }

    @Test
    void setupIsPublicAndTheSessionAuthenticatesAdminCalls() throws Exception {
        String session = setupSession();

        mvc.perform(get("/admin/settings").header("X-Admin-Session", session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.auth_mode").exists());

        mvc.perform(get("/admin/settings"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void theStatusEndpointIsPublicAndReportsSetup() throws Exception {
        mvc.perform(get("/admin/auth/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.setup_required").value(true));
    }

    @Test
    void aViewerSessionCannotWrite() throws Exception {
        setupSession();
        auth.createUser("viewer", "viewer password", "viewer", null);
        String body = mvc.perform(post("/admin/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"viewer\",\"password\":\"viewer password\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String viewerSession = mapper.readTree(body).path("session").asText();

        mvc.perform(post("/admin/tokens")
                        .header("X-Admin-Session", viewerSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"nope\",\"scopes\":\"read\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void aWrongPasswordIs401() throws Exception {
        setupSession();
        mvc.perform(post("/admin/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"owner\",\"password\":\"wrong password\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_credentials"));
    }
}
