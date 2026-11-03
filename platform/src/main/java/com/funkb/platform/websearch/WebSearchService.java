package com.funkb.platform.websearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.web.ApiException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WebSearchService {

    private static final Set<String> PROVIDERS = Set.of("duckduckgo");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String aiBaseUrl;

    public WebSearchService(JdbcTemplate jdbc, ObjectMapper objectMapper, AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public List<Map<String, Object>> list(long tenantId) {
        return jdbc.query(
                """
                SELECT id, tenant_id, name, provider, description, parameters::text AS parameters,
                       is_default, created_at, updated_at
                FROM web_search_providers
                WHERE tenant_id = ? AND deleted_at IS NULL
                ORDER BY is_default DESC, created_at ASC
                """,
                (rs, rowNum) -> view(rs.getObject("id", UUID.class), rs.getLong("tenant_id"), rs.getString("name"),
                        rs.getString("provider"), rs.getString("description"), rs.getString("parameters"),
                        rs.getBoolean("is_default"), rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)),
                tenantId);
    }

    public Map<String, Object> get(long tenantId, UUID id) {
        List<Map<String, Object>> rows = list(tenantId).stream().filter(row -> id.toString().equals(row.get("id"))).toList();
        if (rows.isEmpty()) {
            throw ApiException.notFound("搜索引擎不存在");
        }
        return rows.get(0);
    }

    public String defaultId(long tenantId) {
        List<UUID> ids = jdbc.query(
                """
                SELECT id FROM web_search_providers
                WHERE tenant_id = ? AND deleted_at IS NULL AND is_default = TRUE
                ORDER BY created_at ASC
                LIMIT 1
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                tenantId);
        return ids.isEmpty() ? null : ids.get(0).toString();
    }

    public ObjectNode parameters(long tenantId, String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return objectMapper.createObjectNode();
        }
        List<String> rows = jdbc.query(
                """
                SELECT parameters::text FROM web_search_providers
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> rs.getString(1),
                UUID.fromString(providerId),
                tenantId);
        if (rows.isEmpty()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode node = objectMapper.readTree(rows.get(0));
            return node instanceof ObjectNode object ? object : objectMapper.createObjectNode();
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    public String providerName(long tenantId, String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return "duckduckgo";
        }
        List<String> names = jdbc.query(
                """
                SELECT provider FROM web_search_providers
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> rs.getString(1),
                UUID.fromString(providerId),
                tenantId);
        return names.isEmpty() ? "duckduckgo" : names.get(0);
    }

    @Transactional
    public Map<String, Object> create(long tenantId, String name, String provider, String description, JsonNode parameters, Boolean isDefault) {
        String cleanProvider = requireProvider(provider);
        boolean makeDefault = !Boolean.FALSE.equals(isDefault) || defaultId(tenantId) == null;
        if (makeDefault) {
            clearDefault(tenantId);
        }
        UUID id = jdbc.queryForObject(
                """
                INSERT INTO web_search_providers (id, tenant_id, name, provider, description, parameters, is_default)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
                RETURNING id
                """,
                UUID.class,
                UUID.randomUUID(),
                tenantId,
                requireName(name),
                cleanProvider,
                blank(description),
                writeParameters(parameters),
                makeDefault);
        return get(tenantId, id);
    }

    @Transactional
    public Map<String, Object> update(long tenantId, UUID id, String name, String provider, String description, JsonNode parameters, Boolean isDefault) {
        get(tenantId, id);
        if (Boolean.TRUE.equals(isDefault)) {
            clearDefault(tenantId);
        }
        jdbc.update(
                """
                UPDATE web_search_providers
                SET name = COALESCE(?, name),
                    provider = COALESCE(?, provider),
                    description = COALESCE(?, description),
                    parameters = COALESCE(CAST(? AS jsonb), parameters),
                    is_default = COALESCE(?, is_default),
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                name == null ? null : requireName(name),
                provider == null ? null : requireProvider(provider),
                description,
                parameters == null ? null : writeParameters(parameters),
                isDefault,
                id,
                tenantId);
        return get(tenantId, id);
    }

    public void delete(long tenantId, UUID id) {
        int updated = jdbc.update(
                """
                UPDATE web_search_providers
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP, is_default = FALSE
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                id,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("搜索引擎不存在");
        }
    }

    public List<Map<String, Object>> types() {
        Map<String, Object> duckduckgo = new LinkedHashMap<>();
        duckduckgo.put("id", "duckduckgo");
        duckduckgo.put("name", "DuckDuckGo");
        duckduckgo.put("requires_api_key", false);
        duckduckgo.put("description", "不需要密钥，直接检索公开网页");
        return List.of(duckduckgo);
    }

    public Map<String, Object> test(long tenantId, UUID id) {
        get(tenantId, id);
        ObjectNode body = objectMapper.createObjectNode();
        body.put("provider", providerName(tenantId, id.toString()));
        body.put("query", "Nobel Prize");
        body.set("parameters", parameters(tenantId, id.toString()));
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/web/search"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.unavailable("搜索引擎测试失败");
            }
            JsonNode payload = objectMapper.readTree(response.body());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("success", true);
            data.put("count", payload.path("results").size());
            return data;
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("搜索引擎测试失败");
        }
    }

    private void clearDefault(long tenantId) {
        jdbc.update(
                """
                UPDATE web_search_providers
                SET is_default = FALSE, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND deleted_at IS NULL AND is_default = TRUE
                """,
                tenantId);
    }

    private Map<String, Object> view(
            UUID id,
            long tenantId,
            String name,
            String provider,
            String description,
            String parameters,
            boolean isDefault,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
        ObjectNode stored = objectMapper.createObjectNode();
        boolean hasKey = false;
        try {
            JsonNode node = parameters == null ? objectMapper.createObjectNode() : objectMapper.readTree(parameters);
            if (node instanceof ObjectNode object) {
                hasKey = object.hasNonNull("api_key") && !object.get("api_key").asText("").isBlank();
                object.remove("api_key");
                stored = object;
            }
        } catch (Exception ignored) {
            stored = objectMapper.createObjectNode();
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id.toString());
        row.put("tenant_id", tenantId);
        row.put("name", name);
        row.put("provider", provider);
        row.put("description", description);
        row.put("parameters", stored);
        row.put("is_default", isDefault);
        row.put("credentials", Map.of("api_key", Map.of("configured", hasKey)));
        row.put("created_at", createdAt);
        row.put("updated_at", updatedAt);
        return row;
    }

    private String writeParameters(JsonNode parameters) {
        ObjectNode object = parameters instanceof ObjectNode node ? node.deepCopy() : objectMapper.createObjectNode();
        object.remove("api_key");
        try {
            return objectMapper.writeValueAsString(object);
        } catch (Exception ex) {
            throw ApiException.badRequest("搜索引擎参数无法保存");
        }
    }

    private static String requireProvider(String provider) {
        if (provider == null || !PROVIDERS.contains(provider.trim().toLowerCase())) {
            throw ApiException.badRequest("目前只支持 DuckDuckGo");
        }
        return provider.trim().toLowerCase();
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("搜索引擎名称不能为空");
        }
        String clean = name.trim();
        if (clean.length() > 255) {
            throw ApiException.badRequest("搜索引擎名称过长");
        }
        return clean;
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
