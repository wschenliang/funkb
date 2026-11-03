package com.funkb.platform.web;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.funkb.platform.auth.AuthService;
import com.funkb.platform.auth.AuthService.LoginResult;
import com.funkb.platform.auth.AuthService.Registered;
import com.funkb.platform.auth.AuthService.TenantView;
import com.funkb.platform.auth.AuthService.TokenPair;
import com.funkb.platform.auth.AuthService.UserView;
import com.funkb.platform.auth.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("registration_mode", "self_serve");
        body.put("complex_password_enabled", false);
        return body;
    }

    @GetMapping("/oidc/config")
    public Map<String, Object> oidcConfig() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("enabled", false);
        return body;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> register(@RequestBody RegisterRequest request) {
        if (request == null) {
            throw ApiException.badRequest("用户名、邮箱和密码不能为空");
        }
        Registered registered = authService.register(request.username(), request.email(), request.password());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", "Registration successful");
        body.put("user", registered.user());
        body.put("tenant", registered.tenant());
        return body;
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody LoginRequest request) {
        if (request == null) {
            throw ApiException.badRequest("邮箱和密码不能为空");
        }
        LoginResult result = authService.login(request.email(), request.password());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("user", result.user());
        body.put("active_tenant", result.activeTenant());
        body.put("memberships", result.memberships());
        body.put("token", result.token());
        body.put("refresh_token", result.refreshToken());
        return body;
    }

    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        UserView user = authService.requireUserView(current.id());
        TenantView tenant = current.tenantId() > 0 ? authService.requireTenant(current.tenantId()) : null;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("user", user);
        data.put("tenant", tenant);
        data.put("memberships", authService.memberships(current.id()));
        data.put("tenant_required", tenant == null);
        data.put("capabilities", new Capabilities(true, false));
        data.put("preference_defaults", new PreferenceDefaults(""));
        return Map.of("success", true, "data", data);
    }

    @PostMapping("/refresh")
    public Map<String, Object> refresh(@RequestBody RefreshRequest request) {
        if (request == null) {
            throw ApiException.badRequest("缺少 refreshToken");
        }
        TokenPair pair = authService.refresh(request.refreshToken());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", "Token refreshed successfully");
        body.put("access_token", pair.accessToken());
        body.put("refresh_token", pair.refreshToken());
        return body;
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw ApiException.unauthorized("未登录或登录已过期");
        }
        authService.logout(header.substring(7).trim());
        return Map.of("success", true, "message", "Logout successful");
    }

    public record RegisterRequest(String username, String email, String password) {
    }

    public record LoginRequest(String email, String password) {
    }

    public record RefreshRequest(
            @JsonProperty("refreshToken") @JsonAlias("refresh_token") String refreshToken) {
    }

    public record Capabilities(boolean canCreateTenant, boolean autoAcceptInvitation) {
    }

    public record PreferenceDefaults(String browserSearchInstructions) {
    }
}
