package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.AdminToken;
import com.anindra.path.domain.Project;
import com.anindra.path.gateway.ApiKeyService;
import com.anindra.path.repo.AdminTokenRepository;
import com.anindra.path.repo.ClientKeyRepository;
import com.anindra.path.repo.ProjectRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Projects group keys and usage; admin tokens carry read or read+write scopes. */
@Service
@RequiredArgsConstructor
public class TenancyService {

    public record Principal(String name, Set<String> scopes) {
        public boolean canWrite() {
            return scopes.contains("write");
        }
    }

    public record CreatedToken(AdminToken token, String plaintext) {
    }

    private static final String ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ProjectRepository projects;
    private final AdminTokenRepository tokens;
    private final ClientKeyRepository keys;
    private final com.anindra.path.gateway.UsageService usage;
    private final DeletedRecordService deletedRecords;

    // ------------------------------------------------------------- projects

    public Map<String, Object> projectSummary(Long projectId) {
        Project project = projects.findById(projectId)
                .orElseThrow(() -> ApiException.notFound("No project with id " + projectId, "project_not_found"));
        java.time.Instant dayStart = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                .atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        java.time.Instant monthStart = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                .withDayOfMonth(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", project.getSlug());
        out.put("key_count", keys.findByProjectIdOrderByCreatedAtDesc(projectId).size());
        out.put("spend_today_usd", usage.spendForProject(projectId, dayStart));
        out.put("spend_month_usd", usage.spendForProject(projectId, monthStart));
        out.put("spend_total_usd", usage.spendForProject(projectId, java.time.Instant.EPOCH));
        out.put("credit_limit_usd", project.getCreditLimitUsd());
        out.put("daily_limit_usd", project.getDailyLimitUsd());
        out.put("monthly_limit_usd", project.getMonthlyLimitUsd());
        out.put("rpm_limit", project.getRpmLimit());
        out.put("max_concurrent_requests", project.getMaxConcurrentRequests());
        return out;
    }

    public List<Map<String, Object>> listProjects() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Project project : projects.findAllByOrderBySlugAsc()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", project.getId());
            row.put("slug", project.getSlug());
            row.put("name", project.getName());
            row.put("created_at", project.getCreatedAt().toString());
            row.put("credit_limit_usd", project.getCreditLimitUsd());
            row.put("daily_limit_usd", project.getDailyLimitUsd());
            row.put("monthly_limit_usd", project.getMonthlyLimitUsd());
            row.put("rpm_limit", project.getRpmLimit());
            row.put("max_concurrent_requests", project.getMaxConcurrentRequests());
            row.put("key_count", keys.findByProjectIdOrderByCreatedAtDesc(project.getId()).size());
            out.add(row);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> createProject(String slug, String name,
                                             java.math.BigDecimal creditLimit,
                                             java.math.BigDecimal dailyLimit,
                                             java.math.BigDecimal monthlyLimit,
                                             Integer rpmLimit, Integer maxConcurrentRequests) {
        if (slug == null || slug.isBlank()) {
            throw ApiException.badRequest("slug is required", "slug");
        }
        if (projects.findBySlug(slug.trim()).isPresent()) {
            throw new ApiException(409, "invalid_request_error", "project_exists",
                    "A project with slug '" + slug + "' already exists.");
        }
        Project project = new Project(slug.trim().toLowerCase(),
                name == null || name.isBlank() ? slug.trim() : name.trim());
        project.setCreditLimitUsd(creditLimit);
        project.setDailyLimitUsd(dailyLimit);
        project.setMonthlyLimitUsd(monthlyLimit);
        project.setRpmLimit(positive(rpmLimit, "rpm_limit"));
        project.setMaxConcurrentRequests(positive(maxConcurrentRequests, "max_concurrent_requests"));
        projects.save(project);
        return listProjects().stream()
                .filter(p -> project.getId().equals(p.get("id")))
                .findFirst().orElseThrow();
    }

    @Transactional
    public Map<String, Object> updateProjectLimits(Long id, java.math.BigDecimal creditLimit,
                                                   java.math.BigDecimal dailyLimit,
                                                   java.math.BigDecimal monthlyLimit,
                                                   Integer rpmLimit, Integer maxConcurrentRequests) {
        Project project = projects.findById(id)
                .orElseThrow(() -> ApiException.notFound("No project with id " + id, "project_not_found"));
        if (creditLimit != null) {
            project.setCreditLimitUsd(creditLimit);
        }
        if (dailyLimit != null) {
            project.setDailyLimitUsd(dailyLimit);
        }
        if (monthlyLimit != null) {
            project.setMonthlyLimitUsd(monthlyLimit);
        }
        if (rpmLimit != null) {
            project.setRpmLimit(positive(rpmLimit, "rpm_limit"));
        }
        if (maxConcurrentRequests != null) {
            project.setMaxConcurrentRequests(positive(maxConcurrentRequests, "max_concurrent_requests"));
        }
        projects.save(project);
        return projectSummary(id);
    }

    /** 0 means unlimited, so only negatives are rejected. */
    private static Integer positive(Integer value, String field) {
        if (value == null) {
            return null;
        }
        if (value < 0) {
            throw ApiException.badRequest("'" + field + "' cannot be negative.", field);
        }
        return value;
    }

    @Transactional
    public void deleteProject(Long id) {
        Project project = projects.findById(id)
                .orElseThrow(() -> ApiException.notFound("No project with id " + id, "project_not_found"));
        if (!keys.findByProjectIdOrderByCreatedAtDesc(id).isEmpty()) {
            throw new ApiException(409, "invalid_request_error", "project_not_empty",
                    "Move or delete the project's keys before deleting it.");
        }
        deletedRecords.captureProject(project);
        projects.delete(project);
    }

    // --------------------------------------------------------------- tokens

    public List<Map<String, Object>> listTokens() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AdminToken token : tokens.findAllByOrderByCreatedAtDesc()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", token.getId());
            row.put("name", token.getName());
            row.put("masked_token", token.getTokenPrefix() + "..." + token.getTokenSuffix());
            row.put("scopes", token.getScopes());
            row.put("role", roleOf(token));
            row.put("enabled", token.isEnabled());
            row.put("expires_at", token.getExpiresAt() == null ? null : token.getExpiresAt().toString());
            row.put("expired", token.getExpiresAt() != null
                    && token.getExpiresAt().isBefore(java.time.Instant.now()));
            row.put("created_at", token.getCreatedAt().toString());
            out.add(row);
        }
        return out;
    }

    @Transactional
    public CreatedToken createToken(String name, String scopes) {
        return createToken(name, scopes, null, null);
    }

    @Transactional
    public CreatedToken createToken(String name, String scopes, String role,
                                    java.time.Instant expiresAt) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("name is required", "name");
        }
        String normalizedRole = normalizeRole(role);
        String normalized = normalizedRole == null ? normalizeScopes(scopes) : scopesForRole(normalizedRole);
        if (expiresAt != null && !expiresAt.isAfter(java.time.Instant.now())) {
            throw ApiException.badRequest("'expires_at' must be in the future.", "expires_at");
        }
        String secret = "adm_" + random(40);
        AdminToken token = new AdminToken();
        token.setName(name.trim());
        token.setTokenHash(ApiKeyService.hash(secret));
        token.setTokenPrefix(secret.substring(0, 12));
        token.setTokenSuffix(secret.substring(secret.length() - 4));
        token.setScopes(normalized);
        token.setRole(normalizedRole);
        token.setExpiresAt(expiresAt);
        tokens.save(token);
        return new CreatedToken(token, secret);
    }

    @Transactional
    public Map<String, Object> revokeToken(Long id) {
        AdminToken token = tokens.findById(id)
                .orElseThrow(() -> ApiException.notFound("No token with id " + id, "token_not_found"));
        if (token.isEnabled()) {
            deletedRecords.captureToken(token);
        }
        token.setEnabled(false);
        tokens.save(token);
        return listTokens().stream().filter(t -> id.equals(t.get("id"))).findFirst().orElseThrow();
    }

    public Optional<Principal> authenticate(String rawToken) {
        return tokens.findByTokenHash(ApiKeyService.hash(rawToken))
                .filter(AdminToken::isEnabled)
                .filter(token -> token.getExpiresAt() == null
                        || token.getExpiresAt().isAfter(java.time.Instant.now()))
                .map(token -> new Principal(token.getName(),
                        token.getRole() == null ? scopesOf(token.getScopes())
                                : scopesOf(scopesForRole(token.getRole()))));
    }

    private static String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return null;
        }
        String value = role.trim().toLowerCase();
        if (!value.equals("owner") && !value.equals("admin") && !value.equals("viewer")) {
            throw ApiException.badRequest("'role' must be owner, admin or viewer.", "role");
        }
        return value;
    }

    private static String roleOf(AdminToken token) {
        return token.getRole() != null ? token.getRole()
                : scopesOf(token.getScopes()).contains("write") ? "admin" : "viewer";
    }

    private static String scopesForRole(String role) {
        return "viewer".equals(role) ? "read" : "read,write";
    }

    private static String normalizeScopes(String scopes) {
        Set<String> parsed = scopesOf(scopes);
        if (parsed.isEmpty()) {
            throw ApiException.badRequest("scopes must contain 'read' and/or 'write'", "scopes");
        }
        return parsed.stream().sorted().collect(Collectors.joining(","));
    }

    private static Set<String> scopesOf(String scopes) {
        if (scopes == null || scopes.isBlank()) {
            return Set.of("read");
        }
        return java.util.Arrays.stream(scopes.split(","))
                .map(String::trim)
                .map(String::toLowerCase)
                .filter(s -> s.equals("read") || s.equals("write"))
                .collect(Collectors.toSet());
    }

    private static String random(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
