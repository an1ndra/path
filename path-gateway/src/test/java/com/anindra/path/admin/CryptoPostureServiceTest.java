package com.anindra.path.admin;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.security.Security;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The posture endpoint is an audit aid, so the test guards the invariants an auditor
 * would check: it must not throw on an exotic JVM, and it must never claim hybrid TLS
 * when the JVM's own supported group list does not contain a hybrid group.
 */
class CryptoPostureServiceTest {

    private final CryptoPostureService posture = new CryptoPostureService();

    @Test
    @SuppressWarnings("unchecked")
    void snapshotReportsTlsAndPqcWithoutFailing() {
        Map<String, Object> out = posture.snapshot();

        assertThat(out).containsKeys("java_version", "tls", "pqc", "warnings", "notes", "reference");
        assertThat(out.get("reference")).isEqualTo("docs/CRYPTO.md");
        assertThatCode(() -> Instant.parse((String) out.get("checked_at"))).doesNotThrowAnyException();

        Map<String, Object> tls = (Map<String, Object>) out.get("tls");
        List<String> groups = (List<String>) tls.get("supported_named_groups");
        boolean anyHybrid = groups.stream().anyMatch(g -> g.toUpperCase(Locale.ROOT).contains("MLKEM"));
        assertThat(tls.get("hybrid_key_exchange")).isEqualTo(anyHybrid);

        Map<String, Object> pqc = (Map<String, Object>) out.get("pqc");
        boolean kemInstalled = Security.getAlgorithms("KEM").stream()
                .anyMatch(a -> a.toUpperCase(Locale.ROOT).startsWith("ML-KEM"));
        assertThat(pqc.get("ml_kem")).isEqualTo(kemInstalled);

        List<String> warnings = (List<String>) out.get("warnings");
        if (!anyHybrid) {
            assertThat(warnings).anyMatch(w -> w.contains("JEP 527"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void supportedGroupsAreReadableOnThisJvm() throws Exception {
        // A guard for the probe itself: getSupportedSSLParameters is the only public API
        // that reveals whether JSSE knows a hybrid group.
        Set<String> groups = Set.copyOf(List.of(
                SSLContext.getDefault().getSupportedSSLParameters().getNamedGroups()));
        assertThat(groups).isNotEmpty();
        assertThat(posture.snapshot()).isNotNull();
    }
}
