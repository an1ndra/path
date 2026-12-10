package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.config.GatewayProperties;
import com.anindra.path.domain.AdminSession;
import com.anindra.path.domain.AdminUser;
import com.anindra.path.repo.AdminSessionRepository;
import com.anindra.path.repo.AdminUserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Password/GitHub login, sessions and user management for the console. */
@Service
@RequiredArgsConstructor
public class AdminAuthService {

    public record SessionResult(String token, AdminUser user) {
    }

    public record GithubProfile(String id, String login, String email) {
    }

    private static final String ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<String> ROLES = Set.of("owner", "admin", "viewer");

    private final AdminUserRepository users;
    private final AdminSessionRepository sessions;
    private final GatewayProperties props;
    private final DeletedRecordService deletedRecords;

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("setup_required", users.count() == 0);
        out.put("github_enabled", githubEnabled());
        out.put("password_enabled", true);
        return out;
    }

    public boolean githubEnabled() {
        return props.getGithub().getClientId() != null && !props.getGithub().getClientId().isBlank()
                && props.getGithub().getClientSecret() != null
                && !props.getGithub().getClientSecret().isBlank();
    }

    @Transactional
    public SessionResult setup(String username, String password) {
        if (users.count() > 0) {
            throw new ApiException(409, "invalid_request_error", "setup_complete",
                    "An administrator already exists.");
        }
        AdminUser user = newUser(username, password, "owner");
        users.save(user);
        return sessionFor(user, null, null);
    }

    @Transactional
    public SessionResult login(String username, String password, String ip, String userAgent) {
        AdminUser user = users.findByUsernameIgnoreCase(username == null ? "" : username.trim())
                .orElseThrow(AdminAuthService::invalidCredentials);
        if (!user.isEnabled() || user.getPasswordHash() == null
                || !PasswordHasher.matches(password, user.getPasswordHash())) {
            throw invalidCredentials();
        }
        user.setLastLoginAt(Instant.now());
        users.save(user);
        return sessionFor(user, ip, userAgent);
    }

    public Optional<AdminUser> authenticateSession(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String hash = sha256(rawToken.trim());
        return sessions.findById(hash)
                .filter(session -> session.getExpiresAt().isAfter(Instant.now()))
                .flatMap(session -> users.findById(session.getUserId()))
                .filter(AdminUser::isEnabled);
    }

    @Transactional
    public void logout(String rawToken) {
        if (rawToken != null && !rawToken.isBlank()) {
            sessions.deleteById(sha256(rawToken.trim()));
        }
    }

    @Transactional
    public SessionResult githubLogin(GithubProfile profile) {
        AdminUser user = users.findByGithubId(profile.id())
                .or(() -> users.findByGithubLoginIgnoreCase(profile.login()))
                .orElseGet(() -> provisionGithubUser(profile));
        if (!user.isEnabled()) {
            throw ApiException.forbidden("This user is disabled.");
        }
        user.setGithubId(profile.id());
        user.setGithubLogin(profile.login());
        if (profile.email() != null && !profile.email().isBlank()) {
            user.setEmail(profile.email());
        }
        user.setLastLoginAt(Instant.now());
        user.setUpdatedAt(Instant.now());
        users.save(user);
        return sessionFor(user, null, null);
    }

    private AdminUser provisionGithubUser(GithubProfile profile) {
        boolean first = users.count() == 0;
        String allowed = props.getGithub().getAllowedUsers();
        boolean allowlisted = allowed != null && Arrays.stream(allowed.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .anyMatch(s -> s.equalsIgnoreCase(profile.login()));
        if (!first && !allowlisted) {
            throw ApiException.forbidden(
                    "GitHub user '" + profile.login() + "' is not allowed on this gateway.");
        }
        String role = first ? "owner" : normalizeRole(props.getGithub().getDefaultRole());
        AdminUser user = new AdminUser();
        user.setUsername(uniqueUsername(profile.login()));
        user.setRole(role);
        user.setEmail(profile.email());
        user.setGithubLogin(profile.login());
        user.setGithubId(profile.id());
        user.setEnabled(true);
        user.setCreatedAt(Instant.now());
        return users.save(user);
    }

    // ------------------------------------------------------------- user management

    public List<Map<String, Object>> listUsers() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AdminUser user : users.findAllByOrderByUsernameAsc()) {
            out.add(view(user));
        }
        return out;
    }

    public Optional<AdminUser> findById(Long id) {
        return users.findById(id);
    }

    public Map<String, Object> view(AdminUser user) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", user.getId());
        row.put("username", user.getUsername());
        row.put("role", user.getRole());
        row.put("email", user.getEmail());
        row.put("github_login", user.getGithubLogin());
        row.put("enabled", user.isEnabled());
        row.put("has_password", user.getPasswordHash() != null);
        row.put("created_at", user.getCreatedAt() == null ? null : user.getCreatedAt().toString());
        row.put("last_login_at", user.getLastLoginAt() == null ? null : user.getLastLoginAt().toString());
        return row;
    }

    @Transactional
    public Map<String, Object> createUser(String username, String password, String role, String email) {
        AdminUser user = newUser(username, password, role);
        user.setEmail(email == null || email.isBlank() ? null : email.trim());
        users.save(user);
        return listUsers().stream()
                .filter(row -> user.getId().equals(row.get("id")))
                .findFirst().orElseThrow();
    }

    @Transactional
    public Map<String, Object> updateUser(Long id, String password, String role, Boolean enabled,
                                          String email) {
        AdminUser user = users.findById(id)
                .orElseThrow(() -> ApiException.notFound("No user with id " + id, "user_not_found"));
        if (password != null && !password.isBlank()) {
            validatePassword(password);
            user.setPasswordHash(PasswordHasher.hash(password));
        }
        if (role != null) {
            user.setRole(normalizeRole(role));
        }
        if (enabled != null) {
            if (!enabled && "owner".equals(user.getRole())
                    && users.countByRoleAndEnabledTrue("owner") <= 1) {
                throw ApiException.badRequest("The last enabled owner cannot be disabled.", "enabled");
            }
            user.setEnabled(enabled);
        }
        if (email != null) {
            user.setEmail(email.isBlank() ? null : email.trim());
        }
        user.setUpdatedAt(Instant.now());
        users.save(user);
        return listUsers().stream()
                .filter(row -> id.equals(row.get("id")))
                .findFirst().orElseThrow();
    }

    @Transactional
    public void deleteUser(Long id, Long actorId) {
        AdminUser user = users.findById(id)
                .orElseThrow(() -> ApiException.notFound("No user with id " + id, "user_not_found"));
        if (id.equals(actorId)) {
            throw ApiException.badRequest("You cannot delete your own account.", "id");
        }
        if ("owner".equals(user.getRole()) && users.countByRoleAndEnabledTrue("owner") <= 1) {
            throw ApiException.badRequest("The last owner cannot be deleted.", "id");
        }
        deletedRecords.captureAdminUser(user);
        sessions.findByUserId(id).forEach(sessions::delete);
        users.delete(user);
    }

    public Set<String> scopesFor(AdminUser user) {
        return "viewer".equals(user.getRole()) ? Set.of("read") : Set.of("read", "write");
    }

    // ------------------------------------------------------------- internals

    private SessionResult sessionFor(AdminUser user, String ip, String userAgent) {
        String raw = "sess_" + random(48);
        AdminSession session = new AdminSession();
        session.setTokenHash(sha256(raw));
        session.setUserId(user.getId());
        session.setCreatedAt(Instant.now());
        session.setExpiresAt(Instant.now().plus(props.getSessionTtl()));
        session.setLastSeenAt(Instant.now());
        session.setIp(ip);
        session.setUserAgent(userAgent == null ? null
                : userAgent.substring(0, Math.min(userAgent.length(), 255)));
        sessions.save(session);
        return new SessionResult(raw, user);
    }

    private AdminUser newUser(String username, String password, String role) {
        String name = validateUsername(username);
        validatePassword(password);
        if (users.findByUsernameIgnoreCase(name).isPresent()) {
            throw new ApiException(409, "invalid_request_error", "user_exists",
                    "A user with that username already exists.");
        }
        AdminUser user = new AdminUser();
        user.setUsername(name);
        user.setPasswordHash(PasswordHasher.hash(password));
        user.setRole(normalizeRole(role));
        user.setEnabled(true);
        user.setCreatedAt(Instant.now());
        return user;
    }

    private String uniqueUsername(String githubLogin) {
        String base = githubLogin == null || githubLogin.isBlank() ? "github-user"
                : githubLogin.replaceAll("[^A-Za-z0-9._-]", "-");
        String candidate = base;
        int suffix = 2;
        while (users.findByUsernameIgnoreCase(candidate).isPresent()) {
            candidate = base + "-" + suffix++;
        }
        return candidate;
    }

    private static String validateUsername(String username) {
        String value = username == null ? "" : username.trim();
        if (!value.matches("[A-Za-z0-9._-]{3,64}")) {
            throw ApiException.badRequest(
                    "'username' must be 3-64 characters of letters, digits, dot, dash or underscore.",
                    "username");
        }
        return value;
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < 10) {
            throw ApiException.badRequest("'password' must be at least 10 characters.", "password");
        }
    }

    private static String normalizeRole(String role) {
        String value = role == null || role.isBlank() ? "viewer" : role.trim().toLowerCase(Locale.ROOT);
        if (!ROLES.contains(value)) {
            throw ApiException.badRequest("'role' must be owner, admin or viewer.", "role");
        }
        return value;
    }

    private static ApiException invalidCredentials() {
        return ApiException.unauthorized("Invalid username or password.", "invalid_credentials");
    }

    private static String random(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    @Scheduled(fixedDelay = 3_600_000)
    @Transactional
    void purgeExpiredSessions() {
        sessions.deleteByExpiresAtBefore(Instant.now());
    }
}
