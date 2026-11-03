package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.memory.MemoryService;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class MemoryController {

    private final MemoryService memory;

    public MemoryController(MemoryService memory) {
        this.memory = memory;
    }

    @GetMapping("/memory/settings")
    public Map<String, Object> settings(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return ok(memory.settings(current.id(), AuthContext.tenantId(request)));
    }

    @PutMapping("/memory/settings")
    public Map<String, Object> updateSettings(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        boolean enabled = body != null && body.path("enabled").asBoolean(false);
        return ok(memory.updateEnabled(current.id(), AuthContext.tenantId(request), enabled));
    }

    @GetMapping("/memory/items")
    public Map<String, Object> items(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        Map<String, Object> listed = memory.listItems(current.id(), AuthContext.tenantId(request), status, limit, offset);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", listed.get("data"));
        body.put("total", listed.get("total"));
        return body;
    }

    @PostMapping("/memory/items")
    public Map<String, Object> create(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return ok(memory.create(current.id(), AuthContext.tenantId(request), body));
    }

    @PutMapping("/memory/items/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return ok(memory.update(current.id(), AuthContext.tenantId(request), Ids.parse(id), body));
    }

    @PostMapping("/memory/items/{id}/confirm")
    public Map<String, Object> confirm(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return ok(memory.confirm(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PostMapping("/memory/items/{id}/reject")
    public Map<String, Object> reject(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        memory.reject(current.id(), AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @DeleteMapping("/memory/items/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        memory.delete(current.id(), AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @DeleteMapping("/memory/items")
    public Map<String, Object> clear(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        int removed = memory.clear(current.id(), AuthContext.tenantId(request));
        return Map.of("success", true, "removed", removed);
    }

    @GetMapping("/memory/export")
    public Map<String, Object> export(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        Map<String, Object> exported = memory.export(current.id(), AuthContext.tenantId(request));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", exported.get("data"));
        body.put("total", exported.get("total"));
        return body;
    }

    @PostMapping("/memory/consolidate")
    public Map<String, Object> consolidate(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return ok(memory.consolidate(current.id(), AuthContext.tenantId(request)));
    }

    @GetMapping("/memory/topics")
    public Map<String, Object> topics(
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        Map<String, Object> listed = memory.listTopics(current.id(), AuthContext.tenantId(request), limit, offset);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", listed.get("data"));
        body.put("total", listed.get("total"));
        return body;
    }

    @PostMapping("/memory/topics/{id}/promote")
    public Map<String, Object> promote(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return ok(memory.promoteTopic(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @DeleteMapping("/memory/topics/{id}")
    public Map<String, Object> deleteTopic(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        memory.deleteTopic(current.id(), AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @GetMapping("/memory/documents")
    public Map<String, Object> documents(
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        Map<String, Object> listed = memory.listDocuments(current.id(), AuthContext.tenantId(request), limit, offset);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", listed.get("data"));
        body.put("total", listed.get("total"));
        return body;
    }

    @DeleteMapping("/memory/documents/{id}")
    public Map<String, Object> deleteDocument(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        memory.deleteDocument(current.id(), AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @GetMapping("/tenants/kv/memory-config")
    public Map<String, Object> config(HttpServletRequest request) {
        AuthContext.require(request);
        return ok(memory.configView(AuthContext.tenantId(request)));
    }

    @PutMapping("/tenants/kv/memory-config")
    public Map<String, Object> updateConfig(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return ok(memory.updateConfig(current.id(), AuthContext.tenantId(request), body));
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        return body;
    }
}
