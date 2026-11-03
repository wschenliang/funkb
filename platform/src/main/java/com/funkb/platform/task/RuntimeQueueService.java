package com.funkb.platform.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.audit.AuditService;
import com.funkb.platform.audit.AuditService.Entry;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.web.ApiException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class RuntimeQueueService {

    private static final List<QueueDef> QUEUES = List.of(
            new QueueDef("default", "core", 6),
            new QueueDef("low", "maintenance", 1));

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final AuditService audit;

    public RuntimeQueueService(StringRedisTemplate redis, ObjectMapper objectMapper, AuditService audit) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.audit = audit;
    }

    public Map<String, Object> snapshot() {
        boolean workerUp = Boolean.TRUE.equals(redis.hasKey("funkb:worker:heartbeat"));
        List<Map<String, Object>> queues = new ArrayList<>();
        Map<String, Pool> pools = new LinkedHashMap<>();
        for (QueueDef def : QUEUES) {
            long pending = length(pendingKey(def.name()));
            long retry = length(retryKey(def.name()));
            long active = hashSize(activeKey(def.name()));
            long archived = length(deadKey(def.name()));
            long completed = counter(completedKey(def.name()));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", def.name());
            row.put("pool", def.pool());
            row.put("weight", def.weight());
            row.put("size", pending);
            row.put("pending", pending);
            row.put("active", active);
            row.put("scheduled", 0);
            row.put("retry", retry);
            row.put("archived", archived);
            row.put("completed", completed);
            row.put("processed", completed);
            row.put("failed", archived);
            row.put("paused", false);
            row.put("latency_ms", counter(latencyKey(def.name())));
            row.put("memory_usage_bytes", 0);
            queues.add(row);
            pools.computeIfAbsent(def.pool(), name -> new Pool(name)).add(active);
        }
        List<Map<String, Object>> poolRows = new ArrayList<>();
        for (Pool pool : pools.values()) {
            int instances = workerUp ? 1 : 0;
            int capacity = instances;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", pool.name);
            row.put("concurrency", 1);
            row.put("queue_count", pool.queueCount);
            row.put("instances", instances);
            row.put("cluster_capacity", capacity);
            row.put("active", pool.active);
            row.put("utilization", capacity == 0 ? 0 : Math.min(1.0, pool.active / (double) capacity));
            poolRows.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("available", true);
        body.put("upstream_concurrency", 1);
        body.put("parse_concurrency", 1);
        body.put("wiki_concurrency", 0);
        body.put("pools", poolRows);
        body.put("queues", queues);
        body.put("model_limiter_available", false);
        body.put("models", List.of());
        body.put("timestamp", Instant.now().getEpochSecond());
        return body;
    }

    public Map<String, Object> tasks(String queue, String state, String cursor, int pageSize) {
        queue = requireQueue(queue);
        String kind = state == null ? "pending" : state;
        int size = Math.min(Math.max(pageSize, 1), 100);
        int offset = parseOffset(cursor);
        List<String> raw = rawTasks(queue, kind);
        List<Map<String, Object>> page = new ArrayList<>();
        int end = Math.min(offset + size, raw.size());
        for (int i = offset; i < end; i++) {
            page.add(taskView(queue, kind, raw.get(i)));
        }
        boolean more = end < raw.size();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("available", true);
        body.put("tasks", page);
        body.put("page_size", size);
        body.put("has_more", more);
        if (more) {
            body.put("next_cursor", String.valueOf(end));
        }
        return body;
    }

    public void act(CurrentUser actor, String queue, String taskId, String action, String path) {
        queue = requireQueue(queue);
        String id = requireId(taskId);
        switch (action) {
            case "delete" -> removeArchived(queue, id);
            case "run_now" -> requeueArchived(queue, id);
            case "cancel" -> cancelQueued(queue, id);
            default -> throw ApiException.badRequest("不支持这个操作");
        }
        audit.record(new Entry(
                0,
                actor.id(),
                "system_admin",
                auditAction(action),
                "system",
                "runtime",
                "queue_task",
                id,
                path,
                "POST",
                "success",
                Map.of("queue", queue, "name", queue, "task_id", id)));
    }

    public int purgeArchived(CurrentUser actor, String queue, String path) {
        queue = requireQueue(queue);
        int deleted = (int) length(deadKey(queue));
        redis.delete(deadKey(queue));
        audit.record(new Entry(
                0,
                actor.id(),
                "system_admin",
                "system.queue_archived_purged",
                "system",
                "runtime",
                "queue",
                queue,
                path,
                "DELETE",
                "success",
                Map.of("queue", queue, "name", queue, "deleted", deleted)));
        return deleted;
    }

    private void removeArchived(String queue, String taskId) {
        String raw = find(range(deadKey(queue)), taskId);
        if (raw == null) {
            throw ApiException.notFound("失败任务不存在");
        }
        redis.opsForList().remove(deadKey(queue), 1, raw);
    }

    private void requeueArchived(String queue, String taskId) {
        String raw = find(range(deadKey(queue)), taskId);
        if (raw == null) {
            throw ApiException.notFound("失败任务不存在");
        }
        try {
            JsonNode record = objectMapper.readTree(raw);
            ObjectNode task = record.path("task").isObject()
                    ? (ObjectNode) record.path("task").deepCopy()
                    : objectMapper.createObjectNode();
            if (!task.hasNonNull("task_id")) {
                task.put("task_id", taskId);
            }
            task.put("queue", queue);
            task.put("attempt", 1);
            if (!task.has("type")) {
                task.put("type", record.path("type").asText("document:process"));
            }
            redis.opsForList().rightPush(pendingKey(queue), objectMapper.writeValueAsString(task));
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.badRequest("失败任务无法重新执行");
        }
        redis.opsForList().remove(deadKey(queue), 1, raw);
    }

    private void cancelQueued(String queue, String taskId) {
        String pending = find(range(pendingKey(queue)), taskId);
        String retry = pending == null ? find(range(retryKey(queue)), taskId) : null;
        if (pending != null) {
            redis.opsForList().remove(pendingKey(queue), 1, pending);
            return;
        }
        if (retry != null) {
            redis.opsForList().remove(retryKey(queue), 1, retry);
            return;
        }
        throw ApiException.notFound("排队任务不存在");
    }

    private Map<String, Object> taskView(String queue, String state, String raw) {
        JsonNode node = read(raw);
        JsonNode payload = node.path("payload");
        if (payload.isMissingNode() && node.path("task").isObject()) {
            payload = node.path("task").path("payload");
        }
        String id = firstText(node, "id", "task_id");
        if (id.isBlank() && node.path("task").isObject()) {
            id = firstText(node.path("task"), "task_id", "id");
        }
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("id", id);
        task.put("queue", queue);
        task.put("type", firstText(node, "type").isBlank() ? firstText(node.path("task"), "type") : firstText(node, "type"));
        task.put("state", state);
        task.put("allowed_actions", actions(state));
        putText(task, "last_error", firstText(node, "last_error"));
        putText(task, "last_failed_at", firstText(node, "last_failed_at"));
        putText(task, "started_at", firstText(node, "started_at"));
        putText(task, "enqueued_at", firstText(node, "enqueued_at"));
        task.put("retried", node.path("retried").asInt(node.path("task").path("attempt").asInt(0)));
        task.put("max_retry", node.path("max_retry").asInt(node.path("task").path("max_retry").asInt(3)));
        putIfPresent(task, "tenant_id", node.path("tenant_id").isNumber() ? node.path("tenant_id").asLong() : node.path("task").path("tenant_id").asLong(0));
        putText(task, "knowledge_id", payload.path("knowledge_id").asText(node.path("knowledge_id").asText("")));
        putText(task, "knowledge_base_id", payload.path("knowledge_base_id").asText(node.path("knowledge_base_id").asText("")));
        putText(task, "task_id", id);
        return task;
    }

    private static List<String> actions(String state) {
        return switch (state) {
            case "archived" -> List.of("run_now", "delete");
            case "pending", "retry" -> List.of("cancel");
            default -> List.of();
        };
    }

    private String find(List<String> raws, String taskId) {
        for (String raw : raws) {
            JsonNode node = read(raw);
            String id = firstText(node, "id", "task_id");
            if (id.isBlank()) {
                id = firstText(node.path("task"), "task_id", "id");
            }
            if (taskId.equals(id)) {
                return raw;
            }
        }
        return null;
    }

    private JsonNode read(String raw) {
        try {
            return objectMapper.readTree(raw == null ? "{}" : raw);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private List<String> range(String key) {
        List<String> values = redis.opsForList().range(key, 0, -1);
        return values == null ? List.of() : values;
    }

    private List<String> rawTasks(String queue, String kind) {
        return switch (kind) {
            case "pending" -> range(pendingKey(queue));
            case "retry" -> range(retryKey(queue));
            case "active" -> hashValues(activeKey(queue));
            case "archived" -> range(deadKey(queue));
            case "scheduled", "completed" -> List.of();
            default -> throw ApiException.badRequest("不认识的任务状态");
        };
    }

    private List<String> hashValues(String key) {
        List<Object> values = redis.opsForHash().values(key);
        if (values == null) {
            return List.of();
        }
        List<String> raw = new ArrayList<>();
        for (Object value : values) {
            if (value != null) {
                raw.add(value.toString());
            }
        }
        return raw;
    }

    private long length(String key) {
        Long value = redis.opsForList().size(key);
        return value == null ? 0 : value;
    }

    private long hashSize(String key) {
        Long value = redis.opsForHash().size(key);
        return value == null ? 0 : value;
    }

    private long counter(String key) {
        String value = redis.opsForValue().get(key);
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static String pendingKey(String queue) {
        return "funkb:q:" + queue;
    }

    private static String retryKey(String queue) {
        return "funkb:q:" + queue + ":retry";
    }

    private static String activeKey(String queue) {
        return "funkb:q:" + queue + ":active";
    }

    private static String deadKey(String queue) {
        return "funkb:dlq:" + queue;
    }

    private static String completedKey(String queue) {
        return "funkb:q:" + queue + ":completed";
    }

    private static String latencyKey(String queue) {
        return "funkb:q:" + queue + ":latency_ms";
    }

    private static String requireQueue(String queue) {
        for (QueueDef def : QUEUES) {
            if (def.name().equals(queue)) {
                return queue;
            }
        }
        throw ApiException.notFound("队列不存在");
    }

    private static String requireId(String taskId) {
        if (taskId == null || !taskId.matches("[A-Za-z0-9-]{8,80}")) {
            throw ApiException.badRequest("任务标识无效");
        }
        return taskId;
    }

    private static int parseOffset(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(cursor));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static String auditAction(String action) {
        return switch (action) {
            case "delete" -> "system.queue_task_deleted";
            case "run_now" -> "system.queue_task_run_now";
            case "cancel" -> "system.queue_task_cancelled";
            default -> "system.queue_task_deleted";
        };
    }

    private static String firstText(JsonNode node, String... names) {
        if (node == null) {
            return "";
        }
        for (String name : names) {
            String value = node.path(name).asText("");
            if (!value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static void putText(Map<String, Object> task, String key, String value) {
        if (value != null && !value.isBlank()) {
            task.put(key, value);
        }
    }

    private static void putIfPresent(Map<String, Object> task, String key, long value) {
        if (value > 0) {
            task.put(key, value);
        }
    }

    private record QueueDef(String name, String pool, int weight) {
    }

    private static final class Pool {
        private final String name;
        private int queueCount;
        private long active;

        private Pool(String name) {
            this.name = name;
        }

        private void add(long active) {
            queueCount++;
            this.active += active;
        }
    }
}
