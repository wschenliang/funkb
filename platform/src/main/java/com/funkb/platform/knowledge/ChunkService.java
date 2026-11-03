package com.funkb.platform.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.knowledge.KnowledgeService.ChunkView;
import com.funkb.platform.web.ApiException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ChunkService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String aiBaseUrl;

    public ChunkService(JdbcTemplate jdbc, ObjectMapper objectMapper, AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
    }

    public ChunkView update(long tenantId, UUID knowledgeId, UUID chunkId, String content, Boolean enabled, Integer expectedRevision) {
        ChunkRow current = require(tenantId, knowledgeId, chunkId);
        if (expectedRevision != null && expectedRevision != current.revision) {
            throw ApiException.conflict("分块已被其他人修改，请刷新后重试");
        }
        String nextContent = content == null ? current.content : content.strip();
        if (nextContent.isBlank()) {
            throw ApiException.badRequest("分块内容不能为空");
        }
        boolean nextEnabled = enabled == null ? current.enabled : enabled;
        if (nextContent.equals(current.content) && nextEnabled == current.enabled) {
            return toView(current, "indexed");
        }
        snapshot(current);
        int updated = jdbc.update(
                """
                UPDATE chunks
                SET content = ?, is_enabled = ?, content_hash = ?, content_revision = content_revision + 1,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND knowledge_id = ? AND content_revision = ?
                """,
                nextContent,
                nextEnabled,
                sha256(nextContent),
                chunkId,
                tenantId,
                knowledgeId,
                current.revision);
        if (updated == 0) {
            throw ApiException.conflict("分块已被其他人修改，请刷新后重试");
        }
        ChunkRow saved = require(tenantId, knowledgeId, chunkId);
        return toView(saved, reindex(tenantId, chunkId));
    }

    public ChunkView revert(long tenantId, UUID knowledgeId, UUID chunkId, int revision, Integer expectedRevision) {
        ChunkRow current = require(tenantId, knowledgeId, chunkId);
        if (expectedRevision != null && expectedRevision != current.revision) {
            throw ApiException.conflict("分块已被其他人修改，请刷新后重试");
        }
        List<Map<String, Object>> history = jdbc.query(
                """
                SELECT content, is_enabled
                FROM chunk_revisions
                WHERE chunk_id = ? AND tenant_id = ? AND revision = ?
                """,
                (rs, rowNum) -> Map.of("content", rs.getString("content"), "enabled", rs.getBoolean("is_enabled")),
                chunkId,
                tenantId,
                revision);
        if (history.isEmpty()) {
            throw ApiException.notFound("分块版本不存在");
        }
        Map<String, Object> target = history.get(0);
        return update(tenantId, knowledgeId, chunkId, (String) target.get("content"), (Boolean) target.get("enabled"), current.revision);
    }

    public List<Map<String, Object>> revisions(long tenantId, UUID knowledgeId, UUID chunkId) {
        require(tenantId, knowledgeId, chunkId);
        return jdbc.query(
                """
                SELECT revision, content, is_enabled, created_at
                FROM chunk_revisions
                WHERE chunk_id = ? AND tenant_id = ?
                ORDER BY revision DESC
                """,
                (rs, rowNum) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("revision", rs.getInt("revision"));
                    row.put("content", rs.getString("content"));
                    row.put("is_enabled", rs.getBoolean("is_enabled"));
                    row.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
                    return row;
                },
                chunkId,
                tenantId);
    }

    private void snapshot(ChunkRow current) {
        jdbc.update(
                """
                INSERT INTO chunk_revisions (chunk_id, tenant_id, revision, content, is_enabled)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (chunk_id, revision) DO NOTHING
                """,
                current.id,
                current.tenantId,
                current.revision,
                current.content,
                current.enabled);
    }

    public String reindex(long tenantId, UUID chunkId) {
        try {
            String body = objectMapper.writeValueAsString(Map.of("tenant_id", tenantId, "chunk_id", chunkId.toString()));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/chunks/reindex"))
                    .timeout(Duration.ofMinutes(2))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return "failed";
            }
            JsonNode payload = objectMapper.readTree(response.body());
            String status = payload.path("index_status").asText("failed");
            return "indexed".equals(status) ? "indexed" : "failed";
        } catch (Exception ex) {
            return "failed";
        }
    }

    private ChunkRow require(long tenantId, UUID knowledgeId, UUID chunkId) {
        List<ChunkRow> rows = jdbc.query(
                """
                SELECT c.id, c.tenant_id, c.knowledge_id, c.knowledge_base_id, c.chunk_index, c.chunk_type,
                       c.content, c.is_enabled, c.content_revision, c.created_at, c.updated_at
                FROM chunks c
                JOIN knowledges k ON k.id = c.knowledge_id
                WHERE c.id = ? AND c.tenant_id = ? AND c.knowledge_id = ? AND k.deleted_at IS NULL
                """,
                (rs, rowNum) -> new ChunkRow(
                        rs.getObject("id", UUID.class),
                        rs.getLong("tenant_id"),
                        rs.getObject("knowledge_id", UUID.class),
                        rs.getObject("knowledge_base_id", UUID.class),
                        rs.getInt("chunk_index"),
                        rs.getString("chunk_type"),
                        rs.getString("content"),
                        rs.getBoolean("is_enabled"),
                        rs.getInt("content_revision"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)),
                chunkId,
                tenantId,
                knowledgeId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("分块不存在");
        }
        return rows.get(0);
    }

    private static ChunkView toView(ChunkRow row, String indexStatus) {
        return new ChunkView(
                row.id,
                row.knowledgeId,
                row.knowledgeBaseId,
                row.chunkIndex,
                row.chunkType,
                row.content,
                row.enabled,
                row.revision,
                indexStatus,
                row.createdAt,
                row.updatedAt,
                "{}");
    }

    private static String sha256(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record ChunkRow(
            UUID id,
            long tenantId,
            UUID knowledgeId,
            UUID knowledgeBaseId,
            int chunkIndex,
            String chunkType,
            String content,
            boolean enabled,
            int revision,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }
}
