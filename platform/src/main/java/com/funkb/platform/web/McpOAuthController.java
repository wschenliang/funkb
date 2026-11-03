package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.mcp.McpOAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class McpOAuthController {

    private final McpOAuthService oauth;

    public McpOAuthController(McpOAuthService oauth) {
        this.oauth = oauth;
    }

    @PostMapping("/api/v1/mcp-services/{id}/oauth/authorize-url")
    public Map<String, Object> authorize(
            @PathVariable("id") String id, @RequestBody JsonNode body, HttpServletRequest request) {
        return Map.of("success", true, "data", oauth.authorize(
                AuthContext.require(request),
                id,
                body.path("redirect_uri").asText(""),
                body.path("frontend_redirect").asText("/")));
    }

    @GetMapping("/api/v1/mcp-services/{id}/oauth/status")
    public Map<String, Object> status(
            @PathVariable("id") String id,
            @RequestParam(value = "authorization_attempt", required = false) String attempt,
            HttpServletRequest request) {
        return Map.of("success", true, "data", oauth.status(AuthContext.require(request), id, attempt));
    }

    @DeleteMapping("/api/v1/mcp-services/{id}/oauth/token")
    public Map<String, Object> revoke(@PathVariable("id") String id, HttpServletRequest request) {
        oauth.revoke(AuthContext.require(request), id);
        return Map.of("success", true);
    }

    @GetMapping("/api/v1/mcp-oauth/callback")
    public void callback(
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "state", required = false) String state,
            HttpServletResponse response) throws IOException {
        response.sendRedirect(oauth.callback(code, state));
    }
}
