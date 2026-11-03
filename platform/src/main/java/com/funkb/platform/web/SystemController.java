package com.funkb.platform.web;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class SystemController {

    private final Instant startedAt = Instant.now();

    @GetMapping("/system/info")
    public Map<String, Object> info() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("version", "0.1.0");
        data.put("edition", "community");
        data.put("keyword_index_engine", "qdrant-bm25");
        data.put("vector_store_engine", "qdrant");
        data.put("graph_database_engine", "");
        data.put("minio_enabled", false);
        data.put("started_at", startedAt.toString());
        data.put("uptime_seconds", Math.max(0, Instant.now().getEpochSecond() - startedAt.getEpochSecond()));
        return Map.of("success", true, "data", data);
    }

    @GetMapping("/system/capabilities")
    public Map<String, Object> capabilities() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("edition", "community");
        data.put("capabilities", Map.of());
        return Map.of("success", true, "data", data);
    }

    @GetMapping("/system/parser-engines")
    public Map<String, Object> parserEngines() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", List.of());
        body.put("connected", false);
        return body;
    }

    @GetMapping("/sandbox-configs")
    public Map<String, Object> sandboxConfigs() {
        return Map.of("success", true, "data", List.of());
    }
}
