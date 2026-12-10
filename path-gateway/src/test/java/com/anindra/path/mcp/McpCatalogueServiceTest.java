package com.anindra.path.mcp;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpCatalogue;
import com.anindra.path.domain.McpTransport;
import com.anindra.path.repo.McpCatalogueRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The catalogue is database-backed: the JSON files shipped in the jar are the seed, and
 * once a row exists the database wins. These tests pin that behaviour, plus the admin CRUD
 * the console relies on.
 */
class McpCatalogueServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private McpCatalogueRepository repo;
    private McpCatalogueService catalogue;
    private final Map<String, McpCatalogue> rows = new HashMap<>();

    @BeforeEach
    void setUp() {
        repo = mock(McpCatalogueRepository.class);
        when(repo.existsBySlug(any())).thenAnswer(invocation -> {
            String slug = invocation.getArgument(0);
            synchronized (rows) {
                return rows.containsKey(slug);
            }
        });
        when(repo.save(any())).thenAnswer(invocation -> {
            McpCatalogue row = invocation.getArgument(0);
            synchronized (rows) {
                rows.put(row.getSlug(), row);
            }
            return row;
        });
        when(repo.findAllByOrderByNameAsc()).thenAnswer(invocation -> {
            synchronized (rows) {
                return rows.values().stream()
                        .sorted((a, b) -> a.getName().compareToIgnoreCase(b.getName()))
                        .toList();
            }
        });
        when(repo.findBySlug(any())).thenAnswer(invocation -> {
            String slug = invocation.getArgument(0);
            synchronized (rows) {
                return Optional.ofNullable(rows.get(slug));
            }
        });
        org.mockito.Mockito.doAnswer(invocation -> {
            McpCatalogue row = invocation.getArgument(0);
            synchronized (rows) {
                rows.remove(row.getSlug());
            }
            return null;
        }).when(repo).delete(any());
        catalogue = new McpCatalogueService(repo, mapper);
    }

    @Test
    void seedsTheShippedCatalogueIntoTheDatabase() {
        List<McpCatalogueEntry> entries = catalogue.entries();

        assertThat(entries).extracting(McpCatalogueEntry::slug)
                .contains("github", "gitlab", "sentry", "linear", "firecrawl", "exa",
                        "tavily", "context7", "supabase", "posthog", "atlassian",
                        "cloudflare-api", "parallel", "slack", "airtable", "apify",
                        "terraform", "n8n", "huggingface", "gitbook", "pinecone",
                        "dovetail", "fireflies", "eraser", "mixpanel", "statsig",
                        "pagerduty", "datadog", "new-relic", "fullstory", "postman",
                        "raindrop", "discord-docs", "intercom", "monday", "wrike", "coda",
                        "resend", "rentcast", "twilio-docs", "squish", "sazabi",
                        "warpsearch", "statable", "socialapis", "rumoro", "graphos",
                        "openrouter", "planetscale", "netlify", "geoapify", "hasdata",
                        "mdn", "monte-carlo", "gtmetrix", "mrscraper", "live-web-data",
                        "mage", "incident-io", "instatus", "100www", "2captcha",
                        "2extract", "500toolbox", "a2z-tools", "acerdp", "accsly",
                        "1lookup", "3gpp-scout", "99tests", "aditus", "aft-page",
                        "agentisend", "agent-cost-hub", "africa-compliance-data",
                        "aether-layer-eu-vat", "advmcp", "agent-bayes",
                        "aevia-lca-modeler", "agent-glass", "agent-render", "aisense",
                        "aissue", "aisend", "aistrail", "runalf", "allscreenshots",
                        "aldena", "alpnai", "amzdownloader", "anam", "ankra",
                        "answerline", "ai-website-security", "aivane", "agentstack",
                        "aient-security-advisories", "ai-compute-radar", "ai-deprecations",
                        "aipaygen", "airgallery", "ai-rate-card", "anylocale",
                        "apibanana", "apexly", "apipick", "api-stable", "api-status-check",
                        "apiverve", "apiwatch", "apizone", "apkcube", "apyhub",
                        "aperiodic", "arkham", "artifactdeploy", "assemblyai",
                        "aw3-host", "audioscrape", "audexum", "assembli",
                        "astro-agents", "autopay-synairo", "bitbusca", "bitquery",
                        "bitview", "blooio", "bootify", "bot-hosting-net", "bouncelayer",
                        "boxcompute", "boring-api", "bot403", "bowmark", "brapi", "blinkbox",
                        "baizhi-agent-toolkit", "baizhi-cloud-browser", "bastrio",
                        "beamfar-website-monitoring", "beatapi", "benchleader",
                        "betterloop", "betterlytics", "bewary", "bharatlas",
                        "bastion-helix-agent-lens", "buddy", "browser-use", "browser-lol",
                        "burrowbox", "brod", "brontir", "breachedvia", "briefpanel",
                        "bugotter", "buddygeo", "cadparam", "bugsly", "capgo",
                        "calotype", "capturekit", "cardscope", "cekura", "certlocker",
                        "cheap-gpus", "checkleaked", "checkmymcp", "checkrss",
                        "carbon-forge", "chorus-host", "extension-downloader",
                        "claim-aiagenthuddle", "cleanfetch", "cleanmail", "shipcheck",
                        "clearbounce", "clevsec", "claude-api-pricing", "clarilayer",
                        "clonvo", "cloudswap", "cloudhike", "cloudbrowser-ai",
                        "cloudbrowser-tv", "cobalt", "compare-ai-cost", "compute-screener",
                        "computefirst", "condux", "cloudquell", "cloudfix", "compatlab",
                        "codexguild", "context-dev", "cronitor", "cra-switch",
                        "cookiecanary", "cooper-email", "convertfilefast", "convertlyft",
                        "contioreach-docs", "contismo", "cron-doctor",
                        "cookierisk-quickscan", "crispstats", "crawlcheck", "cuddler",
                        "casco-cve", "csv-file-tools", "dc5-whois", "cve-ledger",
                        "cve-risk-check", "cyberscore", "datamask", "cuelark-tools",
                        "cuelark-data", "ctxstore", "crustdata", "demisignal",
                        "dns-super", "docquery", "docspeed", "do0p", "distributed-risk",
                        "detent", "dialogbrain", "didit", "dev-facts-check", "docspout",
                        "deepscout", "domaincanary", "dot", "drawsql", "droiddesk",
                        "dynamic-document-api", "easy-email-verification", "earnstile",
                        "dotmira", "dokivo", "elma", "eggapi", "et-ducky",
                        "etherscan", "eqvps", "ephemeral", "enoki", "empiriolabs",
                        "enrichr", "emailit", "einvoiceengine", "eikino", "eventsend",
                        "everydata", "everyinfra", "excession-labs-cve", "ezlogs",
                        "ezstat", "faable", "fal-docs", "fastaf", "fastero", "fastgpu",
                        "extensiondash", "evidence-so", "eurovdc", "fashn",
                        "everything-fonts");
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.url()).startsWith("https://");
            assertThat(entry.transport()).isEqualTo(McpTransport.STREAMABLE_HTTP);
            assertThat(entry.auth()).isIn(McpAuthType.BEARER, McpAuthType.HEADER, McpAuthType.NONE);
            assertThat(entry.name()).isNotBlank();
            assertThat(McpSlugs.isValid(entry.slug())).isTrue();
        });
        synchronized (rows) {
            assertThat(rows).containsKey("github");
        }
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

    @Test
    void seedingNeverOverwritesAnEditedRow() {
        McpCatalogue edited = new McpCatalogue("github", "GitHub (self-hosted)", "https://ghe.example.com/mcp");
        synchronized (rows) {
            rows.put("github", edited);
        }
        // A fresh service still holds the jar seeds as data, but the DB row must win.
        McpCatalogueService fresh = new McpCatalogueService(repo, mapper);

        assertThat(fresh.find("github")).hasValueSatisfying(entry -> {
            assertThat(entry.name()).isEqualTo("GitHub (self-hosted)");
            assertThat(entry.url()).isEqualTo("https://ghe.example.com/mcp");
        });
    }

    @Test
    void adminCanAddEditAndRemoveEntries() {
        McpCatalogueService.Input input = new McpCatalogueService.Input(
                "acme", "Acme", "tools", null, "https://mcp.acme.example/mcp",
                McpTransport.STREAMABLE_HTTP, McpAuthType.HEADER, "X-Acme-Key",
                "Acme key", null, "list_*");

        McpCatalogueEntry created = catalogue.create(input);
        assertThat(created.slug()).isEqualTo("acme");
        assertThat(created.header()).isEqualTo("X-Acme-Key");
        assertThat(catalogue.find("acme")).isPresent();

        McpCatalogueService.Input renamed = new McpCatalogueService.Input(
                "acme", "Acme Renamed", "tools", null, "https://mcp.acme.example/v2",
                McpTransport.STREAMABLE_HTTP, McpAuthType.HEADER, "X-Acme-Key",
                "Acme key", null, null);
        assertThat(catalogue.update("acme", renamed).name()).isEqualTo("Acme Renamed");

        catalogue.delete("acme");
        assertThat(catalogue.find("acme")).isEmpty();
    }

    @Test
    void aDuplicateSlugIsAConflict() {
        McpCatalogueService.Input input = new McpCatalogueService.Input(
                "github", "GitHub 2", null, null, "https://example.com/mcp",
                McpTransport.STREAMABLE_HTTP, McpAuthType.BEARER, null, null, null, null);

        assertThatThrownBy(() -> catalogue.create(input))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(409));
    }

    @Test
    void plaintextHttpToARemoteHostIsRejected() {
        McpCatalogueService.Input input = new McpCatalogueService.Input(
                "plain", "Plain", null, null, "http://example.com/mcp",
                McpTransport.STREAMABLE_HTTP, McpAuthType.BEARER, null, null, null, null);

        assertThatThrownBy(() -> catalogue.create(input))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.param()).isEqualTo("url");
                });
    }
}
