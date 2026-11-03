package com.funkb.platform.knowledge;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.web.ApiException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class FaqService {

    private static final int MAX_VARIANTS = 10;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ChunkService chunks;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String aiBaseUrl;
    private final StringRedisTemplate redis;
    private final Map<String, Map<String, Object>> importTasks = new ConcurrentHashMap<>();
    private final Map<UUID, String> latestImportTask = new ConcurrentHashMap<>();

    public FaqService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            ChunkService chunks,
            AiProperties aiProperties,
            StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.chunks = chunks;
        this.redis = redis;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
    }

    public FaqPage list(long tenantId, UUID kbId, Integer page, Integer pageSize, String keyword) {
        requireFaqBase(tenantId, kbId);
        int current = page == null || page < 1 ? 1 : page;
        int size = pageSize == null ? 20 : Math.min(Math.max(pageSize, 1), 100);
        String like = blankToNull(keyword) == null ? null : "%" + keyword.strip() + "%";
        Long total = jdbc.queryForObject(
                """
                SELECT count(*)
                FROM faq_entries
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                  AND (?::text IS NULL OR standard_question ILIKE ? OR answers::text ILIKE ? OR similar_questions::text ILIKE ?)
                """,
                Long.class,
                tenantId,
                kbId,
                like,
                like,
                like,
                like);
        List<FaqEntryView> rows = jdbc.query(
                """
                SELECT id, chunk_id, knowledge_id, knowledge_base_id, tag_id, is_enabled, is_recommended,
                       standard_question, similar_questions::text AS similar_questions,
                       negative_questions::text AS negative_questions, answers::text AS answers, updated_at
                FROM faq_entries
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                  AND (?::text IS NULL OR standard_question ILIKE ? OR answers::text ILIKE ? OR similar_questions::text ILIKE ?)
                ORDER BY updated_at DESC, id DESC
                LIMIT ? OFFSET ?
                """,
                (rs, rowNum) -> map(rs.getLong("id"), rs.getObject("chunk_id", UUID.class), rs.getObject("knowledge_id", UUID.class),
                        rs.getObject("knowledge_base_id", UUID.class), longOrNull(rs.getObject("tag_id")), rs.getBoolean("is_enabled"),
                        rs.getBoolean("is_recommended"), rs.getString("standard_question"), rs.getString("similar_questions"),
                        rs.getString("negative_questions"), rs.getString("answers"), rs.getObject("updated_at", OffsetDateTime.class),
                        null, null, null),
                tenantId,
                kbId,
                like,
                like,
                like,
                like,
                size,
                (current - 1L) * size);
        return new FaqPage(rows, total == null ? 0 : total, current, size);
    }

    @Transactional
    public FaqEntryView create(long tenantId, UUID kbId, EntryWrite request) {
        requireFaqBase(tenantId, kbId);
        Normalized entry = normalize(request);
        UUID knowledgeId = ensureHolder(tenantId, kbId);
        UUID chunkId = UUID.randomUUID();
        Integer chunkIndex = jdbc.queryForObject(
                "SELECT COALESCE(MAX(chunk_index), -1) + 1 FROM chunks WHERE knowledge_id = ?",
                Integer.class,
                knowledgeId);
        String content = content(entry);
        jdbc.update(
                """
                INSERT INTO chunks (
                    id, tenant_id, knowledge_base_id, knowledge_id, chunk_type,
                    chunk_index, content, content_hash, is_enabled
                ) VALUES (?, ?, ?, ?, 'faq', ?, ?, ?, TRUE)
                """,
                chunkId,
                tenantId,
                kbId,
                knowledgeId,
                chunkIndex == null ? 0 : chunkIndex,
                content,
                sha256(content));
        Long id = jdbc.queryForObject(
                """
                INSERT INTO faq_entries (
                    tenant_id, knowledge_base_id, knowledge_id, chunk_id, standard_question,
                    similar_questions, negative_questions, answers, is_enabled, is_recommended
                ) VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), TRUE, FALSE)
                RETURNING id
                """,
                Long.class,
                tenantId,
                kbId,
                knowledgeId,
                chunkId,
                entry.standardQuestion(),
                json(entry.similarQuestions()),
                json(entry.negativeQuestions()),
                json(entry.answers()));
        scheduleReindex(tenantId, chunkId);
        return get(tenantId, kbId, id);
    }

    @Transactional
    public FaqEntryView update(long tenantId, UUID kbId, long entryId, EntryWrite request) {
        requireFaqBase(tenantId, kbId);
        Stored current = requireEntry(tenantId, kbId, entryId);
        Normalized entry = normalize(request);
        String content = content(entry);
        jdbc.update(
                """
                UPDATE chunks
                SET content = ?, content_hash = ?, is_enabled = TRUE, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ?
                """,
                content,
                sha256(content),
                current.chunkId(),
                tenantId);
        jdbc.update(
                """
                UPDATE faq_entries
                SET standard_question = ?, similar_questions = CAST(? AS jsonb), negative_questions = CAST(? AS jsonb),
                    answers = CAST(? AS jsonb), is_enabled = TRUE, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                entry.standardQuestion(),
                json(entry.similarQuestions()),
                json(entry.negativeQuestions()),
                json(entry.answers()),
                entryId,
                tenantId);
        scheduleReindex(tenantId, current.chunkId());
        return get(tenantId, kbId, entryId);
    }

    @Transactional
    public void delete(long tenantId, UUID kbId, List<Long> ids) {
        requireFaqBase(tenantId, kbId);
        if (ids == null || ids.isEmpty()) {
            throw ApiException.badRequest("请选择要删除的问答");
        }
        for (Long id : ids) {
            if (id == null) {
                continue;
            }
            Stored current = requireEntry(tenantId, kbId, id);
            jdbc.update(
                    """
                    UPDATE chunks SET is_enabled = FALSE, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND tenant_id = ?
                    """,
                    current.chunkId(),
                    tenantId);
            jdbc.update(
                    """
                    UPDATE faq_entries SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                    """,
                    id,
                    tenantId);
            scheduleReindex(tenantId, current.chunkId());
        }
    }

    @Transactional
    public Map<String, Object> importEntries(long tenantId, UUID kbId, JsonNode body) {
        requireFaqBase(tenantId, kbId);
        JsonNode entries = body == null ? null : body.get("entries");
        if (entries == null || !entries.isArray() || entries.isEmpty()) {
            throw ApiException.badRequest("没有可导入的问答");
        }
        if (entries.size() > 200) {
            throw ApiException.badRequest("一次最多导入 200 条问答");
        }
        String mode = "replace".equals(body.path("mode").asText("append")) ? "replace" : "append";
        if ("replace".equals(mode)) {
            List<Long> existing = jdbc.query(
                    """
                    SELECT id FROM faq_entries
                    WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                    """,
                    (rs, rowNum) -> rs.getLong("id"),
                    tenantId,
                    kbId);
            if (!existing.isEmpty()) {
                delete(tenantId, kbId, existing);
            }
        }
        int added = 0;
        int failed = 0;
        List<Map<String, Object>> success = new ArrayList<>();
        int index = 0;
        for (JsonNode item : entries) {
            index++;
            try {
                FaqEntryView created = create(tenantId, kbId, toWrite(item));
                added++;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", index);
                row.put("seq_id", created.id());
                row.put("standard_question", created.standardQuestion());
                success.add(row);
            } catch (ApiException ex) {
                failed++;
            }
        }
        if (added == 0) {
            throw ApiException.badRequest("没有导入成功的问答，请检查问题和答案");
        }
        String taskId = "faqimp_" + UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> progress = new LinkedHashMap<>();
        progress.put("task_id", taskId);
        progress.put("kb_id", kbId.toString());
        progress.put("tenant_id", tenantId);
        progress.put("status", "completed");
        progress.put("progress", 100);
        progress.put("total", entries.size());
        progress.put("processed", entries.size());
        progress.put("success_count", added);
        progress.put("failed_count", failed);
        progress.put("skipped_count", 0);
        progress.put("added_count", added);
        progress.put("import_mode", mode);
        progress.put("message", "已导入 " + added + " 条问答");
        progress.put("imported_at", Instant.now().toString());
        progress.put("display_status", "open");
        progress.put("success_entries", success);
        rememberImport(kbId, progress);
        return progressView(progress);
    }

    public Map<String, Object> importProgress(long tenantId, String taskId) {
        Map<String, Object> stored = loadImport(taskId);
        if (stored == null || !sameTenant(stored.get("tenant_id"), tenantId)) {
            throw ApiException.notFound("导入任务不存在");
        }
        return progressView(stored);
    }

    public void updateImportDisplay(long tenantId, UUID kbId, String displayStatus) {
        requireFaqBase(tenantId, kbId);
        if (!"open".equals(displayStatus) && !"close".equals(displayStatus)) {
            throw ApiException.badRequest("显示状态无效");
        }
        String taskId = latestImportTask.get(kbId);
        if (taskId == null) {
            taskId = redisValue("funkb:faq-import-latest:" + kbId);
        }
        Map<String, Object> stored = loadImport(taskId);
        if (stored != null && sameTenant(stored.get("tenant_id"), tenantId)) {
            stored.put("display_status", displayStatus);
            rememberImport(kbId, stored);
        }
    }

    private void rememberImport(UUID kbId, Map<String, Object> progress) {
        String taskId = String.valueOf(progress.get("task_id"));
        importTasks.put(taskId, progress);
        latestImportTask.put(kbId, taskId);
        try {
            String json = objectMapper.writeValueAsString(progress);
            redis.opsForValue().set("funkb:faq-import:" + taskId, json, Duration.ofDays(7));
            redis.opsForValue().set("funkb:faq-import-latest:" + kbId, taskId, Duration.ofDays(7));
        } catch (Exception ignored) {
            // Redis 不可用时仍保留进程内进度。
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadImport(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        Map<String, Object> memory = importTasks.get(taskId);
        if (memory != null) {
            return memory;
        }
        String json = redisValue("funkb:faq-import:" + taskId);
        if (json == null) {
            return null;
        }
        try {
            Map<String, Object> stored = objectMapper.readValue(json, Map.class);
            importTasks.put(taskId, stored);
            return stored;
        } catch (Exception ex) {
            return null;
        }
    }

    private String redisValue(String key) {
        try {
            return redis.opsForValue().get(key);
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean sameTenant(Object stored, long tenantId) {
        return stored instanceof Number number && number.longValue() == tenantId;
    }

    private static EntryWrite toWrite(JsonNode item) {
        return new EntryWrite(
                item.path("standard_question").asText(""),
                textList(item.get("similar_questions")),
                textList(item.get("negative_questions")),
                textList(item.get("answers")),
                item.hasNonNull("tag_id") ? item.path("tag_id").asLong() : null,
                item.has("is_enabled") ? item.path("is_enabled").asBoolean(true) : null,
                item.has("is_recommended") ? item.path("is_recommended").asBoolean(false) : null);
    }

    private static List<String> textList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        node.forEach(item -> values.add(item.asText("")));
        return values;
    }

    private static Map<String, Object> progressView(Map<String, Object> stored) {
        Map<String, Object> view = new LinkedHashMap<>(stored);
        view.remove("tenant_id");
        return view;
    }

    public List<FaqEntryView> search(long tenantId, UUID kbId, String query, Double threshold, Integer matchCount) {
        requireFaqBase(tenantId, kbId);
        String text = query == null ? "" : query.strip();
        if (text.isEmpty()) {
            throw ApiException.badRequest("请输入要检索的问题");
        }
        int limit = matchCount == null || matchCount < 1 ? 10 : Math.min(matchCount, 50);
        double floor = threshold == null ? 0.7 : Math.min(Math.max(threshold, 0), 1);
        List<JsonNode> hits = retrieve(tenantId, kbId, text, Math.max(limit * 3, 10));
        List<FaqEntryView> matched = new ArrayList<>();
        for (JsonNode hit : hits) {
            String chunkId = hit.path("id").asText("");
            if (chunkId.isBlank()) {
                continue;
            }
            List<FaqEntryView> rows = jdbc.query(
                    """
                    SELECT id, chunk_id, knowledge_id, knowledge_base_id, tag_id, is_enabled, is_recommended,
                           standard_question, similar_questions::text AS similar_questions,
                           negative_questions::text AS negative_questions, answers::text AS answers, updated_at
                    FROM faq_entries
                    WHERE tenant_id = ? AND knowledge_base_id = ? AND chunk_id = ? AND deleted_at IS NULL AND is_enabled
                    """,
                    (rs, rowNum) -> map(rs.getLong("id"), rs.getObject("chunk_id", UUID.class), rs.getObject("knowledge_id", UUID.class),
                            rs.getObject("knowledge_base_id", UUID.class), longOrNull(rs.getObject("tag_id")), rs.getBoolean("is_enabled"),
                            rs.getBoolean("is_recommended"), rs.getString("standard_question"), rs.getString("similar_questions"),
                            rs.getString("negative_questions"), rs.getString("answers"), rs.getObject("updated_at", OffsetDateTime.class),
                            null, null, null),
                    tenantId,
                    kbId,
                    UUID.fromString(chunkId));
            if (rows.isEmpty()) {
                continue;
            }
            FaqEntryView entry = rows.get(0);
            Match match = match(text, entry);
            if (match.rejected()) {
                continue;
            }
            double recall = hit.path("score").asDouble(0);
            double score = 0.45 * Math.min(Math.max(recall, 0), 1) + 0.55 * match.questionScore();
            if (score < floor) {
                continue;
            }
            matched.add(withScore(entry, score, match.kind(), match.question()));
        }
        matched.sort(Comparator.comparingDouble((FaqEntryView row) -> row.score() == null ? 0 : row.score()).reversed());
        return matched.size() <= limit ? matched : matched.subList(0, limit);
    }

    private Match match(String query, FaqEntryView entry) {
        double bestQuestion = overlap(query, entry.standardQuestion());
        String matched = entry.standardQuestion();
        String kind = "question";
        for (String similar : entry.similarQuestions()) {
            double score = overlap(query, similar);
            if (score > bestQuestion) {
                bestQuestion = score;
                matched = similar;
                kind = "similar";
            }
        }
        double bestNegative = 0;
        for (String negative : entry.negativeQuestions()) {
            bestNegative = Math.max(bestNegative, overlap(query, negative));
        }
        boolean rejected = bestNegative >= 0.8 && bestNegative > bestQuestion;
        return new Match(rejected, bestQuestion, matched, kind);
    }

    private List<JsonNode> retrieve(long tenantId, UUID kbId, String query, int topK) {
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("tenant_id", tenantId);
            body.put("query", query);
            body.putArray("knowledge_base_ids").add(kbId.toString());
            body.put("top_k", topK);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/rag/search"))
                    .timeout(Duration.ofMinutes(2))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.unavailable("检索服务不可用");
            }
            JsonNode results = objectMapper.readTree(response.body()).path("results");
            List<JsonNode> rows = new ArrayList<>();
            if (results.isArray()) {
                results.forEach(rows::add);
            }
            return rows;
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("检索服务不可用");
        }
    }

    private void scheduleReindex(long tenantId, UUID chunkId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                chunks.reindex(tenantId, chunkId);
            }
        });
    }

    private UUID ensureHolder(long tenantId, UUID kbId) {
        List<UUID> existing = jdbc.query(
                """
                SELECT id FROM knowledges
                WHERE tenant_id = ? AND knowledge_base_id = ? AND type = 'faq' AND deleted_at IS NULL
                ORDER BY created_at
                LIMIT 1
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                tenantId,
                kbId);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO knowledges (
                    id, tenant_id, knowledge_base_id, type, title,
                    parse_status, enable_status, file_name, file_type
                ) VALUES (?, ?, ?, 'faq', 'FAQ', 'completed', 'enabled', 'faq.json', 'faq')
                """,
                id,
                tenantId,
                kbId);
        return id;
    }

    private void requireFaqBase(long tenantId, UUID kbId) {
        List<String> types = jdbc.query(
                """
                SELECT type, embedding_model_id
                FROM knowledge_bases
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> rs.getString("type") + "\n" + (rs.getString("embedding_model_id") == null ? "" : rs.getString("embedding_model_id")),
                kbId,
                tenantId);
        if (types.isEmpty()) {
            throw ApiException.notFound("知识库不存在");
        }
        String[] parts = types.get(0).split("\n", -1);
        if (!"faq".equals(parts[0])) {
            throw ApiException.badRequest("只有 FAQ 知识库可以管理问答");
        }
        if (parts.length < 2 || parts[1].isBlank()) {
            throw ApiException.badRequest("FAQ 知识库需要向量模型");
        }
    }

    private Stored requireEntry(long tenantId, UUID kbId, long entryId) {
        List<Stored> rows = jdbc.query(
                """
                SELECT id, chunk_id FROM faq_entries
                WHERE id = ? AND tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> new Stored(rs.getLong("id"), rs.getObject("chunk_id", UUID.class)),
                entryId,
                tenantId,
                kbId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("问答不存在");
        }
        return rows.get(0);
    }

    private FaqEntryView get(long tenantId, UUID kbId, long entryId) {
        List<FaqEntryView> rows = jdbc.query(
                """
                SELECT id, chunk_id, knowledge_id, knowledge_base_id, tag_id, is_enabled, is_recommended,
                       standard_question, similar_questions::text AS similar_questions,
                       negative_questions::text AS negative_questions, answers::text AS answers, updated_at
                FROM faq_entries
                WHERE id = ? AND tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> map(rs.getLong("id"), rs.getObject("chunk_id", UUID.class), rs.getObject("knowledge_id", UUID.class),
                        rs.getObject("knowledge_base_id", UUID.class), longOrNull(rs.getObject("tag_id")), rs.getBoolean("is_enabled"),
                        rs.getBoolean("is_recommended"), rs.getString("standard_question"), rs.getString("similar_questions"),
                        rs.getString("negative_questions"), rs.getString("answers"), rs.getObject("updated_at", OffsetDateTime.class),
                        null, null, null),
                entryId,
                tenantId,
                kbId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("问答不存在");
        }
        return rows.get(0);
    }

    private FaqEntryView map(
            long id, UUID chunkId, UUID knowledgeId, UUID kbId, Long tagId, boolean enabled, boolean recommended,
            String question, String similar, String negative, String answers, OffsetDateTime updatedAt,
            Double score, String matchType, String matchedQuestion) {
        return new FaqEntryView(
                id,
                chunkId.toString(),
                knowledgeId.toString(),
                kbId.toString(),
                tagId,
                enabled,
                recommended,
                question,
                readStrings(similar),
                readStrings(negative),
                readStrings(answers),
                updatedAt,
                score,
                matchType,
                matchedQuestion);
    }

    private FaqEntryView withScore(FaqEntryView entry, double score, String kind, String matched) {
        return new FaqEntryView(
                entry.id(),
                entry.chunkId(),
                entry.knowledgeId(),
                entry.knowledgeBaseId(),
                entry.tagId(),
                entry.enabled(),
                entry.recommended(),
                entry.standardQuestion(),
                entry.similarQuestions(),
                entry.negativeQuestions(),
                entry.answers(),
                entry.updatedAt(),
                Math.round(score * 1000d) / 1000d,
                kind,
                matched);
    }

    private Normalized normalize(EntryWrite request) {
        if (request == null || request.standardQuestion() == null || request.standardQuestion().isBlank()) {
            throw ApiException.badRequest("标准问题不能为空");
        }
        String question = request.standardQuestion().strip();
        if (question.length() > 200) {
            throw ApiException.badRequest("标准问题不能超过 200 个字符");
        }
        List<String> answers = clean(request.answers(), 20);
        if (answers.isEmpty()) {
            throw ApiException.badRequest("至少填写一个答案");
        }
        return new Normalized(question, clean(request.similarQuestions(), MAX_VARIANTS), clean(request.negativeQuestions(), MAX_VARIANTS), answers);
    }

    private static List<String> clean(List<String> values, int limit) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) {
                continue;
            }
            unique.add(value.strip());
            if (unique.size() >= limit) {
                break;
            }
        }
        return List.copyOf(unique);
    }

    private static String content(Normalized entry) {
        StringBuilder body = new StringBuilder();
        body.append("问题：").append(entry.standardQuestion());
        if (!entry.similarQuestions().isEmpty()) {
            body.append("\n相似问：").append(String.join("；", entry.similarQuestions()));
        }
        body.append("\n答案：").append(String.join("\n", entry.answers()));
        return body.toString();
    }

    private String json(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values);
        } catch (Exception ex) {
            throw ApiException.badRequest("问答内容无法保存");
        }
    }

    private List<String> readStrings(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> values = new ArrayList<>();
            node.forEach(item -> {
                if (item.isTextual() && !item.asText().isBlank()) {
                    values.add(item.asText());
                }
            });
            return values;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static Long longOrNull(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static double overlap(String query, String text) {
        String left = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        String right = text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
        if (left.isEmpty() || right.isEmpty()) {
            return 0;
        }
        if (right.contains(left) || left.contains(right)) {
            return 1;
        }
        Set<String> queryGrams = grams(left);
        Set<String> textGrams = grams(right);
        if (queryGrams.isEmpty() || textGrams.isEmpty()) {
            return 0;
        }
        long hit = 0;
        for (String gram : queryGrams) {
            if (textGrams.contains(gram)) {
                hit++;
            }
        }
        return (double) hit / queryGrams.size();
    }

    private static Set<String> grams(String text) {
        String compact = text.replaceAll("\\s+", "");
        Set<String> grams = new LinkedHashSet<>();
        if (compact.length() < 2) {
            if (!compact.isEmpty()) {
                grams.add(compact);
            }
            return grams;
        }
        for (int i = 0; i < compact.length() - 1; i++) {
            grams.add(compact.substring(i, i + 2));
        }
        return grams;
    }

    public record EntryWrite(
            @JsonProperty("standard_question") String standardQuestion,
            @JsonProperty("similar_questions") List<String> similarQuestions,
            @JsonProperty("negative_questions") List<String> negativeQuestions,
            List<String> answers,
            @JsonProperty("tag_id") Long tagId,
            @JsonProperty("is_enabled") Boolean enabled,
            @JsonProperty("is_recommended") Boolean recommended) {
    }

    public record DeleteRequest(List<Long> ids) {
    }

    public record SearchRequest(
            @JsonProperty("query_text") String queryText,
            @JsonProperty("vector_threshold") Double vectorThreshold,
            @JsonProperty("match_count") Integer matchCount) {
    }

    public record FaqPage(
            List<FaqEntryView> data,
            long total,
            int page,
            @JsonProperty("page_size") int pageSize) {
    }

    public record FaqEntryView(
            long id,
            @JsonProperty("chunk_id") String chunkId,
            @JsonProperty("knowledge_id") String knowledgeId,
            @JsonProperty("knowledge_base_id") String knowledgeBaseId,
            @JsonProperty("tag_id") Long tagId,
            @JsonProperty("is_enabled") boolean enabled,
            @JsonProperty("is_recommended") boolean recommended,
            @JsonProperty("standard_question") String standardQuestion,
            @JsonProperty("similar_questions") List<String> similarQuestions,
            @JsonProperty("negative_questions") List<String> negativeQuestions,
            List<String> answers,
            @JsonProperty("updated_at") OffsetDateTime updatedAt,
            Double score,
            @JsonProperty("match_type") String matchType,
            @JsonProperty("matched_question") String matchedQuestion) {
    }

    private record Normalized(String standardQuestion, List<String> similarQuestions, List<String> negativeQuestions, List<String> answers) {
    }

    private record Stored(long id, UUID chunkId) {
    }

    private record Match(boolean rejected, double questionScore, String question, String kind) {
    }
}
