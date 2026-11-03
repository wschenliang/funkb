package com.funkb.platform.web;

import com.funkb.platform.auth.AuthService;
import com.funkb.platform.auth.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tenants")
public class TenantController {

    private final AuthService authService;

    public TenantController(AuthService authService) {
        this.authService = authService;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", authService.memberships(current.id()));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody CreateTenantRequest request, HttpServletRequest http) {
        CurrentUser current = AuthContext.require(http);
        if (request == null) {
            throw ApiException.badRequest("租户名称不能为空");
        }
        return Map.of("success", true, "data", authService.createTenant(current.id(), request.name()));
    }

    public record CreateTenantRequest(String name, String description) {
    }
}
