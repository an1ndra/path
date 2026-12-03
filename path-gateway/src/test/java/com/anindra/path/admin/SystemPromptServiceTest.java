package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:systemprompttest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.bootstrap-demo-key=false",
        "gateway.master-key-path=./target/test-master.key"
})
class SystemPromptServiceTest {

    @Autowired
    private SystemPromptService service;

    @Autowired
    private ObjectMapper mapper;

    @BeforeEach
    void clean() {
        // A disabled save also clears the in-memory cache.
        service.save("", false);
    }

    private ObjectNode body() throws Exception {
        return (ObjectNode) mapper.readTree("""
                {"model":"gpt-4o-mini","messages":[
                  {"role":"system","content":"Caller rule."},
                  {"role":"user","content":"Hi"}
                ]}
                """);
    }

    @Test
    void prependsTheDefaultBeforeCallerSystemMessages() throws Exception {
        service.save("Gateway policy.", true);

        ObjectNode applied = service.apply(body());

        assertThat(applied.path("messages").size()).isEqualTo(3);
        assertThat(applied.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(applied.path("messages").get(0).path("content").asText())
                .isEqualTo("Gateway policy.");
        assertThat(applied.path("messages").get(1).path("content").asText())
                .isEqualTo("Caller rule.");
        assertThat(applied.path("messages").get(2).path("role").asText()).isEqualTo("user");
    }

    @Test
    void disabledPromptLeavesTheRequestUntouched() throws Exception {
        service.save("Gateway policy.", false);

        ObjectNode applied = service.apply(body());

        assertThat(applied.path("messages").size()).isEqualTo(2);
        assertThat(applied.path("messages").get(0).path("content").asText())
                .isEqualTo("Caller rule.");
        assertThat(service.view().get("text")).isEqualTo("Gateway policy.");
    }

    @Test
    void acceptLanguageSelectsStoredTranslation() throws Exception {
        service.save("Default policy.", true, java.util.Map.of(
                "hi", "हिन्दी नीति।",
                "bn", "বাংলা নীতি।",
                "zh", "中文政策。",
                "ko", "한국어 정책.",
                "ja", "日本語ポリシー。"));

        assertThat(service.apply(body(), "hi-IN,hi;q=0.9").path("messages").get(0).path("content").asText())
                .isEqualTo("हिन्दी नीति।");
        assertThat(service.apply(body(), "bn").path("messages").get(0).path("content").asText())
                .isEqualTo("বাংলা নীতি।");
        assertThat(service.apply(body(), "zh-CN").path("messages").get(0).path("content").asText())
                .isEqualTo("中文政策。");
        assertThat(service.apply(body(), "ko-KR").path("messages").get(0).path("content").asText())
                .isEqualTo("한국어 정책.");
        assertThat(service.apply(body(), "ja-JP").path("messages").get(0).path("content").asText())
                .isEqualTo("日本語ポリシー。");
        // English and unsupported languages fall back to the default text.
        assertThat(service.apply(body(), "fr-FR").path("messages").get(0).path("content").asText())
                .isEqualTo("Default policy.");
        assertThat(service.view().get("translations"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("hi", "हिन्दी नीति।");
    }

    @Test
    void aSaveImmediatelyReplacesTheCachedPrompt() {
        service.save("first", true);
        assertThat(service.activeText()).isEqualTo("first");

        service.save("second", true);
        assertThat(service.activeText()).isEqualTo("second");
    }

    @Test
    void enablingAnEmptyPromptIsRejected() {
        assertThatThrownBy(() -> service.save("  ", true))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).status()).isEqualTo(400);
    }

    @Test
    void aPromptBeyondTheOldLimitIsAccepted() {
        // 16k was too small for a full upstream prompt; 20k must round-trip.
        String longPrompt = "x".repeat(20_000);

        service.save(longPrompt, true);

        assertThat(service.activeText()).hasSize(20_000);
        assertThat(service.view().get("max_chars")).isEqualTo(SystemPromptService.MAX_CHARS);
    }

    @Test
    void promptsLongerThanTheLimitAreRejected() {
        String tooLong = "x".repeat(SystemPromptService.MAX_CHARS + 1);
        assertThatThrownBy(() -> service.save(tooLong, true))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).status()).isEqualTo(400);
    }

    @Test
    void disablingKeepsTheStoredText() {
        service.save("Gateway policy.", true);
        var view = service.save(null, false);
        assertThat(view.get("enabled")).isEqualTo(false);
        assertThat(view.get("text")).isEqualTo("Gateway policy.");
    }
}
