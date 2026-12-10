package com.anindra.path.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * The built-in catalogue of remote MCP servers, read from {@code mcp/catalogue/*.json}.
 *
 * <p>It is data, not code, for a reason: a vendor changes its endpoint or auth mode far
 * more often than Path ships a release, and an operator should be able to read the file
 * and see exactly what "Install" will do before they click it. Entries are starting
 * points, not promises — the admin probe is what verifies one against the live service.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class McpCatalogueService {

    private static final String PATTERN = "classpath*:mcp/catalogue/*.json";

    private final ObjectMapper mapper;

    private volatile List<McpCatalogueEntry> cached;

    public List<McpCatalogueEntry> entries() {
        List<McpCatalogueEntry> local = cached;
        if (local != null) {
            return local;
        }
        List<McpCatalogueEntry> loaded = new ArrayList<>();
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver()
                    .getResources(PATTERN);
            for (Resource resource : resources) {
                try (InputStream in = resource.getInputStream()) {
                    McpCatalogueEntry entry = mapper.readValue(in, McpCatalogueEntry.class);
                    validate(entry, resource.getFilename());
                    loaded.add(entry);
                } catch (Exception e) {
                    // A broken catalogue file must not stop the gateway from booting; the
                    // entry simply does not appear and the log says which file to fix.
                    log.warn("Skipping MCP catalogue file {}: {}", resource.getFilename(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("Could not read the MCP catalogue: {}", e.getMessage());
        }
        loaded.sort(Comparator.comparing(McpCatalogueEntry::name, String.CASE_INSENSITIVE_ORDER));
        cached = List.copyOf(loaded);
        return cached;
    }

    public Optional<McpCatalogueEntry> find(String slug) {
        return entries().stream().filter(e -> e.slug().equals(slug)).findFirst();
    }

    private static void validate(McpCatalogueEntry entry, String file) {
        if (entry.slug() == null || entry.slug().isBlank()) {
            throw new IllegalArgumentException("slug is required");
        }
        if (entry.name() == null || entry.name().isBlank()) {
            throw new IllegalArgumentException("name is required");
        }
        if (entry.url() == null || !entry.url().startsWith("http")) {
            throw new IllegalArgumentException("url must be absolute");
        }
        if (!McpSlugs.isValid(entry.slug())) {
            throw new IllegalArgumentException(
                    "slug must be lower-case letters, digits and dashes: " + entry.slug());
        }
        if (entry.auth() == com.anindra.path.domain.McpAuthType.HEADER
                && (entry.header() == null || entry.header().isBlank())) {
            throw new IllegalArgumentException("header is required when auth is HEADER");
        }
    }
}
