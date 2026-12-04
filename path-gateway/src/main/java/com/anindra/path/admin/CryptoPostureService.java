package com.anindra.path.admin;

import org.springframework.stereotype.Service;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.security.Security;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Read-only snapshot of the cryptographic posture of the running JVM.
 *
 * <p>This is the machine-readable half of the inventory in {@code docs/CRYPTO.md}: what
 * TLS the JVM can negotiate, whether it can offer a post-quantum key exchange, and which
 * PQC primitives are installed. Nothing here changes behaviour; it exists so an operator
 * can see the gap instead of discovering it during an audit.
 *
 * <p>The honest answer on Java 21 is that JSSE offers no hybrid group: ML-KEM is present
 * as a JCA primitive, but TLS key establishment stays classical until a JVM implements
 * RFC 10024 (JEP 527, Java 27). The warnings say so explicitly.
 */
@Service
public class CryptoPostureService {

    /** Hybrid key-exchange groups from RFC 10024 and its siblings, in preference order. */
    private static final List<String> HYBRID_GROUPS = List.of(
            "X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024");

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("java_version", System.getProperty("java.version"));
        out.put("java_vendor", System.getProperty("java.vendor"));
        out.put("checked_at", Instant.now().toString());

        String namedGroupsProperty = System.getProperty("jdk.tls.namedGroups");
        List<String> protocols = List.of();
        List<String> groups = List.of();
        boolean tlsReadable = true;
        try {
            SSLParameters defaults = SSLContext.getDefault().getDefaultSSLParameters();
            protocols = List.of(defaults.getProtocols());
            groups = List.of(SSLContext.getDefault().getSupportedSSLParameters().getNamedGroups());
        } catch (RuntimeException | java.security.NoSuchAlgorithmException | LinkageError e) {
            // An invalid jdk.tls.namedGroups override fails JSSE initialisation with
            // ExceptionInInitializerError. Report it instead of failing the admin call.
            tlsReadable = false;
        }

        List<String> hybrid = new ArrayList<>();
        for (String group : groups) {
            for (String candidate : HYBRID_GROUPS) {
                if (candidate.equalsIgnoreCase(group)) {
                    hybrid.add(candidate);
                }
            }
        }

        Map<String, Object> tls = new LinkedHashMap<>();
        tls.put("enabled_protocols", protocols);
        tls.put("supported_named_groups", groups);
        tls.put("hybrid_key_exchange", !hybrid.isEmpty());
        tls.put("hybrid_groups", hybrid);
        tls.put("tls12_enabled", protocols.contains("TLSv1.2"));
        if (namedGroupsProperty != null && !namedGroupsProperty.isBlank()) {
            tls.put("named_groups_property", namedGroupsProperty);
        }
        out.put("tls", tls);

        Set<String> kems = new TreeSet<>(Security.getAlgorithms("KEM"));
        Set<String> signatures = new TreeSet<>(Security.getAlgorithms("Signature"));
        boolean mlKem = kems.stream().anyMatch(a -> a.toUpperCase(Locale.ROOT).startsWith("ML-KEM"));
        boolean mlDsa = signatures.stream().anyMatch(a -> a.toUpperCase(Locale.ROOT).startsWith("ML-DSA"));

        Map<String, Object> pqc = new LinkedHashMap<>();
        pqc.put("kem_algorithms", kems);
        pqc.put("ml_kem", mlKem);
        pqc.put("ml_dsa", mlDsa);
        out.put("pqc", pqc);

        List<String> warnings = new ArrayList<>();
        if (!tlsReadable) {
            warnings.add("JSSE could not be initialised; check jdk.tls.namedGroups. "
                    + "Without TLS this process cannot reach an https upstream.");
        }
        if (hybrid.isEmpty()) {
            warnings.add("JSSE offers no post-quantum key exchange: every outbound TLS "
                    + "connection uses classical ECDHE. Hybrid X25519MLKEM768 needs a JVM "
                    + "that implements RFC 10024 (JEP 527, Java 27+).");
        }
        if (protocols.contains("TLSv1.2")) {
            warnings.add("TLS 1.2 is still enabled by the default SSL context and the "
                    + "gateway does not pin a minimum, so a peer can select it. The "
                    + "advisory targets TLS 1.3.");
        }
        if (!mlKem) {
            warnings.add("The JVM has no ML-KEM implementation; post-quantum key "
                    + "establishment is unavailable even with a capable peer.");
        }
        out.put("warnings", warnings);

        List<String> notes = new ArrayList<>();
        notes.add("Authentication is still classical: no publicly trusted CA issues "
                + "post-quantum certificates, so RSA/ECDSA certificate signatures remain.");
        notes.add("At-rest and hashing primitives (AES-256-GCM, SHA-256, HMAC-SHA256, "
                + "PBKDF2-HMAC-SHA256) are symmetric and not broken by quantum search.");
        out.put("notes", notes);
        out.put("reference", "docs/CRYPTO.md");
        return out;
    }
}
