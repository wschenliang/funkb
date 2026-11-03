package com.funkb.platform.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.security.SecretCipher;
import com.funkb.platform.web.ApiException;
import com.funkb.platform.web.Ids;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ModelService {

    private static final Set<String> TYPES = Set.of("KnowledgeQA", "Embedding", "Rerank", "VLLM", "ASR");
    private static final Set<String> SOURCES = Set.of("local", "remote");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final SecretCipher secrets;

    public ModelService(JdbcTemplate jdbc, ObjectMapper objectMapper, SecretCipher secrets) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.secrets = secrets;
    }

    public List<ModelView> list(long tenantId) {
        return jdbc.query(
                """
                SELECT id, tenant_id, name, type, source, description, parameters::text AS parameters,
                       is_default, status, created_at, updated_at
                FROM models
                WHERE tenant_id = ? AND deleted_at IS NULL
                ORDER BY created_at DESC
                """,
                (rs, rowNum) -> mapRow(rs.getObject("id", UUID.class), rs),
                tenantId);
    }

    public ModelView get(long tenantId, UUID id) {
        List<ModelView> rows = jdbc.query(
                """
                SELECT id, tenant_id, name, type, source, description, parameters::text AS parameters,
                       is_default, status, created_at, updated_at
                FROM models
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> mapRow(id, rs),
                id,
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("模型不存在");
        }
        return rows.get(0);
    }

    @Transactional
    public ModelView create(long tenantId, ModelWrite request) {
        String name = requireName(request.name());
        String type = requireType(request.type());
        String source = requireSource(request.source());
        String parameters = writeParameters(request.parameters());
        UUID id = jdbc.queryForObject(
                """
                INSERT INTO models (tenant_id, name, type, source, description, parameters, is_default, status)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?, 'active')
                RETURNING id
                """,
                UUID.class,
                tenantId,
                name,
                type,
                source,
                blankToNull(request.description()),
                parameters,
                Boolean.TRUE.equals(request.isDefault()));
        return get(tenantId, id);
    }

    @Transactional
    public ModelView update(long tenantId, UUID id, ModelWrite request) {
        ModelView current = get(tenantId, id);
        String name = request.name() == null ? current.name() : requireName(request.name());
        String type = request.type() == null ? current.type() : requireType(request.type());
        String source = request.source() == null ? current.source() : requireSource(request.source());
        String description = request.description() == null ? current.description() : blankToNull(request.description());
        boolean isDefault = request.isDefault() == null ? current.isDefault() : request.isDefault();
        String parameters = request.parameters() == null
                ? writeParameters(current.parameters())
                : writeParameters(request.parameters());
        int updated = jdbc.update(
                """
                UPDATE models
                SET name = ?, type = ?, source = ?, description = ?, parameters = CAST(? AS jsonb),
                    is_default = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                name,
                type,
                source,
                description,
                parameters,
                isDefault,
                id,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("模型不存在");
        }
        return get(tenantId, id);
    }

    @Transactional
    public void delete(long tenantId, UUID id) {
        get(tenantId, id);
        Integer used = jdbc.queryForObject(
                """
                SELECT count(*) FROM knowledge_bases
                WHERE tenant_id = ? AND deleted_at IS NULL
                  AND (embedding_model_id = ? OR summary_model_id = ?)
                """,
                Integer.class,
                tenantId,
                id.toString(),
                id.toString());
        if (used != null && used > 0) {
            throw ApiException.conflict("模型正在被知识库使用");
        }
        int updated = jdbc.update(
                """
                UPDATE models
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                id,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("模型不存在");
        }
    }

    public void requireModel(long tenantId, String modelId, String expectedType) {
        if (modelId == null || modelId.isBlank()) {
            return;
        }
        UUID id = Ids.parse(modelId);
        Integer count = jdbc.queryForObject(
                """
                SELECT count(*) FROM models
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL AND type = ?
                """,
                Integer.class,
                id,
                tenantId,
                expectedType);
        if (count == null || count == 0) {
            throw ApiException.badRequest("模型不存在或类型不匹配");
        }
    }

    public List<Map<String, Object>> providers(String modelType) {
        List<Map<String, Object>> all = List.of(ollama(), openai(), generic());
        if (modelType == null || modelType.isBlank()) {
            return all;
        }
        String wanted = canonicalType(modelType);
        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> provider : all) {
            @SuppressWarnings("unchecked")
            List<String> types = (List<String>) provider.get("modelTypes");
            if (types.stream().anyMatch(type -> type.equalsIgnoreCase(wanted))) {
                matched.add(provider);
            }
        }
        return matched;
    }

    private ModelView mapRow(UUID id, java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ModelView(
                id,
                rs.getLong("tenant_id"),
                rs.getString("name"),
                rs.getString("type"),
                rs.getString("source"),
                rs.getString("description"),
                readParameters(rs.getString("parameters")),
                rs.getBoolean("is_default"),
                rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private JsonNode readParameters(String json) {
        if (json == null || json.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode value = objectMapper.readTree(json);
            return revealApiKey(value);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private String writeParameters(JsonNode parameters) {
        JsonNode value = parameters == null || parameters.isNull() ? objectMapper.createObjectNode() : parameters;
        value = sealApiKey(value);
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw ApiException.badRequest("parameters 不是合法 JSON");
        }
    }

    private JsonNode sealApiKey(JsonNode value) {
        if (!(value instanceof ObjectNode object) || !object.path("api_key").isTextual()) {
            return value;
        }
        object.put("api_key", secrets.encrypt(object.path("api_key").asText()));
        return object;
    }

    private JsonNode revealApiKey(JsonNode value) {
        if (!(value instanceof ObjectNode object) || !object.path("api_key").isTextual()) {
            return value;
        }
        object.put("api_key", secrets.decrypt(object.path("api_key").asText()));
        return object;
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("模型名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 255) {
            throw ApiException.badRequest("模型名称不能超过 255 个字符");
        }
        return trimmed;
    }

    private static String requireType(String type) {
        if (type == null || !TYPES.contains(type.trim())) {
            throw ApiException.badRequest("模型类型必须是 KnowledgeQA、Embedding、Rerank、VLLM 或 ASR");
        }
        return type.trim();
    }

    private static String requireSource(String source) {
        if (source == null || !SOURCES.contains(source.trim())) {
            throw ApiException.badRequest("模型来源必须是 local 或 remote");
        }
        return source.trim();
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String canonicalType(String modelType) {
        return switch (modelType.trim().toLowerCase(Locale.ROOT)) {
            case "chat", "knowledgeqa" -> "chat";
            case "embedding" -> "embedding";
            case "rerank" -> "rerank";
            case "vllm" -> "vllm";
            case "asr" -> "asr";
            default -> modelType.trim().toLowerCase(Locale.ROOT);
        };
    }

    private static Map<String, Object> ollama() {
        Map<String, String> urls = new LinkedHashMap<>();
        urls.put("chat", "http://127.0.0.1:11434");
        urls.put("embedding", "http://127.0.0.1:11434");
        urls.put("rerank", "http://127.0.0.1:11434");
        urls.put("vllm", "http://127.0.0.1:11434");
        return provider(
                "ollama",
                "Ollama",
                "本地 Ollama",
                "本地运行的 Ollama 模型",
                false,
                1,
                urls,
                List.of("chat", "embedding", "rerank", "vllm"));
    }

    private static Map<String, Object> openai() {
        Map<String, String> urls = new LinkedHashMap<>();
        urls.put("chat", "https://api.openai.com/v1");
        urls.put("embedding", "https://api.openai.com/v1");
        urls.put("rerank", "https://api.openai.com/v1");
        return provider(
                "openai",
                "OpenAI",
                "OpenAI",
                "OpenAI 官方接口",
                true,
                2,
                urls,
                List.of("chat", "embedding", "rerank"));
    }

    private static Map<String, Object> generic() {
        return provider(
                "generic",
                "OpenAI Compatible",
                "OpenAI 兼容接口",
                "任意 OpenAI 兼容服务，包括 Ollama 的 OpenAI 接口",
                false,
                3,
                Map.of(),
                List.of("chat", "embedding", "rerank", "vllm", "asr"));
    }

    private static Map<String, Object> provider(
            String value,
            String label,
            String zhLabel,
            String description,
            boolean requiresAuth,
            int order,
            Map<String, String> defaultUrls,
            List<String> modelTypes) {
        Map<String, Object> provider = new LinkedHashMap<>();
        provider.put("value", value);
        provider.put("label", label);
        provider.put("labels", Map.of("zh-CN", zhLabel));
        provider.put("description", description);
        provider.put("descriptions", Map.of("zh-CN", description));
        provider.put("requiresAuth", requiresAuth);
        provider.put("order", order);
        provider.put("defaultUrls", defaultUrls);
        provider.put("modelTypes", modelTypes);
        return provider;
    }

    public record ModelWrite(
            String name,
            String type,
            String source,
            String description,
            JsonNode parameters,
            Boolean isDefault) {
    }

    public record ModelView(
            UUID id,
            long tenantId,
            String name,
            String type,
            String source,
            String description,
            JsonNode parameters,
            boolean isDefault,
            String status,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }
}
