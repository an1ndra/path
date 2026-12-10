package com.anindra.path.mcp;

import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The catalogue is data, so the test guards the shape the admin API relies on: every entry
 * is installable (absolute URL, valid slug, an auth mode it can actually satisfy) and the
 * keys the console reads are present.
 */
class McpCatalogueServiceTest {

    private final McpCatalogueService catalogue = new McpCatalogueService(new ObjectMapper());

    @Test
    void shipsTheCommonVendors() {
        List<McpCatalogueEntry> entries = catalogue.entries();

        assertThat(entries).isNotEmpty();
        assertThat(entries).extracting(McpCatalogueEntry::slug)
                .contains("github", "gitlab", "sentry", "linear");
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.url()).startsWith("https://");
            assertThat(entry.transport()).isEqualTo(McpTransport.STREAMABLE_HTTP);
            assertThat(entry.auth()).isIn(McpAuthType.BEARER, McpAuthType.HEADER, McpAuthType.NONE);
            assertThat(entry.name()).isNotBlank();
            assertThat(McpSlugs.isValid(entry.slug())).isTrue();
        });
    }

    @Test
    void aHeaderEntryNamesItsHeader() {
        assertThat(catalogue.entries()).allSatisfy(entry -> {
            if (entry.auth() == McpAuthType.HEADER) {
                assertThat(entry.header()).isNotBlank();
            }
        });
    }

    @Test
    void findsBySlugAndMissesUnknownOnes() {
        assertThat(catalogue.find("github")).isPresent();
        assertThat(catalogue.find("nope")).isEmpty();
    }
}
