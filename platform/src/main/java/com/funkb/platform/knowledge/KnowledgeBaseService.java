package com.funkb.platform.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.model.ModelService;
import com.funkb.platform.task.DocumentTaskQueue;
import com.funkb.platform.web.ApiException;
import com.funkb.platform.wiki.WikiPageService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class KnowledgeBaseService {

    private static final Set<String> TYPES = Set.of("document", "faq", "wiki");

    private static final String SELECT_ONE = """
            SELECT kb.id, kb.tenant_id, kb.creator_id, u.username AS creator_name, kb.name, kb.description, kb.type,
                   kb.summary_model_id, kb.embedding_model_id,
                   kb.indexing_strategy::text AS indexing_strategy,
                   kb.chunking_config::text AS chunking_config,
                   kb.is_pinned, kb.created_at, kb.updated_at,
                   (SELECT count(*) FROM knowledges k
                     WHERE k.knowledge_base_id = kb.id AND k.deleted_at IS NULL) AS knowledge_count,
                   (SELECT count(*) FROM chunks c
                     WHERE c.knowledge_base_id = kb.id
                       AND EXISTS (
                         SELECT 1 FROM knowledges k
                         WHERE k.id = c.knowledge_id AND k.deleted_at IS NULL
                       )) AS chunk_count,
                   (SELECT count(*) FROM knowledges k
                     WHERE k.knowledge_base_id = kb.id AND k.deleted_at IS NULL
                       AND k.parse_status IN ('pending', 'processing', 'finalizing')) AS processing_count
            FROM knowledge_bases kb
            LEFT JOIN users u ON u.id = kb.creator_id
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ModelService modelService;
    private final DocumentTaskQueue taskQueue;
    private final WikiPageService wikiPages;
    private final RowMapper<KnowledgeBaseView> rowMapper;

    public KnowledgeBaseService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            ModelService modelService,
            DocumentTaskQueue taskQueue,
            WikiPageService wikiPages) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.modelService = modelService;
        this.taskQueue = taskQueue;
        this.wikiPages = wikiPages;
        this.rowMapper = (rs, rowNum) -> new KnowledgeBaseView(
                rs.getObject("id", UUID.class),
                rs.getLong("tenant_id"),
                rs.getObject("creator_id", UUID.class),
                rs.getString("creator_name"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("type"),
                rs.getString("summary_model_id"),
                rs.getString("embedding_model_id"),
                readJson(rs.getString("indexing_strategy")),
                readJson(rs.getString("chunking_config")),
                rs.getLong("knowledge_count"),
                rs.getLong("chunk_count"),
                rs.getLong("processing_count"),
                rs.getLong("processing_count") > 0,
                rs.getBoolean("is_pinned"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    public List<KnowledgeBaseView> list(long tenantId) {
        return jdbc.query(
                SELECT_ONE + " WHERE kb.tenant_id = ? AND kb.deleted_at IS NULL ORDER BY kb.is_pinned DESC, kb.updated_at DESC",
                rowMapper,
                tenantId);
    }

    public KnowledgeBaseView get(long tenantId, UUID id) {
        List<KnowledgeBaseView> rows = jdbc.query(
                SELECT_ONE + " WHERE kb.id = ? AND kb.tenant_id = ? AND kb.deleted_at IS NULL",
                rowMapper,
                id,
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("知识库不存在");
        }
        return rows.get(0);
    }

    public long countDocuments(long tenantId, UUID id) {
        return get(tenantId, id).knowledgeCount();
    }

    @Transactional
    public KnowledgeBaseView create(long tenantId, UUID creatorId, KnowledgeBaseWrite request) {
        if (request == null) {
            throw ApiException.badRequest("知识库名称不能为空");
        }
        String name = requireName(request.name());
        String type = normalizeType(request.type());
        String summaryModelId = blankToNull(request.summaryModelId());
        String embeddingModelId = blankToNull(request.embeddingModelId());
        modelService.requireModel(tenantId, summaryModelId, "KnowledgeQA");
        modelService.requireModel(tenantId, embeddingModelId, "Embedding");
        UUID id = jdbc.queryForObject(
                """
                INSERT INTO knowledge_bases (
                    tenant_id, creator_id, name, description, type,
                    summary_model_id, embedding_model_id, chunking_config, indexing_strategy
                ) VALUES (
                    ?, ?, ?, ?, ?, ?, ?,
                    COALESCE(CAST(? AS jsonb), '{"chunk_size":512,"chunk_overlap":50}'::jsonb),
                    COALESCE(CAST(? AS jsonb), '{"vector_enabled":true,"keyword_enabled":true,"wiki_enabled":false,"graph_enabled":false}'::jsonb)
                )
                RETURNING id
                """,
                UUID.class,
                tenantId,
                creatorId,
                name,
                blankToNull(request.description()),
                type,
                summaryModelId,
                embeddingModelId,
                jsonOrNull(request.chunkingConfig()),
                jsonOrNull(request.indexingStrategy()));
        return get(tenantId, id);
    }

    @Transactional
    public KnowledgeBaseView update(long tenantId, UUID id, KnowledgeBaseWrite request) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            throw ApiException.badRequest("知识库名称不能为空");
        }
        KnowledgeBaseView current = get(tenantId, id);
        String summaryModelId = firstText(request.summaryModelId(), configText(request, true), current.summaryModelId());
        String embeddingModelId = firstText(request.embeddingModelId(), configText(request, false), current.embeddingModelId());
        modelService.requireModel(tenantId, blankToNull(summaryModelId), "KnowledgeQA");
        modelService.requireModel(tenantId, blankToNull(embeddingModelId), "Embedding");
        JsonNode chunking = firstJson(request.chunkingConfig(), request.config() == null ? null : request.config().chunkingConfig(), current.chunkingConfig());
        JsonNode indexing = firstJson(request.indexingStrategy(), request.config() == null ? null : request.config().indexingStrategy(), current.indexingStrategy());
        String description = request.description() == null ? current.description() : blankToNull(request.description());
        jdbc.update(
                """
                UPDATE knowledge_bases
                SET name = ?, description = ?, summary_model_id = ?, embedding_model_id = ?,
                    chunking_config = CAST(? AS jsonb), indexing_strategy = CAST(? AS jsonb),
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                requireName(request.name()),
                description,
                blankToNull(summaryModelId),
                blankToNull(embeddingModelId),
                writeJson(chunking),
                writeJson(indexing),
                id,
                tenantId);
        if (wikiEnabled(indexing) && !wikiEnabled(current.indexingStrategy())) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    wikiPages.start(tenantId, id);
                }
            });
        }
        return get(tenantId, id);
    }

    @Transactional
    public KnowledgeBaseView applyInitialization(long tenantId, UUID id, JsonNode body) {
        KnowledgeBaseView current = get(tenantId, id);
        if (body == null || !body.isObject()) {
            throw ApiException.badRequest("配置不能为空");
        }
        String summaryModelId = firstPresent(body, "llmModelId", "llm_model_id");
        if (summaryModelId == null || summaryModelId.isBlank()) {
            throw ApiException.badRequest("LLM模型不能为空");
        }
        String embeddingModelId = firstPresent(body, "embeddingModelId", "embedding_model_id");
        modelService.requireModel(tenantId, summaryModelId, "KnowledgeQA");
        if (embeddingModelId != null && !embeddingModelId.isBlank()) {
            modelService.requireModel(tenantId, embeddingModelId, "Embedding");
        } else {
            embeddingModelId = current.embeddingModelId();
        }
        ObjectNode chunking = current.chunkingConfig() instanceof ObjectNode object
                ? object.deepCopy()
                : objectMapper.createObjectNode();
        JsonNode splitting = body.has("documentSplitting") ? body.get("documentSplitting") : body.get("document_splitting");
        if (splitting != null && splitting.isObject()) {
            copyField(splitting, chunking, "chunkSize", "chunk_size", "chunk_size");
            copyField(splitting, chunking, "chunkOverlap", "chunk_overlap", "chunk_overlap");
            copyField(splitting, chunking, "separators", "separators", "separators");
            copyField(splitting, chunking, "strategy", "strategy", "strategy");
            copyField(splitting, chunking, "tokenLimit", "token_limit", "token_limit");
            copyField(splitting, chunking, "languages", "languages", "languages");
            copyField(splitting, chunking, "enableParentChild", "enable_parent_child", "enable_parent_child");
            copyField(splitting, chunking, "parentChunkSize", "parent_chunk_size", "parent_chunk_size");
            copyField(splitting, chunking, "childChunkSize", "child_chunk_size", "child_chunk_size");
            copyField(splitting, chunking, "parserEngineRules", "parser_engine_rules", "parser_engine_rules");
            copyField(splitting, chunking, "tableMetadataInstructions", "table_metadata_instructions", "table_metadata_instructions");
        }
        jdbc.update(
                """
                UPDATE knowledge_bases
                SET summary_model_id = ?, embedding_model_id = ?, chunking_config = CAST(? AS jsonb),
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                summaryModelId.trim(),
                blankToNull(embeddingModelId),
                writeJson(chunking),
                id,
                tenantId);
        return get(tenantId, id);
    }

    @Transactional
    public KnowledgeBaseView togglePin(long tenantId, UUID id) {
        get(tenantId, id);
        jdbc.update(
                """
                UPDATE knowledge_bases
                SET is_pinned = NOT is_pinned, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                id,
                tenantId);
        return get(tenantId, id);
    }

    @Transactional
    public void delete(long tenantId, UUID id) {
        get(tenantId, id);
        jdbc.update(
                """
                UPDATE knowledge_bases
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                id,
                tenantId);
        jdbc.update(
                """
                UPDATE knowledges
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE knowledge_base_id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                id,
                tenantId);
        jdbc.update("DELETE FROM chunks WHERE knowledge_base_id = ? AND tenant_id = ?", id, tenantId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                taskQueue.enqueueKbDelete(tenantId, id);
            }
        });
    }

    private void copyField(JsonNode from, ObjectNode to, String camel, String snake, String target) {
        JsonNode value = from.has(camel) ? from.get(camel) : from.get(snake);
        if (value != null && !value.isNull()) {
            to.set(target, value);
        }
    }

    private static String firstPresent(JsonNode body, String camel, String snake) {
        JsonNode value = body.has(camel) ? body.get(camel) : body.get(snake);
        if (value == null || value.isNull()) {
            return null;
        }
        return value.asText();
    }

    private static String configText(KnowledgeBaseWrite request, boolean summary) {
        if (request.config() == null) {
            return null;
        }
        return summary ? request.config().summaryModelId() : request.config().embeddingModelId();
    }

    private static String firstText(String first, String second, String fallback) {
        if (first != null) {
            return first;
        }
        if (second != null) {
            return second;
        }
        return fallback;
    }

    private static JsonNode firstJson(JsonNode first, JsonNode second, JsonNode fallback) {
        if (first != null && !first.isNull()) {
            return first;
        }
        if (second != null && !second.isNull()) {
            return second;
        }
        return fallback;
    }

    private JsonNode readJson(String json) {
        if (json == null || json.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private String jsonOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return writeJson(node);
    }

    private String writeJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node == null ? objectMapper.createObjectNode() : node);
        } catch (Exception ex) {
            throw ApiException.badRequest("配置不是合法 JSON");
        }
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("知识库名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 255) {
            throw ApiException.badRequest("名称不能超过 255 个字符");
        }
        return trimmed;
    }

    private static String normalizeType(String type) {
        String value = type == null || type.isBlank() ? "document" : type.trim().toLowerCase(Locale.ROOT);
        if (!TYPES.contains(value)) {
            throw ApiException.badRequest("知识库类型必须是 document、faq 或 wiki");
        }
        return value;
    }

    private static boolean wikiEnabled(JsonNode indexing) {
        return indexing != null && indexing.path("wiki_enabled").asBoolean(false);
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    public record KnowledgeBaseConfig(
            JsonNode chunkingConfig,
            JsonNode indexingStrategy,
            String summaryModelId,
            String embeddingModelId) {
    }

    public record KnowledgeBaseWrite(
            String name,
            String description,
            String type,
            String summaryModelId,
            String embeddingModelId,
            JsonNode chunkingConfig,
            JsonNode indexingStrategy,
            KnowledgeBaseConfig config) {
    }

    public record KnowledgeBaseView(
            UUID id,
            long tenantId,
            UUID creatorId,
            String creatorName,
            String name,
            String description,
            String type,
            String summaryModelId,
            String embeddingModelId,
            JsonNode indexingStrategy,
            JsonNode chunkingConfig,
            long knowledgeCount,
            long chunkCount,
            long processingCount,
            boolean isProcessing,
            boolean isPinned,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {

        // 文件统一落本地磁盘；前端缺少该字段会拦截上传。
        public Map<String, String> getStorageProviderConfig() {
            return Map.of("provider", "local");
        }
    }
}
