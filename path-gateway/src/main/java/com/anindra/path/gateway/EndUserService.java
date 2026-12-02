package com.anindra.path.gateway;

import com.anindra.path.admin.AuditService;
import com.anindra.path.api.ApiException;
import com.anindra.path.domain.BlockedEndUser;
import com.anindra.path.repo.BlockedEndUserRepository;
import com.anindra.path.repo.UsageRecordRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * End users are the caller's own customer ids (the {@code end_user} field). This service
 * lists their aggregate spend and can block an id before a request reaches a provider.
 */
@Service
@RequiredArgsConstructor
public class EndUserService {

    private final BlockedEndUserRepository blocked;
    private final UsageRecordRepository usage;
    private final AuditService audit;

    public void assertAllowed(String endUser) {
        if (endUser != null && !endUser.isBlank() && blocked.existsById(endUser)) {
            throw new ApiException(403, "permission_error", "end_user_blocked",
                    "This end user is blocked by an administrator.");
        }
    }

    public List<Map<String, Object>> list(int limit) {
        int capped = Math.max(1, Math.min(limit, 500));
        Set<String> blockedIds = blocked.findAll().stream()
                .map(BlockedEndUser::getEndUser)
                .collect(Collectors.toSet());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] row : usage.groupByEndUser(PageRequest.of(0, capped))) {
            Map<String, Object> item = new LinkedHashMap<>();
            String endUser = (String) row[0];
            item.put("end_user", endUser);
            item.put("requests", row[1]);
            item.put("total_tokens", row[2]);
            item.put("cost_usd", row[3] == null ? BigDecimal.ZERO : row[3]);
            item.put("last_seen", row[4] == null ? null : ((Instant) row[4]).toString());
            item.put("blocked", blockedIds.contains(endUser));
            out.add(item);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> block(String endUser, String reason, String actor) {
        if (endUser == null || endUser.isBlank()) {
            throw ApiException.badRequest("'end_user' is required.", "end_user");
        }
        if (endUser.length() > 128) {
            throw ApiException.badRequest("'end_user' must be at most 128 characters.", "end_user");
        }
        BlockedEndUser entry = blocked.findById(endUser).orElseGet(() -> {
            BlockedEndUser created = new BlockedEndUser();
            created.setEndUser(endUser);
            return created;
        });
        entry.setReason(reason == null || reason.isBlank() ? null
                : reason.trim().substring(0, Math.min(reason.trim().length(), 255)));
        entry.setBlockedBy(actor == null ? "admin" : actor);
        entry.setCreatedAt(Instant.now());
        blocked.save(entry);
        audit.record("end-user.block", endUser, Map.of("end_user", endUser, "reason", entry.getReason()));
        return Map.of("end_user", endUser, "blocked", true, "reason", entry.getReason());
    }

    @Transactional
    public Map<String, Object> unblock(String endUser, String actor) {
        if (endUser == null || endUser.isBlank()) {
            throw ApiException.badRequest("'end_user' is required.", "end_user");
        }
        blocked.findById(endUser).ifPresent(blocked::delete);
        audit.record("end-user.unblock", endUser, Map.of("end_user", endUser));
        return Map.of("end_user", endUser, "blocked", false);
    }
}
