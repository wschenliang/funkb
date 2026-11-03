package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.mcp.McpEndpointService;
import jakarta.servlet.http.HttpServletRequest;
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
@RequestMapping("/api/v1/mcp-endpoints")
public class McpEndpointController {

    private final McpEndpointService endpoints;

    public McpEndpointController(McpEndpointService endpoints) {
        this.endpoints = endpoints;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        return Map.of("success", true, "data", endpoints.list(AuthContext.tenantId(request)));
    }

    @GetMapping("/tools")
    public Map<String, Object> tools() {
        return Map.of("success", true, "data", endpoints.catalog());
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        return Map.of("success", true, "data", endpoints.create(AuthContext.tenantId(request), body));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", endpoints.get(AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        return Map.of("success", true, "data", endpoints.update(AuthContext.tenantId(request), Ids.parse(id), body));
    }

    @PostMapping("/{id}/rotate-token")
    public Map<String, Object> rotate(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", endpoints.rotate(AuthContext.tenantId(request), Ids.parse(id)));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        endpoints.delete(AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }
}
