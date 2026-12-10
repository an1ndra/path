package com.anindra.path.gateway;

import com.anindra.path.admin.AuditService;
import com.anindra.path.admin.DeletedRecordService;
import com.anindra.path.api.ApiException;
import com.anindra.path.domain.IpObservation;
import com.anindra.path.domain.IpRule;
import com.anindra.path.repo.IpObservationRepository;
import com.anindra.path.repo.IpRuleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * IP allow/deny rules for the console and the public API.
 *
 * <p>Deny wins over allow. Allow rules are optional: a scope only becomes an allowlist
 * when at least one active allow rule exists, so an empty rule table never locks the
 * operator out. Rules are cached for a few seconds; a create/delete invalidates this
 * node immediately and other replicas pick it up within the TTL.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class IpAccessService {

    public record Decision(boolean allowed, String code, String message) {
        static Decision allow() {
            return new Decision(true, null, null);
        }
    }

    private record CompiledRule(IpRule rule, Cidr cidr) {
    }

    private record CachedRules(List<CompiledRule> rules, Instant loadedAt) {
    }

    private static final Duration CACHE_TTL = Duration.ofSeconds(5);
    private static final Duration OBSERVE_INTERVAL = Duration.ofMinutes(1);
    private static final int MAX_NOTE = 255;

    private final IpRuleRepository rules;
    private final DeletedRecordService deletedRecords;
    private final IpObservationRepository observations;
    private final AuditService audit;
    private final AtomicReference<CachedRules> cache = new AtomicReference<>();
    private final ConcurrentHashMap<String, Long> lastObserved = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------ request path

    public Decision check(String ip, String scope) {
        if (ip == null || ip.isBlank() || !validLiteral(ip)) {
            return Decision.allow();
        }
        List<CompiledRule> active = activeRules();
        if (active.isEmpty()) {
            return Decision.allow();
        }
        InetAddress address;
        try {
            address = InetAddress.getByName(ip);
        } catch (Exception e) {
            return Decision.allow();
        }

        boolean hasAllow = false;
        boolean matchedAllow = false;
        for (CompiledRule compiled : active) {
            String ruleScope = compiled.rule().getScope();
            if (!"all".equals(ruleScope) && !scope.equals(ruleScope)) {
                continue;
            }
            if ("allow".equals(compiled.rule().getAction())) {
                hasAllow = true;
            }
            if (!compiled.cidr().contains(address)) {
                continue;
            }
            if ("deny".equals(compiled.rule().getAction())) {
                return new Decision(false, "ip_blocked",
                        "This address is blocked by an administrator.");
            }
            matchedAllow = true;
        }
        if (hasAllow && !matchedAllow) {
            return new Decision(false, "ip_not_allowed",
                    "This address is not on the console/API allowlist.");
        }
        return Decision.allow();
    }

    /**
     * Records at most one observation per address per minute. A failure here must never
     * turn a working request into a 500, so everything is swallowed after logging.
     */
    public void observe(String ip, String scope, String country, String userAgent) {
        if (ip == null || ip.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long previous = lastObserved.get(ip);
        if (previous != null && now - previous < OBSERVE_INTERVAL.toMillis()) {
            return;
        }
        lastObserved.put(ip, now);
        try {
            IpObservation observation = observations.findById(ip).orElseGet(() -> {
                IpObservation created = new IpObservation();
                created.setIp(ip);
                created.setFirstSeen(Instant.ofEpochMilli(now));
                return created;
            });
            observation.setScope(scope);
            if (country != null && !country.isBlank()) {
                observation.setCountry(truncate(country, 16));
            }
            if (userAgent != null && !userAgent.isBlank()) {
                observation.setUserAgent(truncate(userAgent, 255));
            }
            observation.setLastSeen(Instant.ofEpochMilli(now));
            observation.setRequests(observation.getRequests() + 1);
            observations.save(observation);
        } catch (Exception e) {
            log.debug("Could not record IP observation for {}: {}", ip, e.getMessage());
        }
    }

    // ------------------------------------------------------------------ admin

    public List<Map<String, Object>> listRules() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (IpRule rule : rules.findAllByOrderByCreatedAtDesc()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rule.getId());
            row.put("cidr", rule.getCidr());
            row.put("scope", rule.getScope());
            row.put("action", rule.getAction());
            row.put("note", rule.getNote());
            row.put("enabled", rule.isEnabled());
            row.put("expires_at", rule.getExpiresAt() == null ? null : rule.getExpiresAt().toString());
            row.put("expired", rule.getExpiresAt() != null && rule.getExpiresAt().isBefore(Instant.now()));
            row.put("created_by", rule.getCreatedBy());
            row.put("created_at", rule.getCreatedAt() == null ? null : rule.getCreatedAt().toString());
            out.add(row);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> createRule(String cidr, String scope, String action, String note,
                                          Instant expiresAt, String createdBy) {
        Cidr parsed = Cidr.parse(cidr);
        String normalizedScope = normalizeScope(scope);
        String normalizedAction = normalizeAction(action);
        if (expiresAt != null && expiresAt.isBefore(Instant.now())) {
            throw ApiException.badRequest("'expires_at' must be in the future.", "expires_at");
        }
        IpRule rule = new IpRule();
        rule.setCidr(parsed.text());
        rule.setScope(normalizedScope);
        rule.setAction(normalizedAction);
        rule.setNote(note == null ? null : truncate(note.trim(), MAX_NOTE));
        rule.setEnabled(true);
        rule.setExpiresAt(expiresAt);
        rule.setCreatedBy(createdBy == null ? "admin" : createdBy);
        rule.setCreatedAt(Instant.now());
        rules.save(rule);
        invalidate();
        audit.record("ip-rule.create", rule.getCidr(), Map.of(
                "cidr", rule.getCidr(), "scope", rule.getScope(), "action", rule.getAction()));
        return listRules().stream()
                .filter(row -> rule.getId().equals(row.get("id")))
                .findFirst().orElseThrow();
    }

    @Transactional
    public Map<String, Object> setEnabled(Long id, boolean enabled) {
        IpRule rule = rules.findById(id)
                .orElseThrow(() -> ApiException.notFound("No IP rule with id " + id, "ip_rule_not_found"));
        rule.setEnabled(enabled);
        rules.save(rule);
        invalidate();
        audit.record(enabled ? "ip-rule.enable" : "ip-rule.disable", rule.getCidr(),
                Map.of("cidr", rule.getCidr(), "enabled", enabled));
        return listRules().stream()
                .filter(row -> rule.getId().equals(row.get("id")))
                .findFirst().orElseThrow();
    }

    @Transactional
    public void deleteRule(Long id) {
        IpRule rule = rules.findById(id)
                .orElseThrow(() -> ApiException.notFound("No IP rule with id " + id, "ip_rule_not_found"));
        deletedRecords.captureIpRule(rule);
        rules.delete(rule);
        invalidate();
        audit.record("ip-rule.delete", rule.getCidr(), Map.of("cidr", rule.getCidr()));
    }

    public List<Map<String, Object>> listObservations(int limit) {
        int capped = Math.max(1, Math.min(limit, 500));
        List<Map<String, Object>> out = new ArrayList<>();
        for (IpObservation observation : observations.findAllByOrderByLastSeenDesc(PageRequest.of(0, capped))) {
            Decision decision = check(observation.getIp(),
                    "admin".equals(observation.getScope()) ? "admin" : "api");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ip", observation.getIp());
            row.put("scope", observation.getScope());
            row.put("country", observation.getCountry());
            row.put("user_agent", observation.getUserAgent());
            row.put("first_seen", observation.getFirstSeen() == null ? null : observation.getFirstSeen().toString());
            row.put("last_seen", observation.getLastSeen() == null ? null : observation.getLastSeen().toString());
            row.put("requests", observation.getRequests());
            row.put("blocked", !decision.allowed());
            row.put("block_reason", decision.code());
            out.add(row);
        }
        return out;
    }

    // ------------------------------------------------------------------ internals

    private List<CompiledRule> activeRules() {
        CachedRules cached = cache.get();
        if (cached != null && cached.loadedAt().plus(CACHE_TTL).isAfter(Instant.now())) {
            return cached.rules();
        }
        synchronized (this) {
            cached = cache.get();
            if (cached != null && cached.loadedAt().plus(CACHE_TTL).isAfter(Instant.now())) {
                return cached.rules();
            }
            List<CompiledRule> compiled = new ArrayList<>();
            Instant now = Instant.now();
            for (IpRule rule : rules.findByEnabledTrue()) {
                if (rule.getExpiresAt() != null && rule.getExpiresAt().isBefore(now)) {
                    continue;
                }
                try {
                    compiled.add(new CompiledRule(rule, Cidr.parse(rule.getCidr())));
                } catch (RuntimeException e) {
                    log.warn("Ignoring invalid IP rule {} '{}': {}", rule.getId(), rule.getCidr(), e.getMessage());
                }
            }
            cache.set(new CachedRules(List.copyOf(compiled), now));
            return compiled;
        }
    }

    /** Drop the cache after a rule change; also used by tests. */
    public void invalidate() {
        cache.set(null);
        lastObserved.clear();
    }

    private static String normalizeScope(String scope) {
        String value = scope == null ? "" : scope.trim().toLowerCase();
        if (!value.equals("admin") && !value.equals("api") && !value.equals("all")) {
            throw ApiException.badRequest("'scope' must be admin, api or all.", "scope");
        }
        return value;
    }

    private static String normalizeAction(String action) {
        String value = action == null ? "" : action.trim().toLowerCase();
        if (!value.equals("allow") && !value.equals("deny")) {
            throw ApiException.badRequest("'action' must be allow or deny.", "action");
        }
        return value;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static boolean validLiteral(String value) {
        return value.matches("[0-9a-fA-F:.]+");
    }

    /** True when {@code ip} is inside {@code cidr}; used by per-key allowlists. */
    public static boolean matches(String cidr, String ip) {
        try {
            return Cidr.parse(cidr).contains(InetAddress.getByName(ip));
        } catch (Exception e) {
            return false;
        }
    }

    /** A parsed IPv4/IPv6 network. Prefix 0 is rejected so a rule cannot silently block everything. */
    static final class Cidr {
        private final String text;
        private final byte[] network;
        private final int prefix;

        private Cidr(String text, byte[] network, int prefix) {
            this.text = text;
            this.network = network;
            this.prefix = prefix;
        }

        static Cidr parse(String value) {
            if (value == null || value.isBlank()) {
                throw ApiException.badRequest("'cidr' is required.", "cidr");
            }
            String raw = value.trim();
            String[] parts = raw.split("/", -1);
            if (parts.length > 2 || parts[0].isBlank() || !validLiteral(parts[0])) {
                throw ApiException.badRequest(
                        "'cidr' must be an IPv4/IPv6 address or CIDR, e.g. 203.0.113.0/24.", "cidr");
            }
            InetAddress address;
            try {
                address = InetAddress.getByName(parts[0]);
            } catch (Exception e) {
                throw ApiException.badRequest("'cidr' is not a valid IP address.", "cidr");
            }
            byte[] bytes = address.getAddress();
            int max = bytes.length * 8;
            int prefix = max;
            if (parts.length == 2) {
                try {
                    prefix = Integer.parseInt(parts[1]);
                } catch (NumberFormatException e) {
                    throw ApiException.badRequest("'cidr' prefix must be a number.", "cidr");
                }
            }
            if (prefix < 1 || prefix > max) {
                throw ApiException.badRequest(
                        "'cidr' prefix must be between 1 and " + max + ".", "cidr");
            }
            byte[] network = bytes.clone();
            for (int i = 0; i < network.length; i++) {
                int bits = prefix - i * 8;
                if (bits <= 0) {
                    network[i] = 0;
                } else if (bits < 8) {
                    network[i] = (byte) (network[i] & (0xFF << (8 - bits)));
                }
            }
            return new Cidr(raw, network, prefix);
        }

        String text() {
            return text;
        }

        boolean contains(InetAddress address) {
            byte[] candidate = address.getAddress();
            if (candidate.length != network.length) {
                return false;
            }
            int full = prefix / 8;
            int remainder = prefix % 8;
            for (int i = 0; i < full; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            if (remainder > 0) {
                int mask = 0xFF << (8 - remainder);
                if ((candidate[full] & mask) != (network[full] & mask)) {
                    return false;
                }
            }
            return true;
        }
    }
}
