package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.config.GatewayProperties;
import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpServer;
import com.anindra.path.mcp.McpCatalogueService;
import com.anindra.path.mcp.McpGatewayService;
import com.anindra.path.mcp.McpSessionStore;
import com.anindra.path.mcp.McpUpstreamClient;
import com.anindra.path.repo.McpCallRepository;
import com.anindra.path.repo.McpServerRepository;
import com.anindra.path.secret.SecretCipher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Admin behaviour that matters for credential control: installing from the catalogue, the
 * token never coming back out, rotation, and the URL rules that stop this becoming an SSRF
 * primitive.
 */
class McpAdminServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private McpServerRepository servers;
    private McpAdminService admin;
    private SecretCipher cipher;

    @BeforeEach
    void setUp() {
        servers = mock(McpServerRepository.class);
        when(servers.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        GatewayProperties props = new GatewayProperties();
        props.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        cipher = new SecretCipher(props);
        McpUpstreamClient upstream = new McpUpstreamClient(mapper, cipher, new McpSessionStore());
        com.anindra.path.repo.McpCatalogueRepository catalogueRepo =
                mock(com.anindra.path.repo.McpCatalogueRepository.class);
        when(catalogueRepo.existsBySlug(any())).thenReturn(true);
        com.anindra.path.domain.McpCatalogue githubRow = new com.anindra.path.domain.McpCatalogue(
                "github", "GitHub", "https://api.githubcopilot.com/mcp");
        when(catalogueRepo.findAllByOrderByNameAsc())
                .thenReturn(java.util.List.of(githubRow));
        when(catalogueRepo.findBySlug("github")).thenReturn(Optional.of(githubRow));
        admin = new McpAdminService(servers, mock(McpCallRepository.class),
                new McpCatalogueService(catalogueRepo, mapper), upstream,
                mock(McpGatewayService.class), cipher, mapper,
                mock(DeletedRecordService.class), catalogueRepo);
    }

    private static McpAdminService.ServerInput install(String catalogueSlug, String token) {
        return new McpAdminService.ServerInput(catalogueSlug, null, null, null, null, null,
                null, null, null, token, null, null, null, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void installingFromTheCatalogueFillsTheEndpointAndHidesTheToken() {
        Map<String, Object> view = admin.create(install("github", "ghp_topsecret"));

        assertThat(view.get("slug")).isEqualTo("github");
        assertThat((String) view.get("url")).startsWith("https://");
        assertThat(view.get("auth_type")).isEqualTo("bearer");
        assertThat(view.get("credential_configured")).isEqualTo(true);
        assertThat((String) view.get("credential_hint")).isEqualTo("****cret");
        assertThat(view.values()).noneMatch(value -> "ghp_topsecret".equals(value));
    }

    @Test
    void aBearerServerWithoutATokenIsRejected() {
        assertThatThrownBy(() -> admin.create(install("github", null)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.param()).isEqualTo("token");
                });
    }

    @Test
    void aDisabledServerMayBeInstalledAheadOfItsToken() {
        McpAdminService.ServerInput input = new McpAdminService.ServerInput("github", null, null,
                null, null, null, null, null, null, null, null, null, null, false);

        Map<String, Object> view = admin.create(input);

        assertThat(view.get("slug")).isEqualTo("github");
        assertThat(view.get("enabled")).isEqualTo(false);
        assertThat(view.get("credential_configured")).isEqualTo(false);
    }

    @Test
    void aDuplicateSlugIsAConflict() {
        when(servers.findBySlug("github")).thenReturn(Optional.of(new McpServer()));

        assertThatThrownBy(() -> admin.create(install("github", "ghp_x")))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(409));
    }

    @Test
    void plaintextHttpToARemoteHostIsRejected() {
        McpAdminService.ServerInput input = new McpAdminService.ServerInput(null, "custom",
                "Custom", null, null, "http://example.com/mcp", "streamable_http", "none", null,
                null, null, null, null, null);

        assertThatThrownBy(() -> admin.create(input))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.param()).isEqualTo("url");
                });
    }

    @Test
    void httpsOnALoopbackAddressIsAllowed() {
        McpAdminService.ServerInput input = new McpAdminService.ServerInput(null, "local",
                "Local", null, null, "http://127.0.0.1:9000/mcp", "streamable_http", "none", null,
                null, null, null, null, null);

        Map<String, Object> view = admin.create(input);

        assertThat(view.get("url")).isEqualTo("http://127.0.0.1:9000/mcp");
        assertThat(view.get("credential_configured")).isEqualTo(false);
    }

    @Test
    void aLinkLocalAddressIsRejected() {
        McpAdminService.ServerInput input = new McpAdminService.ServerInput(null, "meta",
                "Metadata", null, null, "https://169.254.169.254/latest/meta-data",
                "streamable_http", "none", null, null, null, null, null, null);

        assertThatThrownBy(() -> admin.create(input))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.param()).isEqualTo("url");
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotateReplacesTheCredentialAndTheHintFollows() {
        McpServer existing = new McpServer("github", "GitHub", "https://api.githubcopilot.com/mcp");
        existing.setId(7L);
        existing.setAuthType(McpAuthType.BEARER);
        when(servers.findById(7L)).thenReturn(Optional.of(existing));

        Map<String, Object> view = admin.rotate(7L, "ghp_newtoken");

        assertThat((String) view.get("credential_hint")).isEqualTo("****oken");
        assertThat(cipher.decrypt(existing.getCredentialCipher())).isEqualTo("ghp_newtoken");
    }

    @Test
    void rotateWithoutATokenIsBadRequest() {
        when(servers.findById(7L)).thenReturn(Optional.of(new McpServer()));

        assertThatThrownBy(() -> admin.rotate(7L, "  "))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.param()).isEqualTo("token");
                });
    }

    @Test
    void theCatalogueMarksWhatIsAlreadyInstalled() {
        when(servers.findAllByOrderBySlugAsc())
                .thenReturn(java.util.List.of(new McpServer("github", "GitHub", "https://x")));

        assertThat(admin.catalogue()).anySatisfy(row -> {
            if ("github".equals(row.get("slug"))) {
                assertThat(row.get("installed")).isEqualTo(true);
            }
        });
    }
}
