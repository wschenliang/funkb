package com.funkb.platform.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.web.ApiException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class KnowledgeEnrichService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final KnowledgeService knowledgeService;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String aiBaseUrl;

    public KnowledgeEnrichService(
            JdbcTemplate jdbc, ObjectMapper objectMapper, KnowledgeService knowledgeService, AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.knowledgeService = knowledgeService;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
    }

    public KnowledgeService.KnowledgeView updateSummary(long tenantId, UUID knowledgeId, String description) {
        knowledgeService.getKnowledge(tenantId, knowledgeId);
        jdbc.update(
                """
                UPDATE knowledges
                SET description = ?, summary_status = 'completed', updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                description == null ? "" : description.strip(),
                knowledgeId,
                tenantId);
        return knowledgeService.getKnowledge(tenantId, knowledgeId);
    }

    public KnowledgeService.KnowledgeView regenerateSummary(long tenantId, UUID knowledgeId) {
        KnowledgeService.KnowledgeView knowledge = knowledgeService.getKnowledge(tenantId, knowledgeId);
        String text = documentText(tenantId, knowledgeId);
        String summary = ask(tenantId, modelId(knowledge.knowledgeBaseId()), knowledge.title(), text, "summary")
                .path("summary")
                .asText("");
        if (summary.isBlank()) {
            summary = clip(text.isBlank() ? knowledge.title() : text, 80);
        }
        return updateSummary(tenantId, knowledgeId, summary);
    }

    public List<Map<String, Object>> regenerateQuestions(long tenantId, UUID chunkId) {
        List<ChunkText> rows = jdbc.query(
                """
                SELECT c.id, c.knowledge_id, c.content, c.content_revision, k.title, k.knowledge_base_id
                FROM chunks c
                JOIN knowledges k ON k.id = c.knowledge_id
                WHERE c.id = ? AND c.tenant_id = ? AND k.deleted_at IS NULL
                """,
                (rs, rowNum) -> new ChunkText(
                        rs.getObject("knowledge_base_id", UUID.class),
                        rs.getString("title"),
                        rs.getString("content"),
                        rs.getInt("content_revision")),
                chunkId,
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("分块不存在");
        }
        ChunkText chunk = rows.get(0);
        JsonNode payload = ask(tenantId, modelId(chunk.knowledgeBaseId()), chunk.title(), chunk.content(), "questions");
        ArrayNode questions = objectMapper.createArrayNode();
        JsonNode generated = payload.path("questions");
        int revision = chunk.revision();
        if (generated.isArray()) {
            generated.forEach(item -> {
                String text = item.asText("").strip();
                if (text.isBlank()) {
                    return;
                }
                ObjectNode question = questions.addObject();
                question.put("id", UUID.randomUUID().toString());
                question.put("question", text);
                question.put("content_revision", revision);
            });
        }
        if (questions.isEmpty()) {
            ObjectNode question = questions.addObject();
            question.put("id", UUID.randomUUID().toString());
            question.put("question", (chunk.title() == null || chunk.title().isBlank() ? "这段内容" : chunk.title()) + "的主要内容是什么？");
            question.put("content_revision", revision);
        }
        ObjectNode metadata = objectMapper.createObjectNode();
        metadata.set("generated_questions", questions);
        metadata.put("generated_questions_revision", revision);
        try {
            jdbc.update(
                    "UPDATE chunks SET metadata = CAST(? AS jsonb), updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ?",
                    objectMapper.writeValueAsString(metadata),
                    chunkId,
                    tenantId);
        } catch (Exception ex) {
            throw ApiException.unavailable("推荐问题无法保存");
        }
        List<Map<String, Object>> result = new ArrayList<>();
        questions.forEach(item -> result.add(Map.of(
                "id", item.path("id").asText(),
                "question", item.path("question").asText(),
                "content_revision", item.path("content_revision").asInt())));
        return result;
    }

    private String documentText(long tenantId, UUID knowledgeId) {
        List<String> parts = jdbc.query(
                """
                SELECT content FROM chunks
                WHERE knowledge_id = ? AND tenant_id = ? AND is_enabled AND chunk_type <> 'parent'
                ORDER BY chunk_index
                LIMIT 8
                """,
                (rs, rowNum) -> rs.getString("content"),
                knowledgeId,
                tenantId);
        StringBuilder text = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(part.strip());
            if (text.length() >= 2500) {
                break;
            }
        }
        return text.length() <= 2500 ? text.toString() : text.substring(0, 2500);
    }

    private String modelId(UUID knowledgeBaseId) {
        return jdbc.query(
                "SELECT summary_model_id FROM knowledge_bases WHERE id = ? AND deleted_at IS NULL",
                rs -> rs.next() ? rs.getString(1) : null,
                knowledgeBaseId);
    }

    private JsonNode ask(long tenantId, String modelId, String title, String text, String kind) {
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("tenant_id", tenantId);
            if (modelId != null && !modelId.isBlank()) {
                body.put("chat_model_id", modelId);
            }
            body.put("title", title == null ? "" : title);
            body.put("text", text == null ? "" : text);
            body.put("kind", kind);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/knowledge/enrich"))
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return objectMapper.readTree(response.body());
            }
        } catch (Exception ignored) {
            // 模型不可用时由调用方使用摘录。
        }
        return objectMapper.createObjectNode();
    }

    private static String clip(String text, int limit) {
        String value = text == null ? "" : text.strip().replaceAll("\\s+", " ");
        return value.length() <= limit ? value : value.substring(0, limit);
    }

    private record ChunkText(UUID knowledgeBaseId, String title, String content, int revision) {
    }
}
