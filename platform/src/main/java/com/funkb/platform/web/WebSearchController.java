package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.websearch.WebSearchService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/web-search-providers")
public class WebSearchController {

    private final WebSearchService providers;

    public WebSearchController(WebSearchService providers) {
        this.providers = providers;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        return Map.of("success", true, "data", providers.list(AuthContext.tenantId(request)));
    }

    @GetMapping("/types")
    public Map<String, Object> types() {
        return Map.of("success", true, "data", providers.types());
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody ProviderWrite request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("搜索引擎名称不能为空");
        }
        return Map.of(
                "success",
                true,
                "data",
                providers.create(
                        AuthContext.tenantId(http),
                        request.name(),
                        request.provider(),
                        request.description(),
                        request.parameters(),
                        request.isDefault()));
    }

    @PostMapping("/{id}/test")
    public Map<String, Object> test(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", providers.test(AuthContext.tenantId(request), UUID.fromString(id)));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", providers.get(AuthContext.tenantId(request), UUID.fromString(id)));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody ProviderWrite request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        return Map.of(
                "success",
                true,
                "data",
                providers.update(
                        AuthContext.tenantId(http),
                        UUID.fromString(id),
                        request.name(),
                        request.provider(),
                        request.description(),
                        request.parameters(),
                        request.isDefault()));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        providers.delete(AuthContext.tenantId(request), UUID.fromString(id));
        return Map.of("success", true);
    }

    public record ProviderWrite(
            String name, String provider, String description, JsonNode parameters, Boolean isDefault) {
    }
}
