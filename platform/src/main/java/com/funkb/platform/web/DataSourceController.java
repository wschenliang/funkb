package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.audit.AuditService;
import com.funkb.platform.audit.AuditService.Entry;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.datasource.DataSourceService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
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
@RequestMapping("/api/v1/datasource")
public class DataSourceController {

    private final DataSourceService sources;
    private final AuditService audit;

    public DataSourceController(DataSourceService sources, AuditService audit) {
        this.sources = sources;
        this.audit = audit;
    }

    @GetMapping("/types")
    public Map<String, Object> types() {
        return Map.of("success", true, "data", sources.types());
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam("kb_id") String knowledgeBaseId, HttpServletRequest request) {
        return Map.of("success", true, "data", sources.list(AuthContext.tenantId(request), Ids.parse(knowledgeBaseId)));
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        return Map.of("success", true, "data", sources.create(AuthContext.tenantId(request), body));
    }

    @PostMapping("/validate-credentials")
    public Map<String, Object> validateCredentials(@RequestBody(required = false) JsonNode body) {
        sources.validate(body);
        return Map.of("success", true);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", sources.get(AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        return Map.of("success", true, "data", sources.update(AuthContext.tenantId(request), Ids.parse(id), body));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        sources.delete(AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @PostMapping("/{id}/validate")
    public Map<String, Object> validate(@PathVariable("id") String id, HttpServletRequest request) {
        sources.validateStored(AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @GetMapping("/{id}/resources")
    public Map<String, Object> resources(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", sources.resources(AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PostMapping("/{id}/sync")
    public Map<String, Object> sync(@PathVariable("id") String id, HttpServletRequest request) {
        Map<String, Object> data = sources.sync(AuthContext.tenantId(request), Ids.parse(id));
        recordSync(request, data);
        return Map.of("success", true, "data", data);
    }

    @PostMapping("/{id}/pause")
    public Map<String, Object> pause(@PathVariable("id") String id, HttpServletRequest request) {
        sources.pause(AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @PostMapping("/{id}/resume")
    public Map<String, Object> resume(@PathVariable("id") String id, HttpServletRequest request) {
        sources.resume(AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @GetMapping("/{id}/logs")
    public Map<String, Object> logs(
            @PathVariable("id") String id,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            HttpServletRequest request) {
        List<Map<String, Object>> rows = sources.logs(AuthContext.tenantId(request), Ids.parse(id), limit, offset);
        return Map.of("success", true, "data", rows);
    }

    @SuppressWarnings("unchecked")
    private void recordSync(HttpServletRequest request, Map<String, Object> data) {
        CurrentUser current = AuthContext.require(request);
        Object rawLog = data.get("latest_sync_log");
        Map<String, Object> log = rawLog instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        String status = String.valueOf(log.getOrDefault("status", "success"));
        String action = "failed".equals(status) ? "datasource.sync_failed" : "datasource.sync_completed";
        String outcome = switch (status) {
            case "failed" -> "failed";
            case "partial" -> "partial";
            default -> "success";
        };
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("name", data.get("name"));
        details.put("type", data.get("type"));
        details.put("title", data.get("name"));
        details.put("count", log.getOrDefault("items_created", 0));
        details.put("failed", log.getOrDefault("items_failed", 0));
        details.put("skipped", log.getOrDefault("items_skipped", 0));
        details.put("sync_log_id", log.get("id"));
        audit.record(new Entry(
                AuthContext.tenantId(request),
                current.id(),
                "owner",
                action,
                "knowledge_base",
                String.valueOf(data.get("knowledge_base_id")),
                "data_source",
                String.valueOf(data.get("id")),
                request.getRequestURI(),
                "POST",
                outcome,
                details));
    }
}
