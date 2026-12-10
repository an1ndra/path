package com.anindra.path.mcp;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpCatalogue;
import com.anindra.path.domain.McpTransport;
import com.anindra.path.repo.McpCatalogueRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The catalogue of known remote MCP servers an admin can install from.
 *
 * <p>Templates live in the {@code mcp_catalogue} table. The JSON files shipped in the jar
 * ({@code mcp/catalogue/*.json}) are only the seed: on first use each file whose slug is
 * not yet in the table is inserted, and from then on the database rows are the catalogue —
 * an admin can correct a vendor's endpoint, add a template or remove one without a
 * redeploy. Seeding never overwrites a row an admin has edited.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class McpCatalogueService {

    private static final String PATTERN = "classpath*:mcp/catalogue/*.json";

    private final McpCatalogueRepository catalogue;
    private final ObjectMapper mapper;

    /** What an admin sends to create or edit a template. */
    @com.fasterxml.jackson.databind.annotation.JsonNaming(
            com.fasterxml.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Input(String slug, String name, String category, String docs,
                        String url,
                        @com.fasterxml.jackson.annotation.JsonAlias("transport") McpTransport transport,
                        @com.fasterxml.jackson.annotation.JsonAlias("auth") McpAuthType auth,
                        @com.fasterxml.jackson.annotation.JsonAlias("authHeader") String authHeader,
                        @com.fasterxml.jackson.annotation.JsonAlias("tokenLabel") String tokenLabel,
                        @com.fasterxml.jackson.annotation.JsonAlias("notes") String notes,
                        @com.fasterxml.jackson.annotation.JsonAlias("toolAllowlist") String toolAllowlist) {
    }

    @Transactional
    public List<McpCatalogueEntry> entries() {
        seedMissing();
        List<McpCatalogueEntry> out = new ArrayList<>();
        for (McpCatalogue row : catalogue.findAllByOrderByNameAsc()) {
            out.add(toEntry(row));
        }
        return List.copyOf(out);
    }

    @Transactional
    public Optional<McpCatalogueEntry> find(String slug) {
        seedMissing();
        return catalogue.findBySlug(slug).map(this::toEntry);
    }

    @Transactional
    public McpCatalogueEntry create(Input in) {
        seedMissing();
        String slug = requireSlug(in.slug());
        if (catalogue.existsBySlug(slug)) {
            throw new ApiException(409, "invalid_request_error", "mcp_catalogue_exists",
                    "A catalogue entry with slug '" + slug + "' already exists.");
        }
        McpCatalogue row = new McpCatalogue();
        apply(row, in, slug);
        return toEntry(catalogue.save(row));
    }

    @Transactional
    public McpCatalogueEntry update(String slug, Input in) {
        seedMissing();
        McpCatalogue row = catalogue.findBySlug(slug).orElseThrow(() ->
                ApiException.notFound("No catalogue entry with slug '" + slug + "'.",
                        "mcp_catalogue_not_found"));
        apply(row, in, row.getSlug());
        row.setUpdatedAt(Instant.now());
        return toEntry(catalogue.save(row));
    }

    @Transactional
    public void delete(String slug) {
        seedMissing();
        McpCatalogue row = catalogue.findBySlug(slug).orElseThrow(() ->
                ApiException.notFound("No catalogue entry with slug '" + slug + "'.",
                        "mcp_catalogue_not_found"));
        catalogue.delete(row);
    }

    // ------------------------------------------------------------------ seed

    private void seedMissing() {
        for (McpCatalogueEntry entry : seedEntries()) {
            if (!catalogue.existsBySlug(entry.slug())) {
                McpCatalogue row = new McpCatalogue();
                row.setSlug(entry.slug());
                row.setName(entry.name());
                row.setCategory(blankToNull(entry.category()));
                row.setDocsUrl(blankToNull(entry.docs()));
                row.setUrl(entry.url());
                row.setTransport(entry.transport());
                row.setAuthType(entry.auth());
                row.setAuthHeader(blankToNull(entry.header()));
                row.setTokenLabel(blankToNull(entry.tokenLabel()));
                row.setNotes(blankToNull(entry.notes()));
                row.setToolAllowlist(blankToNull(entry.toolAllowlist()));
                catalogue.save(row);
            }
        }
    }

    /** The templates shipped in the jar. Read once per process; the DB is the live copy. */
    private volatile List<McpCatalogueEntry> seeds;

    private List<McpCatalogueEntry> seedEntries() {
        List<McpCatalogueEntry> local = seeds;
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
                    // A broken seed file must not stop the gateway from booting; the row
                    // simply is not created and the log says which file to fix.
                    log.warn("Skipping MCP catalogue seed {}: {}", resource.getFilename(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("Could not read the MCP catalogue seeds: {}", e.getMessage());
        }
        seeds = List.copyOf(loaded);
        return seeds;
    }

    // ------------------------------------------------------------------ helpers

    private void apply(McpCatalogue row, Input in, String slug) {
        if (in.name() == null || in.name().isBlank()) {
            throw ApiException.badRequest("name is required.", "name");
        }
        row.setSlug(slug);
        row.setName(in.name().trim());
        row.setCategory(blankToNull(in.category()));
        row.setDocsUrl(blankToNull(in.docs()));
        row.setUrl(requireUrl(in.url()));
        row.setTransport(in.transport() == null ? McpTransport.STREAMABLE_HTTP : in.transport());
        row.setAuthType(in.auth() == null ? McpAuthType.BEARER : in.auth());
        row.setAuthHeader(blankToNull(in.authHeader()));
        if (row.getAuthType() == McpAuthType.HEADER
                && (row.getAuthHeader() == null || row.getAuthHeader().isBlank())) {
            throw ApiException.badRequest("header is required when auth is header.", "auth_header");
        }
        row.setTokenLabel(blankToNull(in.tokenLabel()));
        row.setNotes(blankToNull(in.notes()));
        row.setToolAllowlist(blankToNull(in.toolAllowlist()));
    }

    private McpCatalogueEntry toEntry(McpCatalogue row) {
        return new McpCatalogueEntry(
                row.getSlug(), row.getName(), row.getCategory(), row.getDocsUrl(), row.getUrl(),
                row.getTransport(), row.getAuthType(), row.getAuthHeader(), row.getTokenLabel(),
                row.getNotes(), row.getToolAllowlist());
    }

    private static String requireSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            throw ApiException.badRequest("slug is required.", "slug");
        }
        String value = slug.trim().toLowerCase(Locale.ROOT);
        if (!McpSlugs.isValid(value)) {
            throw ApiException.badRequest(
                    "slug must be lower-case letters, digits and dashes.", "slug");
        }
        return value;
    }

    /**
     * https anywhere, http only on loopback — the same rule a server URL follows, because a
     * template is one token away from being dialled.
     */
    private static String requireUrl(String url) {
        if (url == null || url.isBlank()) {
            throw ApiException.badRequest("url is required.", "url");
        }
        String trimmed = url.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            throw ApiException.badRequest("url must start with https:// (http:// only on loopback).", "url");
        }
        boolean loopback = lower.startsWith("http://localhost") || lower.startsWith("http://127.0.0.1")
                || lower.startsWith("http://[::1]");
        if (lower.startsWith("http://") && !loopback) {
            throw ApiException.badRequest(
                    "url must use https; http is accepted only for a loopback address.", "url");
        }
        if (lower.contains("169.254.169.254")) {
            throw ApiException.badRequest("url points at a link-local address.", "url");
        }
        return trimmed;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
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
        if (entry.auth() == McpAuthType.HEADER
                && (entry.header() == null || entry.header().isBlank())) {
            throw new IllegalArgumentException("header is required when auth is HEADER");
        }
    }
}
