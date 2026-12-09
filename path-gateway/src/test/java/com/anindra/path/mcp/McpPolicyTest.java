package com.anindra.path.mcp;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Allowlists decide which tools a key can reach, so the matching rules are tested directly
 * rather than only through the gateway: a blank list means everything, an exact value means
 * that one, and a trailing star is a prefix.
 */
class McpPolicyTest {

    @Test
    void blankMeansEverything() {
        assertThat(McpPolicy.allows(null, "github__create_issue")).isTrue();
        assertThat(McpPolicy.allows("", "github__create_issue")).isTrue();
        assertThat(McpPolicy.allows("   ", "anything")).isTrue();
    }

    @Test
    void exactValuesMatch() {
        assertThat(McpPolicy.allows("github,linear", "github")).isTrue();
        assertThat(McpPolicy.allows("github,linear", "linear", "linear__x")).isTrue();
        assertThat(McpPolicy.allows("github,linear", "sentry")).isFalse();
    }

    @Test
    void aTrailingStarIsAPrefix() {
        assertThat(McpPolicy.allows("github__*", "github__list_issues")).isTrue();
        assertThat(McpPolicy.allows("github__*", "github__create_issue")).isTrue();
        assertThat(McpPolicy.allows("github__*", "gitlab__list_issues")).isFalse();
        assertThat(McpPolicy.allows("cloudflare-*", "cloudflare-observability")).isTrue();
        assertThat(McpPolicy.allows("cloudflare-*", "github")).isFalse();
    }

    @Test
    void matchingIgnoresCaseAndPadding() {
        assertThat(McpPolicy.allows(" GitHub ", "github")).isTrue();
        assertThat(McpPolicy.allows("GITHUB__*", "github__list_issues")).isTrue();
    }

    @Test
    void anyCandidateCanSatisfyThePattern() {
        // A key allowed the bare tool name also reaches it through the namespace.
        assertThat(McpPolicy.allows("list_issues", "github__list_issues", "list_issues")).isTrue();
    }
}
