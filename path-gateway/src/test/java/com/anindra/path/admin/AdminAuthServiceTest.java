package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.repo.AdminSessionRepository;
import com.anindra.path.repo.AdminUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:adminauthtest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.bootstrap-demo-key=false",
        "gateway.master-key-path=./target/test-master.key"
})
class AdminAuthServiceTest {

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

    @Test
    void theFirstSetupCreatesAnOwnerAndOnlyRunsOnce() {
        var created = auth.setup("owner", "correct horse battery");
        assertThat(created.user().getRole()).isEqualTo("owner");
        assertThat(auth.status().get("setup_required")).isEqualTo(false);

        assertThatThrownBy(() -> auth.setup("second", "another long password"))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("code", "setup_complete");
    }

    @Test
    void passwordLoginCreatesAUsableSession() {
        var setup = auth.setup("owner", "correct horse battery");
        auth.logout(setup.token());

        var login = auth.login("owner", "correct horse battery", "127.0.0.1", "test");
        assertThat(auth.authenticateSession(login.token())).isPresent()
                .get().extracting("username").isEqualTo("owner");
    }

    @Test
    void aWrongPasswordIsRejected() {
        auth.setup("owner", "correct horse battery");
        assertThatThrownBy(() -> auth.login("owner", "wrong password", null, null))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("code", "invalid_credentials");
    }

    @Test
    void logoutAndExpiryInvalidateTheSession() throws Exception {
        var setup = auth.setup("owner", "correct horse battery");
        auth.logout(setup.token());
        assertThat(auth.authenticateSession(setup.token())).isEmpty();

        var login = auth.login("owner", "correct horse battery", null, null);
        var stored = sessions.findById(
                java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256")
                                .digest(login.token().getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                .orElseThrow();
        stored.setExpiresAt(Instant.now().minusSeconds(1));
        sessions.save(stored);
        assertThat(auth.authenticateSession(login.token())).isEmpty();
    }

    @Test
    void aViewerGetsReadScopeOnly() {
        auth.setup("owner", "correct horse battery");
        var viewer = auth.createUser("viewer", "viewer password", "viewer", null);
        var user = auth.findById((Long) viewer.get("id")).orElseThrow();

        assertThat(auth.scopesFor(user)).containsExactly("read");
    }
}
