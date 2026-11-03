package com.funkb.platform.memory;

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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MemoryService {

    private static final Logger log = LoggerFactory.getLogger(MemoryService.class);
    private static final double VECTOR_MATCH = 0.62;
    private static final Set<String> KINDS = Set.of("profile", "preference", "fact", "task", "interest");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final String aiBaseUrl;
    private final HttpClient httpClient;
    private final ScheduledExecutorService distillExecutor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "memory-distill");
        thread.setDaemon(true);
        return thread;
    });

    public MemoryService(
            JdbcTemplate jdbc, ObjectMapper objectMapper, StringRedisTemplate redis, AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.redis = redis;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    public Map<String, Object> settings(UUID userId, long tenantId) {
        Config config = config(tenantId);
        boolean userEnabled = userEnabled(tenantId, userId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workspace_enabled", config.enabled());
        data.put("user_enabled", userEnabled);
        data.put("effective", config.enabled() && userEnabled);
        data.put("write_mode", config.writeMode());
        data.put("item_count", count(tenantId, userId, null));
        data.put("max_items", config.maxItems());
        return data;
    }

    @Transactional
    public Map<String, Object> updateEnabled(UUID userId, long tenantId, boolean enabled) {
        jdbc.update(
                """
                INSERT INTO memory_user_settings (tenant_id, user_id, enabled)
                VALUES (?, ?, ?)
                ON CONFLICT (tenant_id, user_id) DO UPDATE SET enabled = EXCLUDED.enabled
                """,
                tenantId,
                userId,
                enabled);
        return settings(userId, tenantId);
    }

    public Map<String, Object> configView(long tenantId) {
        return config(tenantId).view();
    }

    @Transactional
    public Map<String, Object> updateConfig(UUID userId, long tenantId, JsonNode body) {
        requireAdmin(userId, tenantId);
        Config current = config(tenantId);
        JsonNode request = body == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : body;
        boolean enabled = request.has("enabled") ? request.path("enabled").asBoolean(false) : current.enabled();
        String writeMode = request.has("write_mode") ? writeMode(request.path("write_mode").asText("")) : current.writeMode();
        int maxItems = clamp(request.path("max_items").asInt(current.maxItems()), 10, 2000, current.maxItems());
        int delay = clamp(request.path("extract_delay_seconds").asInt(current.extractDelaySeconds()), 5, 3600, current.extractDelaySeconds());
        int interval = clamp(
                request.path("extract_min_interval_seconds").asInt(current.extractMinIntervalSeconds()),
                0,
                86400,
                current.extractMinIntervalSeconds());
        int threshold = clamp(request.path("interest_threshold").asInt(current.interestThreshold()), 1, 20, current.interestThreshold());
        jdbc.update(
                """
                INSERT INTO memory_configs (
                    tenant_id, enabled, write_mode, extract_model_id, max_items, extract_delay_seconds,
                    extract_min_interval_seconds, extract_instructions, interest_threshold, retrieval_conditioning,
                    embedding_model_id, vector_recall
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id) DO UPDATE SET
                    enabled = EXCLUDED.enabled,
                    write_mode = EXCLUDED.write_mode,
                    extract_model_id = EXCLUDED.extract_model_id,
                    max_items = EXCLUDED.max_items,
                    extract_delay_seconds = EXCLUDED.extract_delay_seconds,
                    extract_min_interval_seconds = EXCLUDED.extract_min_interval_seconds,
                    extract_instructions = EXCLUDED.extract_instructions,
                    interest_threshold = EXCLUDED.interest_threshold,
                    retrieval_conditioning = EXCLUDED.retrieval_conditioning,
                    embedding_model_id = EXCLUDED.embedding_model_id,
                    vector_recall = EXCLUDED.vector_recall,
                    updated_at = CURRENT_TIMESTAMP
                """,
                tenantId,
                enabled,
                writeMode,
                clip(request.path("extract_model_id").asText(current.extractModelId()), 64),
                maxItems,
                delay,
                interval,
                clip(request.path("extract_instructions").asText(current.extractInstructions()), 2000),
                threshold,
                request.has("retrieval_conditioning")
                        ? request.path("retrieval_conditioning").asBoolean(true)
                        : current.retrievalConditioning(),
                clip(request.path("embedding_model_id").asText(current.embeddingModelId()), 64),
                request.has("vector_recall") ? request.path("vector_recall").asBoolean(true) : current.vectorRecall());
        return config(tenantId).view();
    }

    public Map<String, Object> listItems(UUID userId, long tenantId, String status, int limit, int offset) {
        String normalized = status(status);
        int size = Math.min(Math.max(limit, 1), 100);
        int start = Math.max(offset, 0);
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT id, kind, content, topic, importance, origin, status, source_session_id, source_message_id,
                       valid_from, invalid_at, superseded_by, last_used_at, use_count, created_at, updated_at
                FROM memory_items
                WHERE tenant_id = ? AND user_id = ? AND status = ?
                ORDER BY updated_at DESC
                LIMIT ? OFFSET ?
                """,
                (rs, row) -> item(rs),
                tenantId,
                userId,
                normalized,
                size,
                start);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", rows);
        body.put("total", count(tenantId, userId, normalized));
        return body;
    }

    @Transactional
    public Map<String, Object> create(UUID userId, long tenantId, JsonNode body) {
        requireEffective(tenantId, userId);
        String kind = kind(body == null ? "" : body.path("kind").asText("fact"));
        String content = content(body == null ? "" : body.path("content").asText(""));
        int importance = importance(body == null || !body.has("importance") ? 3 : body.path("importance").asInt(3));
        return insert(tenantId, userId, kind, content, "", importance, "manual", "active", "", "");
    }

    @Transactional
    public Map<String, Object> update(UUID userId, long tenantId, UUID id, JsonNode body) {
        requireEffective(tenantId, userId);
        String content = content(body == null ? "" : body.path("content").asText(""));
        int importance = importance(body == null ? 3 : body.path("importance").asInt(3));
        int updated = jdbc.update(
                """
                UPDATE memory_items
                SET content = ?, importance = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ? AND status = 'active'
                """,
                content,
                importance,
                id,
                tenantId,
                userId);
        if (updated == 0) {
            throw ApiException.notFound("记忆不存在");
        }
        indexVector(tenantId, id, content);
        return requireItem(tenantId, userId, id);
    }

    @Transactional
    public Map<String, Object> confirm(UUID userId, long tenantId, UUID id) {
        requireEffective(tenantId, userId);
        int updated = jdbc.update(
                """
                UPDATE memory_items
                SET status = 'active', origin = 'explicit', updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ? AND status = 'pending'
                """,
                id,
                tenantId,
                userId);
        if (updated == 0) {
            throw ApiException.notFound("没有待确认的记忆");
        }
        Map<String, Object> item = requireItem(tenantId, userId, id);
        indexVector(tenantId, id, String.valueOf(item.get("content")));
        return item;
    }

    @Transactional
    public void reject(UUID userId, long tenantId, UUID id) {
        List<String> contents = jdbc.query(
                "SELECT content FROM memory_items WHERE id = ? AND tenant_id = ? AND user_id = ? AND status = 'pending'",
                (rs, row) -> rs.getString(1),
                id,
                tenantId,
                userId);
        if (contents.isEmpty()) {
            throw ApiException.notFound("没有待确认的记忆");
        }
        jdbc.update(
                """
                UPDATE memory_items
                SET status = 'archived', updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                id,
                tenantId,
                userId);
        rememberRejection(tenantId, userId, contents.get(0));
    }

    @Transactional
    public void delete(UUID userId, long tenantId, UUID id) {
        int updated = jdbc.update(
                "DELETE FROM memory_items WHERE id = ? AND tenant_id = ? AND user_id = ?", id, tenantId, userId);
        if (updated == 0) {
            throw ApiException.notFound("记忆不存在");
        }
    }

    @Transactional
    public int clear(UUID userId, long tenantId) {
        int removed = jdbc.update("DELETE FROM memory_items WHERE tenant_id = ? AND user_id = ?", tenantId, userId);
        jdbc.update("DELETE FROM memory_topics WHERE tenant_id = ? AND user_id = ?", tenantId, userId);
        jdbc.update("DELETE FROM memory_documents WHERE tenant_id = ? AND user_id = ?", tenantId, userId);
        return removed;
    }

    public Map<String, Object> export(UUID userId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT id, kind, content, topic, importance, origin, status, source_session_id, source_message_id,
                       valid_from, invalid_at, superseded_by, last_used_at, use_count, created_at, updated_at
                FROM memory_items
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY created_at ASC
                """,
                (rs, row) -> item(rs),
                tenantId,
                userId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", rows);
        body.put("total", rows.size());
        return body;
    }

    @Transactional
    public Map<String, Object> consolidate(UUID userId, long tenantId) {
        requireEffective(tenantId, userId);
        int expired = jdbc.update(
                """
                UPDATE memory_items
                SET status = 'archived', updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND user_id = ? AND status = 'active' AND invalid_at IS NOT NULL AND invalid_at < CURRENT_TIMESTAMP
                """,
                tenantId,
                userId);
        List<Row> active = jdbc.query(
                "SELECT id, content FROM memory_items WHERE tenant_id = ? AND user_id = ? AND status = 'active' ORDER BY length(content) DESC",
                (rs, row) -> new Row(rs.getObject("id", UUID.class), rs.getString("content")),
                tenantId,
                userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("expired", expired);
        result.put("demoted", 0);
        result.put("reviewed", active.size());
        if (active.size() < 2) {
            result.put("merged", 0);
            result.put("candidates", 0);
            result.put("skipped", "too_few_items");
            return result;
        }
        int merged = 0;
        int candidates = 0;
        for (int i = 0; i < active.size(); i++) {
            for (int j = i + 1; j < active.size(); j++) {
                String longer = active.get(i).content();
                String shorter = active.get(j).content();
                if (longer == null || shorter == null || shorter.isBlank()) {
                    continue;
                }
                if (longer.contains(shorter) && longer.length() > shorter.length()) {
                    candidates++;
                    int updated = jdbc.update(
                            """
                            UPDATE memory_items
                            SET status = 'superseded', superseded_by = ?, updated_at = CURRENT_TIMESTAMP
                            WHERE id = ? AND status = 'active'
                            """,
                            active.get(i).id(),
                            active.get(j).id());
                    if (updated > 0) {
                        merged++;
                    }
                }
            }
        }
        result.put("merged", merged);
        result.put("candidates", candidates);
        if (merged == 0) {
            result.put("skipped", "no_candidates");
        }
        return result;
    }

    public Map<String, Object> listTopics(UUID userId, long tenantId, int limit, int offset) {
        int threshold = config(tenantId).interestThreshold();
        int size = Math.min(Math.max(limit, 1), 100);
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT id, topic, aliases::text AS aliases, hits, last_seen_at
                FROM memory_topics
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY hits DESC, last_seen_at DESC
                LIMIT ? OFFSET ?
                """,
                (rs, row) -> topic(rs, threshold),
                tenantId,
                userId,
                size,
                Math.max(offset, 0));
        Integer total = jdbc.queryForObject(
                "SELECT count(*) FROM memory_topics WHERE tenant_id = ? AND user_id = ?", Integer.class, tenantId, userId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", rows);
        body.put("total", total == null ? 0 : total);
        return body;
    }

    @Transactional
    public Map<String, Object> promoteTopic(UUID userId, long tenantId, UUID id) {
        requireEffective(tenantId, userId);
        List<String> topics = jdbc.query(
                "SELECT topic FROM memory_topics WHERE id = ? AND tenant_id = ? AND user_id = ?",
                (rs, row) -> rs.getString(1),
                id,
                tenantId,
                userId);
        if (topics.isEmpty()) {
            throw ApiException.notFound("话题不存在");
        }
        Map<String, Object> created = insert(tenantId, userId, "interest", topics.get(0), topics.get(0), 3, "explicit", "active", "", "");
        jdbc.update("DELETE FROM memory_topics WHERE id = ? AND tenant_id = ? AND user_id = ?", id, tenantId, userId);
        return created;
    }

    @Transactional
    public void deleteTopic(UUID userId, long tenantId, UUID id) {
        List<String> topics = jdbc.query(
                "SELECT topic FROM memory_topics WHERE id = ? AND tenant_id = ? AND user_id = ?",
                (rs, row) -> rs.getString(1),
                id,
                tenantId,
                userId);
        if (topics.isEmpty()) {
            throw ApiException.notFound("话题不存在");
        }
        jdbc.update("DELETE FROM memory_topics WHERE id = ?", id);
        rememberRejection(tenantId, userId, topics.get(0));
    }

    public Map<String, Object> listDocuments(UUID userId, long tenantId, int limit, int offset) {
        int size = Math.min(Math.max(limit, 1), 100);
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT id, knowledge_id, knowledge_base_id, title, hits, last_used_at
                FROM memory_documents
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY hits DESC, last_used_at DESC
                LIMIT ? OFFSET ?
                """,
                (rs, row) -> document(rs),
                tenantId,
                userId,
                size,
                Math.max(offset, 0));
        Integer total = jdbc.queryForObject(
                "SELECT count(*) FROM memory_documents WHERE tenant_id = ? AND user_id = ?",
                Integer.class,
                tenantId,
                userId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", rows);
        body.put("total", total == null ? 0 : total);
        return body;
    }

    @Transactional
    public void deleteDocument(UUID userId, long tenantId, UUID id) {
        int updated = jdbc.update(
                "DELETE FROM memory_documents WHERE id = ? AND tenant_id = ? AND user_id = ?", id, tenantId, userId);
        if (updated == 0) {
            throw ApiException.notFound("文档记录不存在");
        }
    }

    public void capture(long tenantId, UUID userId, String query) {
        if (!effective(tenantId, userId) || query == null || query.isBlank()) {
            return;
        }
        String text = query.strip();
        String explicit = explicit(text);
        try {
            if (explicit != null) {
                if (!rejected(tenantId, userId, explicit)) {
                    insert(tenantId, userId, "fact", explicit, "", 3, "explicit", "active", "", "");
                    touchTopic(tenantId, userId, explicit);
                }
                return;
            }
            if (!"auto".equals(config(tenantId).writeMode())) {
                return;
            }
            if (text.length() <= 80 && (text.startsWith("我喜欢") || text.startsWith("我偏好") || text.startsWith("我是") || text.startsWith("我叫"))) {
                if (!rejected(tenantId, userId, text)) {
                    insert(tenantId, userId, "profile", text, "", 3, "extracted", "pending", "", "");
                }
            }
        } catch (ApiException ignored) {
            // 记不下来不影响这次回答。
        }
    }

    public void scheduleDistill(long tenantId, UUID userId, String query, String answer) {
        if (userId == null || query == null || query.isBlank() || answer == null || answer.isBlank()) {
            return;
        }
        if (!effective(tenantId, userId)) {
            return;
        }
        Config config = config(tenantId);
        if (!"auto".equals(config.writeMode())) {
            return;
        }
        String modelId = config.extractModelId() == null ? "" : config.extractModelId().strip();
        if (modelId.isBlank()) {
            return;
        }
        int delay = Math.max(5, config.extractDelaySeconds());
        String queue = queueKey(tenantId, userId);
        redis.opsForList().rightPush(queue, query.strip() + "\n---\n" + clip(answer.strip(), 800));
        redis.expire(queue, Duration.ofHours(6));
        String lock = lockKey(tenantId, userId);
        int interval = Math.max(30, config.extractMinIntervalSeconds());
        Boolean first = redis.opsForValue().setIfAbsent(lock, "1", Duration.ofSeconds(interval));
        if (Boolean.TRUE.equals(first)) {
            distillExecutor.schedule(() -> distill(tenantId, userId, modelId, config), delay, TimeUnit.SECONDS);
            return;
        }
        Long ttl = redis.getExpire(lock, TimeUnit.SECONDS);
        long wait = (ttl == null || ttl < 1 ? interval : ttl) + delay;
        Boolean follow = redis.opsForValue().setIfAbsent(lock + ":follow", "1", Duration.ofSeconds(wait));
        if (Boolean.TRUE.equals(follow)) {
            distillExecutor.schedule(() -> {
                redis.delete(lock);
                redis.delete(lock + ":follow");
                Long waiting = redis.opsForList().size(queue);
                if (waiting == null || waiting == 0) {
                    return;
                }
                if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lock, "1", Duration.ofSeconds(interval)))) {
                    distill(tenantId, userId, modelId, config(tenantId));
                }
            }, wait, TimeUnit.SECONDS);
        }
    }

    private void distill(long tenantId, UUID userId, String modelId, Config config) {
        try {
            if (!effective(tenantId, userId) || !"auto".equals(config(tenantId).writeMode())) {
                return;
            }
            List<String> turns = new ArrayList<>();
            String queue = queueKey(tenantId, userId);
            while (turns.size() < 6) {
                String turn = redis.opsForList().leftPop(queue);
                if (turn == null || turn.isBlank()) {
                    break;
                }
                turns.add(turn);
            }
            if (turns.isEmpty()) {
                return;
            }
            List<String> existing = jdbc.query(
                    """
                    SELECT content FROM memory_items
                    WHERE tenant_id = ? AND user_id = ? AND status IN ('active', 'pending')
                    ORDER BY updated_at DESC
                    LIMIT 30
                    """,
                    (rs, row) -> rs.getString("content"),
                    tenantId,
                    userId);
            String system = """
                    你从一次对话里提炼值得长期记住的用户信息。只输出 JSON 数组，不要解释。
                    每项格式 {"kind":"profile|preference|fact|task|interest","content":"一句中文，不超过80字"}。
                    只保留稳定的身份、偏好、事实、待办或兴趣。不要记录这次提问本身，不要记录助手的回答，没有就输出 []。
                    """;
            if (config.extractInstructions() != null && !config.extractInstructions().isBlank()) {
                system = system + "\n补充要求：" + clip(config.extractInstructions(), 500);
            }
            StringBuilder prompt = new StringBuilder();
            if (!existing.isEmpty()) {
                prompt.append("已有记忆，不要重复：\n");
                for (String item : existing) {
                    prompt.append("- ").append(item).append('\n');
                }
            }
            prompt.append("最近对话：\n");
            for (String turn : turns) {
                prompt.append(turn).append("\n");
            }
            String content = complete(tenantId, modelId, system, prompt.toString());
            for (JsonNode item : parseItems(content)) {
                String kind = item.path("kind").asText("").strip().toLowerCase(Locale.ROOT);
                String text = clip(item.path("content").asText("").strip(), 120);
                if (!KINDS.contains(kind) || text.length() < 4 || rejected(tenantId, userId, text) || duplicates(existing, text)) {
                    continue;
                }
                insert(tenantId, userId, kind, text, "", 3, "extracted", "pending", "", "");
                existing.add(text);
            }
        } catch (RuntimeException ex) {
            log.warn("memory distill skipped tenant={} user={}", tenantId, userId, ex);
        }
    }

    private static String queueKey(long tenantId, UUID userId) {
        return "funkb:memory-extract-queue:" + tenantId + ":" + userId;
    }

    private static String lockKey(long tenantId, UUID userId) {
        return "funkb:memory-extract:" + tenantId + ":" + userId;
    }

    private boolean duplicates(List<String> existing, String text) {
        String right = text.toLowerCase(Locale.ROOT);
        for (String item : existing) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String left = item.strip().toLowerCase(Locale.ROOT);
            if (left.equals(right) || left.contains(right) || right.contains(left)) {
                return true;
            }
        }
        return false;
    }

    private List<JsonNode> parseItems(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        int start = content.indexOf('[');
        int end = content.lastIndexOf(']');
        if (start < 0 || end <= start) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(content.substring(start, end + 1));
            if (!node.isArray()) {
                return List.of();
            }
            List<JsonNode> items = new ArrayList<>();
            node.forEach(items::add);
            return items;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String complete(long tenantId, String modelId, String system, String prompt) {
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("tenant_id", tenantId);
            body.put("model_id", modelId);
            body.put("system", system);
            body.put("prompt", prompt);
            body.put("max_tokens", 500);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/chat/complete"))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                return "";
            }
            return objectMapper.readTree(response.body()).path("content").asText("");
        } catch (Exception ex) {
            log.warn("memory distill model call failed", ex);
            return "";
        }
    }

    public String prompt(long tenantId, UUID userId, String query) {
        if (!effective(tenantId, userId)) {
            return "";
        }
        Config config = config(tenantId);
        boolean vectorRecall = config.vectorRecall()
                && config.embeddingModelId() != null
                && !config.embeddingModelId().isBlank();
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT id, kind, content, embedding_model_id, embedding::text AS embedding
                FROM memory_items
                WHERE tenant_id = ? AND user_id = ? AND status = 'active'
                ORDER BY CASE kind WHEN 'profile' THEN 0 WHEN 'preference' THEN 1 ELSE 2 END, importance DESC, updated_at DESC
                LIMIT 20
                """,
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", rs.getObject("id", UUID.class));
                    item.put("kind", rs.getString("kind"));
                    item.put("content", rs.getString("content"));
                    item.put("embedding_model_id", rs.getString("embedding_model_id"));
                    item.put("embedding", rs.getString("embedding"));
                    return item;
                },
                tenantId,
                userId);
        double[] queryVector = vectorRecall ? semanticVectors(tenantId, config.embeddingModelId(), rows, query) : null;
        StringBuilder block = new StringBuilder();
        List<UUID> used = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String kind = String.valueOf(row.get("kind"));
            String content = String.valueOf(row.get("content"));
            boolean lexical = "profile".equals(kind) || "preference".equals(kind) || overlaps(query, content);
            boolean semantic = !lexical && queryVector != null && cosine(queryVector, (double[]) row.get("vector")) >= VECTOR_MATCH;
            if (!lexical && !semantic) {
                continue;
            }
            block.append("- ").append(kindLabel(kind)).append("：").append(content).append('\n');
            used.add((UUID) row.get("id"));
            if (block.length() > 1200) {
                break;
            }
        }
        if (!used.isEmpty()) {
            String placeholders = String.join(", ", used.stream().map(id -> "?").toList());
            jdbc.update(
                    "UPDATE memory_items SET use_count = use_count + 1, last_used_at = CURRENT_TIMESTAMP WHERE id IN ("
                            + placeholders
                            + ")",
                    used.toArray());
        }
        return block.toString().strip();
    }

    private void indexVector(long tenantId, UUID id, String content) {
        Config config = config(tenantId);
        if (!config.vectorRecall()
                || config.embeddingModelId() == null
                || config.embeddingModelId().isBlank()
                || content == null
                || content.isBlank()) {
            jdbc.update("UPDATE memory_items SET embedding_model_id = '', embedding = NULL WHERE id = ?", id);
            return;
        }
        try {
            List<double[]> vectors = embed(tenantId, config.embeddingModelId(), List.of(content));
            if (vectors.isEmpty()) {
                return;
            }
            jdbc.update(
                    "UPDATE memory_items SET embedding_model_id = ?, embedding = ?::jsonb WHERE id = ?",
                    config.embeddingModelId(),
                    objectMapper.writeValueAsString(vectors.get(0)),
                    id);
        } catch (Exception ignored) {
            // 向量写不进去时，这条记忆仍按字面匹配。
        }
    }

    private double[] semanticVectors(long tenantId, String modelId, List<Map<String, Object>> rows, String query) {
        try {
            List<String> texts = new ArrayList<>();
            List<Map<String, Object>> missing = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                double[] stored = modelId.equals(String.valueOf(row.get("embedding_model_id")))
                        ? parseVector(row.get("embedding") == null ? null : String.valueOf(row.get("embedding")))
                        : null;
                if (stored == null) {
                    missing.add(row);
                    texts.add(String.valueOf(row.get("content")));
                } else {
                    row.put("vector", stored);
                }
            }
            texts.add(query == null ? "" : query);
            List<double[]> vectors = embed(tenantId, modelId, texts);
            if (vectors.size() != texts.size()) {
                return null;
            }
            for (int i = 0; i < missing.size(); i++) {
                Map<String, Object> row = missing.get(i);
                row.put("vector", vectors.get(i));
                jdbc.update(
                        "UPDATE memory_items SET embedding_model_id = ?, embedding = ?::jsonb WHERE id = ?",
                        modelId,
                        objectMapper.writeValueAsString(vectors.get(i)),
                        row.get("id"));
            }
            return vectors.get(vectors.size() - 1);
        } catch (Exception ex) {
            return null;
        }
    }

    private List<double[]> embed(long tenantId, String modelId, List<String> texts) throws Exception {
        if (texts.isEmpty()) {
            return List.of();
        }
        ObjectNode body = objectMapper.createObjectNode();
        body.put("tenant_id", tenantId);
        body.put("model_id", modelId);
        body.set("texts", objectMapper.valueToTree(texts));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(aiBaseUrl + "/internal/v1/embed"))
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return List.of();
        }
        JsonNode vectors = objectMapper.readTree(response.body()).path("vectors");
        if (!vectors.isArray() || vectors.size() != texts.size()) {
            return List.of();
        }
        List<double[]> parsed = new ArrayList<>();
        for (JsonNode vector : vectors) {
            parsed.add(values(vector));
        }
        return parsed;
    }

    private double[] parseVector(String raw) {
        if (raw == null || raw.isBlank() || "null".equals(raw)) {
            return null;
        }
        try {
            return values(objectMapper.readTree(raw));
        } catch (Exception ex) {
            return null;
        }
    }

    private static double[] values(JsonNode vector) {
        if (vector == null || !vector.isArray() || vector.isEmpty()) {
            return null;
        }
        double[] values = new double[vector.size()];
        for (int i = 0; i < vector.size(); i++) {
            values[i] = vector.get(i).asDouble();
        }
        return values;
    }

    private static double cosine(double[] left, double[] right) {
        if (left == null || right == null || left.length == 0 || left.length != right.length) {
            return 0;
        }
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        if (leftNorm == 0 || rightNorm == 0) {
            return 0;
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }

    public void noteDocument(long tenantId, UUID userId, UUID knowledgeId, UUID knowledgeBaseId, String title) {
        if (!effective(tenantId, userId) || knowledgeId == null || knowledgeBaseId == null) {
            return;
        }
        jdbc.update(
                """
                INSERT INTO memory_documents (id, tenant_id, user_id, knowledge_id, knowledge_base_id, title)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, user_id, knowledge_id) DO UPDATE
                SET hits = memory_documents.hits + 1, last_used_at = CURRENT_TIMESTAMP, title = EXCLUDED.title
                """,
                UUID.randomUUID(),
                tenantId,
                userId,
                knowledgeId,
                knowledgeBaseId,
                title == null ? "" : title);
    }

    public void rememberReferences(long tenantId, UUID userId, JsonNode references) {
        if (!effective(tenantId, userId) || references == null || !references.isArray()) {
            return;
        }
        List<String> seen = new ArrayList<>();
        for (JsonNode ref : references) {
            UUID knowledgeId = uuid(ref.path("knowledge_id").asText(""));
            UUID knowledgeBaseId = uuid(ref.path("knowledge_base_id").asText(""));
            if (knowledgeId == null || knowledgeBaseId == null) {
                continue;
            }
            String key = knowledgeId.toString();
            if (seen.contains(key)) {
                continue;
            }
            seen.add(key);
            String title = ref.path("knowledge_title").asText("");
            if (title.isBlank()) {
                title = ref.path("knowledge_filename").asText("");
            }
            try {
                noteDocument(tenantId, userId, knowledgeId, knowledgeBaseId, title);
            } catch (RuntimeException ignored) {
                // 记不下来不影响这次回答。
            }
        }
    }

    public List<Map<String, String>> preferredDocuments(long tenantId, UUID userId) {
        if (!effective(tenantId, userId) || !config(tenantId).retrievalConditioning()) {
            return List.of();
        }
        return jdbc.query(
                """
                SELECT knowledge_id, title
                FROM memory_documents
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY hits DESC, last_used_at DESC
                LIMIT 5
                """,
                (rs, row) -> {
                    Map<String, String> item = new LinkedHashMap<>();
                    item.put("knowledge_id", rs.getObject("knowledge_id", UUID.class).toString());
                    item.put("title", rs.getString("title") == null ? "" : rs.getString("title"));
                    return item;
                },
                tenantId,
                userId);
    }

    private Map<String, Object> insert(
            long tenantId,
            UUID userId,
            String kind,
            String content,
            String topic,
            int importance,
            String origin,
            String status,
            String sessionId,
            String messageId) {
        if (rejected(tenantId, userId, content)) {
            throw ApiException.badRequest("这条内容之前被拒绝过");
        }
        int limit = config(tenantId).maxItems();
        int existing = count(tenantId, userId, null);
        if (existing >= limit) {
            throw ApiException.badRequest("记忆条数已达上限");
        }
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO memory_items (
                    id, tenant_id, user_id, kind, content, topic, importance, origin, status, source_session_id, source_message_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id,
                tenantId,
                userId,
                kind,
                content,
                topic == null ? "" : topic,
                importance,
                origin,
                status,
                sessionId,
                messageId);
        indexVector(tenantId, id, content);
        return requireItem(tenantId, userId, id);
    }

    private void touchTopic(long tenantId, UUID userId, String content) {
        String topic = content.length() > 24 ? content.substring(0, 24) : content;
        if (rejected(tenantId, userId, topic)) {
            return;
        }
        jdbc.update(
                """
                INSERT INTO memory_topics (id, tenant_id, user_id, topic)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant_id, user_id, topic) DO UPDATE
                SET hits = memory_topics.hits + 1, last_seen_at = CURRENT_TIMESTAMP
                """,
                UUID.randomUUID(),
                tenantId,
                userId,
                topic);
    }

    private boolean effective(long tenantId, UUID userId) {
        Config config = config(tenantId);
        return config.enabled() && userEnabled(tenantId, userId);
    }

    private void requireEffective(long tenantId, UUID userId) {
        if (!effective(tenantId, userId)) {
            throw ApiException.badRequest("请先打开空间和个人的长期记忆");
        }
    }

    private Config config(long tenantId) {
        List<Config> rows = jdbc.query(
                """
                SELECT enabled, write_mode, extract_model_id, max_items, extract_delay_seconds, extract_min_interval_seconds,
                       extract_instructions, interest_threshold, retrieval_conditioning, embedding_model_id, vector_recall
                FROM memory_configs
                WHERE tenant_id = ?
                """,
                (rs, row) -> new Config(
                        rs.getBoolean("enabled"),
                        rs.getString("write_mode"),
                        rs.getString("extract_model_id"),
                        rs.getInt("max_items"),
                        rs.getInt("extract_delay_seconds"),
                        rs.getInt("extract_min_interval_seconds"),
                        rs.getString("extract_instructions"),
                        rs.getInt("interest_threshold"),
                        rs.getBoolean("retrieval_conditioning"),
                        rs.getString("embedding_model_id"),
                        rs.getBoolean("vector_recall")),
                tenantId);
        if (rows.isEmpty()) {
            return Config.defaults();
        }
        return rows.get(0);
    }

    private boolean userEnabled(long tenantId, UUID userId) {
        List<Boolean> rows = jdbc.query(
                "SELECT enabled FROM memory_user_settings WHERE tenant_id = ? AND user_id = ?",
                (rs, row) -> rs.getBoolean(1),
                tenantId,
                userId);
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
    }

    private int count(long tenantId, UUID userId, String status) {
        Integer count = jdbc.queryForObject(
                """
                SELECT count(*) FROM memory_items
                WHERE tenant_id = ? AND user_id = ? AND (?::text IS NULL OR status = ?)
                """,
                Integer.class,
                tenantId,
                userId,
                status,
                status);
        return count == null ? 0 : count;
    }

    private Map<String, Object> requireItem(long tenantId, UUID userId, UUID id) {
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT id, kind, content, topic, importance, origin, status, source_session_id, source_message_id,
                       valid_from, invalid_at, superseded_by, last_used_at, use_count, created_at, updated_at
                FROM memory_items
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                (rs, row) -> item(rs),
                id,
                tenantId,
                userId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("记忆不存在");
        }
        return rows.get(0);
    }

    private void rememberRejection(long tenantId, UUID userId, String content) {
        jdbc.update(
                """
                INSERT INTO memory_rejections (tenant_id, user_id, content_hash)
                VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING
                """,
                tenantId,
                userId,
                hash(content));
    }

    private boolean rejected(long tenantId, UUID userId, String content) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM memory_rejections WHERE tenant_id = ? AND user_id = ? AND content_hash = ?",
                Integer.class,
                tenantId,
                userId,
                hash(content));
        return count != null && count > 0;
    }

    private void requireAdmin(UUID userId, long tenantId) {
        List<String> roles = jdbc.query(
                "SELECT role FROM tenant_members WHERE user_id = ? AND tenant_id = ? AND status = 'active'",
                (rs, row) -> rs.getString(1),
                userId,
                tenantId);
        String role = roles.isEmpty() ? "" : roles.get(0);
        if (!"owner".equals(role) && !"admin".equals(role)) {
            throw new ApiException(1002, HttpStatus.FORBIDDEN, "需要空间管理员权限");
        }
    }

    private static Map<String, Object> item(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getObject("id", UUID.class).toString());
        item.put("kind", rs.getString("kind"));
        item.put("content", rs.getString("content"));
        item.put("topic", rs.getString("topic") == null ? "" : rs.getString("topic"));
        item.put("importance", rs.getInt("importance"));
        item.put("origin", rs.getString("origin"));
        item.put("status", rs.getString("status"));
        item.put("source_session_id", rs.getString("source_session_id"));
        item.put("source_message_id", rs.getString("source_message_id"));
        item.put("valid_from", rs.getObject("valid_from", OffsetDateTime.class));
        item.put("invalid_at", rs.getObject("invalid_at", OffsetDateTime.class));
        UUID superseded = rs.getObject("superseded_by", UUID.class);
        item.put("superseded_by", superseded == null ? "" : superseded.toString());
        item.put("last_used_at", rs.getObject("last_used_at", OffsetDateTime.class));
        item.put("use_count", rs.getInt("use_count"));
        item.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
        item.put("updated_at", rs.getObject("updated_at", OffsetDateTime.class));
        return item;
    }

    private static Map<String, Object> topic(java.sql.ResultSet rs, int threshold) throws java.sql.SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getObject("id", UUID.class).toString());
        item.put("topic", rs.getString("topic"));
        item.put("aliases", List.of());
        item.put("hits", rs.getInt("hits"));
        item.put("threshold", threshold);
        item.put("last_seen_at", rs.getObject("last_seen_at", OffsetDateTime.class));
        return item;
    }

    private static Map<String, Object> document(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getObject("id", UUID.class).toString());
        item.put("knowledge_id", rs.getObject("knowledge_id", UUID.class).toString());
        item.put("knowledge_base_id", rs.getObject("knowledge_base_id", UUID.class).toString());
        item.put("title", rs.getString("title"));
        item.put("hits", rs.getInt("hits"));
        item.put("last_used_at", rs.getObject("last_used_at", OffsetDateTime.class));
        return item;
    }

    private static String explicit(String text) {
        for (String prefix : List.of("请记住：", "请记住:", "请记住", "记住：", "记住:")) {
            if (text.startsWith(prefix)) {
                String value = text.substring(prefix.length()).strip();
                if (!value.isBlank() && value.length() <= 300) {
                    return value;
                }
            }
        }
        return null;
    }

    private static boolean overlaps(String query, String content) {
        if (query == null || content == null || query.isBlank() || content.isBlank()) {
            return false;
        }
        String left = query.toLowerCase(Locale.ROOT);
        String right = content.toLowerCase(Locale.ROOT);
        if (left.contains(right) || right.contains(left)) {
            return true;
        }
        int window = 2;
        if (right.length() < window) {
            return false;
        }
        for (int i = 0; i + window <= right.length(); i++) {
            if (left.contains(right.substring(i, i + window))) {
                return true;
            }
        }
        return false;
    }

    private static String kindLabel(String kind) {
        return switch (kind) {
            case "profile" -> "资料";
            case "preference" -> "偏好";
            case "task" -> "待办";
            case "interest" -> "兴趣";
            default -> "事实";
        };
    }

    private static String kind(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!value.equals("profile") && !value.equals("preference") && !value.equals("fact") && !value.equals("task") && !value.equals("interest")) {
            throw ApiException.badRequest("记忆类型无效");
        }
        return value;
    }

    private static String status(String raw) {
        String value = raw == null || raw.isBlank() ? "active" : raw.trim();
        if (!value.equals("active") && !value.equals("pending") && !value.equals("superseded") && !value.equals("archived")) {
            throw ApiException.badRequest("记忆状态无效");
        }
        return value;
    }

    private static String writeMode(String raw) {
        return "auto".equals(raw) ? "auto" : "explicit_only";
    }

    private static String content(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isBlank()) {
            throw ApiException.badRequest("记忆内容不能为空");
        }
        if (value.length() > 300) {
            throw ApiException.badRequest("记忆内容过长");
        }
        return value;
    }

    private static int importance(int raw) {
        return Math.min(Math.max(raw, 1), 10);
    }

    private static int clamp(int value, int min, int max, int fallback) {
        if (value < min || value > max) {
            return Math.min(Math.max(fallback, min), max);
        }
        return value;
    }

    private static String clip(String raw, int max) {
        String value = raw == null ? "" : raw.trim();
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static UUID uuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String hash(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.strip().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            return content;
        }
    }

    private record Row(UUID id, String content) {
    }

    private record Config(
            boolean enabled,
            String writeMode,
            String extractModelId,
            int maxItems,
            int extractDelaySeconds,
            int extractMinIntervalSeconds,
            String extractInstructions,
            int interestThreshold,
            boolean retrievalConditioning,
            String embeddingModelId,
            boolean vectorRecall) {

        private static Config defaults() {
            return new Config(false, "explicit_only", "", 200, 90, 300, "", 3, true, "", true);
        }

        private Map<String, Object> view() {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("enabled", enabled);
            data.put("write_mode", writeMode);
            data.put("extract_model_id", extractModelId == null ? "" : extractModelId);
            data.put("max_items", maxItems);
            data.put("extract_delay_seconds", extractDelaySeconds);
            data.put("extract_min_interval_seconds", extractMinIntervalSeconds);
            data.put("extract_instructions", extractInstructions == null ? "" : extractInstructions);
            data.put("interest_threshold", interestThreshold);
            data.put("retrieval_conditioning", retrievalConditioning);
            data.put("embedding_model_id", embeddingModelId == null ? "" : embeddingModelId);
            data.put("vector_recall", vectorRecall);
            return data;
        }
    }
}
