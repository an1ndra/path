package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.config.AuthFilter;
import com.anindra.path.gateway.IpAccessService;
import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * IP allow/deny rules and the last-seen addresses that reached the gateway. Rules are
 * enforced in {@link AuthFilter} before authentication, so a blocked address cannot even
 * use a valid key.
 */
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class IpAccessController {

    private final IpAccessService ipAccess;

    public record RuleInput(String cidr, String scope, String action, String note,
                            @JsonAlias("expiresAt") String expires_at) {
    }

    public record EnabledInput(Boolean enabled) {
    }

    @GetMapping("/ip-rules")
    public List<Map<String, Object>> rules() {
        return ipAccess.listRules();
    }

    @PostMapping("/ip-rules")
    public Map<String, Object> create(@RequestBody RuleInput input, HttpServletRequest request) {
        return ipAccess.createRule(input.cidr(), input.scope(), input.action(), input.note(),
                instant(input.expires_at()), actor(request));
    }

    @PatchMapping("/ip-rules/{id}")
    public Map<String, Object> enable(@PathVariable Long id, @RequestBody EnabledInput input) {
        if (input.enabled() == null) {
            throw ApiException.badRequest("'enabled' is required.", "enabled");
        }
        return ipAccess.setEnabled(id, input.enabled());
    }

    @DeleteMapping("/ip-rules/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        ipAccess.deleteRule(id);
        return Map.of("deleted", true);
    }

    @GetMapping("/ip-observations")
    public List<Map<String, Object>> observations(
            @RequestParam(defaultValue = "100") int limit) {
        return ipAccess.listObservations(limit);
    }

    private static Instant instant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value.trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw ApiException.badRequest(
                    "'expires_at' must be an ISO-8601 instant.", "expires_at");
        }
    }

    private static String actor(HttpServletRequest request) {
        Object principal = request.getAttribute(AuthFilter.ADMIN_PRINCIPAL_ATTR);
        if (principal instanceof TenancyService.Principal p && p.name() != null) {
            return p.name();
        }
        return "admin";
    }
}
