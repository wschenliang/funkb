package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.mcp.McpService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/mcp-services")
public class McpController {

    private final McpService services;

    public McpController(McpService services) {
        this.services = services;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        return Map.of("success", true, "data", services.list(AuthContext.tenantId(request)));
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody JsonNode body, HttpServletRequest request) {
        services.requireAdmin(AuthContext.require(request));
        return Map.of("success", true, "data", services.create(AuthContext.tenantId(request), body));
    }

    @GetMapping("/{id}/tools")
    public Map<String, Object> tools(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", services.tools(AuthContext.tenantId(request), id));
    }

    @GetMapping("/{id}/resources")
    public Map<String, Object> resources(@PathVariable("id") String id, HttpServletRequest request) {
        services.get(AuthContext.tenantId(request), id);
        return Map.of("success", true, "data", services.resources());
    }

    @GetMapping("/{id}/tool-approvals")
    public Map<String, Object> approvals(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", services.toolApprovals(AuthContext.tenantId(request), id));
    }

    @PutMapping("/{id}/tool-approvals/{toolName}")
    public Map<String, Object> setApproval(
            @PathVariable("id") String id,
            @PathVariable("toolName") String toolName,
            @RequestBody PolicyWrite body,
            HttpServletRequest request) {
        services.requireAdmin(AuthContext.require(request));
        services.setPolicy(
                AuthContext.tenantId(request),
                id,
                toolName,
                body == null ? null : body.requireApproval(),
                body == null ? null : body.enabled());
        return Map.of("success", true);
    }

    @GetMapping("/{id}/metadata")
    public Map<String, Object> metadata(@PathVariable("id") String id, HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", services.metadata(AuthContext.tenantId(request), id));
        return body;
    }

    @PostMapping("/{id}/metadata/refresh")
    public Map<String, Object> refresh(@PathVariable("id") String id, HttpServletRequest request) {
        services.requireAdmin(AuthContext.require(request));
        return Map.of("success", true, "data", services.refresh(AuthContext.tenantId(request), id));
    }

    @PostMapping("/{id}/usage-instructions/generate")
    public Map<String, Object> usage(@PathVariable("id") String id, HttpServletRequest request) {
        services.requireAdmin(AuthContext.require(request));
        return Map.of(
                "success",
                true,
                "data",
                Map.of("usage_instructions", services.usageInstructions(AuthContext.tenantId(request), id)));
    }

    @PostMapping("/{id}/test")
    public Map<String, Object> test(@PathVariable("id") String id, HttpServletRequest request) {
        services.requireAdmin(AuthContext.require(request));
        return Map.of("success", true, "data", services.test(AuthContext.tenantId(request), id));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", services.get(AuthContext.tenantId(request), id));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody JsonNode body, HttpServletRequest request) {
        services.requireAdmin(AuthContext.require(request));
        return Map.of("success", true, "data", services.update(AuthContext.tenantId(request), id, body));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        services.requireAdmin(AuthContext.require(request));
        services.delete(AuthContext.tenantId(request), id);
        return Map.of("success", true);
    }

    public record PolicyWrite(Boolean requireApproval, Boolean enabled) {
    }
}
