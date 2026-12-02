package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.config.AuthFilter;
import com.anindra.path.gateway.EndUserService;
import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** End-user attribution, spend and blocking. */
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class EndUserController {

    private final EndUserService endUsers;

    public record BlockInput(@JsonAlias("endUser") String end_user, String reason) {
    }

    @GetMapping("/end-users")
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "200") int limit) {
        return endUsers.list(limit);
    }

    @PostMapping("/end-users/block")
    public Map<String, Object> block(@RequestBody BlockInput input, HttpServletRequest request) {
        return endUsers.block(input.end_user(), input.reason(), actor(request));
    }

    @DeleteMapping("/end-users/block")
    public Map<String, Object> unblock(@RequestParam String endUser, HttpServletRequest request) {
        return endUsers.unblock(endUser, actor(request));
    }

    private static String actor(HttpServletRequest request) {
        Object principal = request.getAttribute(AuthFilter.ADMIN_PRINCIPAL_ATTR);
        if (principal instanceof TenancyService.Principal p && p.name() != null) {
            return p.name();
        }
        return "admin";
    }
}
