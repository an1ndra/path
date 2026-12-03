package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.config.AuthFilter;
import com.anindra.path.config.GatewayProperties;
import com.anindra.path.domain.AdminUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Password and GitHub login, sessions, and user management. */
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminAuthController {

    private final AdminAuthService auth;
    private final GithubOAuthService github;
    private final GatewayProperties props;
    private final ObjectMapper mapper;
    private final AuditService audit;
    private final com.anindra.path.config.AdminAuthLimiter authLimiter;

    public record Credentials(String username, String password) {
    }

    public record UserInput(String username, String password, String role, String email) {
    }

    public record UserUpdate(String password, String role, Boolean enabled, String email) {
    }

    @GetMapping("/auth/status")
    public Map<String, Object> status() {
        return auth.status();
    }

    @PostMapping("/auth/setup")
    public Map<String, Object> setup(@RequestBody Credentials input, HttpServletRequest request) {
        limitAuthAttempts(request);
        try {
            AdminAuthService.SessionResult result = auth.setup(input.username(), input.password());
            authLimiter.onSuccess(request.getRemoteAddr());
            return sessionResponse(result, request);
        } catch (RuntimeException e) {
            authLimiter.onFailure(request.getRemoteAddr());
            throw e;
        }
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@RequestBody Credentials input, HttpServletRequest request) {
        limitAuthAttempts(request);
        try {
            AdminAuthService.SessionResult result = auth.login(input.username(), input.password(),
                    request.getRemoteAddr(), request.getHeader("User-Agent"));
            authLimiter.onSuccess(request.getRemoteAddr());
            return sessionResponse(result, request);
        } catch (RuntimeException e) {
            authLimiter.onFailure(request.getRemoteAddr());
            throw e;
        }
    }

    private void limitAuthAttempts(HttpServletRequest request) {
        long retry = authLimiter.retryAfterSeconds(request.getRemoteAddr());
        if (retry > 0) {
            throw ApiException.rateLimited(
                    "Too many failed sign-in attempts. Retry in " + retry + "s.", (int) retry);
        }
    }

    @GetMapping("/auth/me")
    public Map<String, Object> me(HttpServletRequest request) {
        AdminUser user = currentUser(request);
        Map<String, Object> out = new LinkedHashMap<>(auth.view(user));
        out.put("scopes", auth.scopesFor(user));
        return out;
    }

    @PostMapping("/auth/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        auth.logout(request.getHeader(AuthFilter.ADMIN_SESSION_HEADER));
        return Map.of("ok", true);
    }

    @GetMapping("/auth/github/start")
    public Map<String, Object> githubStart() {
        return Map.of("authorize_url", github.authorizeUrl());
    }

    @GetMapping("/auth/github/callback")
    public void githubCallback(@RequestParam(required = false) String code,
                               @RequestParam(required = false) String state,
                               HttpServletResponse response) throws IOException {
        try {
            AdminAuthService.SessionResult result = auth.githubLogin(github.callback(code, state));
            redirect(response, "session=" + result.token());
        } catch (ApiException e) {
            redirect(response, "error=" + URLEncoder.encode(e.getMessage(), StandardCharsets.UTF_8));
        }
    }

    @GetMapping("/users")
    public List<Map<String, Object>> users() {
        return auth.listUsers();
    }

    @PostMapping("/users")
    public Map<String, Object> createUser(@RequestBody UserInput input) {
        Map<String, Object> created = auth.createUser(input.username(), input.password(),
                input.role(), input.email());
        audit.record("user.create", "user:" + created.get("id"), Map.of("username", input.username()));
        return created;
    }

    @PatchMapping("/users/{id}")
    public Map<String, Object> updateUser(@PathVariable Long id, @RequestBody UserUpdate input) {
        Map<String, Object> updated = auth.updateUser(id, input.password(), input.role(),
                input.enabled(), input.email());
        audit.record("user.update", "user:" + id, Map.of(
                "role", String.valueOf(updated.get("role")),
                "enabled", String.valueOf(updated.get("enabled"))));
        return updated;
    }

    @DeleteMapping("/users/{id}")
    public Map<String, Object> deleteUser(@PathVariable Long id, HttpServletRequest request) {
        Object actor = request.getAttribute(AuthFilter.ADMIN_USER_ID_ATTR);
        auth.deleteUser(id, actor instanceof Long value ? value : null);
        audit.record("user.delete", "user:" + id, null);
        return Map.of("deleted", true, "id", id);
    }

    private Map<String, Object> sessionResponse(AdminAuthService.SessionResult result,
                                                HttpServletRequest request) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session", result.token());
        out.put("user", auth.view(result.user()));
        out.put("scopes", auth.scopesFor(result.user()));
        return out;
    }

    private AdminUser currentUser(HttpServletRequest request) {
        Object id = request.getAttribute(AuthFilter.ADMIN_USER_ID_ATTR);
        if (id instanceof Long userId) {
            return auth.findById(userId)
                    .orElseThrow(() -> ApiException.unauthorized(
                            "Your session no longer maps to a user.", "session_invalid"));
        }
        Object principal = request.getAttribute(AuthFilter.ADMIN_PRINCIPAL_ATTR);
        String name = principal instanceof TenancyService.Principal p ? p.name() : null;
        if (name != null) {
            return auth.listUsers().stream()
                    .filter(row -> name.equals(row.get("username")))
                    .findFirst()
                    .flatMap(row -> auth.findById((Long) row.get("id")))
                    .orElseThrow(() -> ApiException.unauthorized(
                            "This credential is not a console user.", "session_required"));
        }
        throw ApiException.unauthorized("Sign in to continue.", "session_required");
    }

    private void redirect(HttpServletResponse response, String fragment) throws IOException {
        String console = props.getGithub().getConsoleUrl();
        if (console == null || console.isBlank()) {
            response.setContentType("application/json");
            mapper.writeValue(response.getOutputStream(), Map.of("fragment", fragment));
            return;
        }
        String base = console.contains("#") ? console.substring(0, console.indexOf('#')) : console;
        response.sendRedirect(base + "#" + fragment);
    }
}
