package com.funkb.platform.datasource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.datasource.RssFeed.Item;
import com.funkb.platform.knowledge.KnowledgeService;
import com.funkb.platform.security.SecretCipher;
import com.funkb.platform.knowledge.KnowledgeService.UploadResult;
import com.funkb.platform.web.ApiException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class DataSourceService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final KnowledgeService knowledge;
    private final SecretCipher secrets;

    public DataSourceService(JdbcTemplate jdbc, ObjectMapper objectMapper, KnowledgeService knowledge, SecretCipher secrets) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.knowledge = knowledge;
        this.secrets = secrets;
    }

    public List<Map<String, Object>> types() {
        Map<String, Object> rss = new LinkedHashMap<>();
        rss.put("type", "rss");
        rss.put("name", "RSS / Atom");
        rss.put("description", "从 RSS 或 Atom 订阅同步文章");
        rss.put("icon", "rss");
        rss.put("priority", 1);
        rss.put("auth_type", "none");
        rss.put("capabilities", List.of("list", "sync"));
        return List.of(rss);
    }

    public void validate(JsonNode body) {
        JsonNode request = body == null ? objectMapper.createObjectNode() : body;
        if (!"rss".equals(request.path("type").asText(""))) {
            throw ApiException.badRequest("目前只支持 RSS 订阅");
        }
        JsonNode credentials = request.path("credentials");
        RssFeed.read(credentials.path("feed_urls").asText(""), credentials.path("auth_headers").asText(""));
    }

    public List<Map<String, Object>> list(long tenantId, UUID knowledgeBaseId) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        return jdbc.query(
                """
                SELECT s.id, s.tenant_id, s.knowledge_base_id, s.name, s.type, s.config::text AS config,
                       s.sync_schedule, s.sync_mode, s.status, s.conflict_strategy, s.sync_deletions,
                       s.last_sync_at, s.error_message, s.created_at, s.updated_at,
                       l.id AS log_id, l.status AS log_status, l.started_at, l.finished_at,
                       l.items_total, l.items_created, l.items_updated, l.items_deleted, l.items_skipped, l.items_failed,
                       l.error_message AS log_error
                FROM data_sources s
                LEFT JOIN LATERAL (
                    SELECT * FROM data_source_sync_logs
                    WHERE data_source_id = s.id
                    ORDER BY started_at DESC
                    LIMIT 1
                ) l ON TRUE
                WHERE s.tenant_id = ? AND s.knowledge_base_id = ? AND s.deleted_at IS NULL
                ORDER BY s.created_at DESC
                """,
                (rs, row) -> view(rs),
                tenantId,
                knowledgeBaseId);
    }

    public Map<String, Object> create(long tenantId, JsonNode body) {
        JsonNode request = body == null ? objectMapper.createObjectNode() : body;
        requireRss(request);
        UUID knowledgeBaseId = uuid(request.path("knowledge_base_id").asText(""), "请选择知识库");
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        UUID id = UUID.randomUUID();
        String config = writeConfig(request);
        jdbc.update(
                """
                INSERT INTO data_sources (
                    id, tenant_id, knowledge_base_id, name, type, config, sync_schedule, sync_mode,
                    status, conflict_strategy, sync_deletions
                ) VALUES (?, ?, ?, ?, 'rss', ?::jsonb, ?, ?, ?, ?, ?)
                """,
                id,
                tenantId,
                knowledgeBaseId,
                name(request.path("name").asText("")),
                config,
                schedule(request.path("sync_schedule").asText("")),
                mode(request.path("sync_mode").asText("incremental")),
                status(request.path("status").asText("active")),
                conflict(request.path("conflict_strategy").asText("overwrite")),
                request.path("sync_deletions").asBoolean(false));
        return get(tenantId, id);
    }

    public Map<String, Object> get(long tenantId, UUID id) {
        List<Map<String, Object>> rows = listRows(tenantId, id);
        if (rows.isEmpty()) {
            throw ApiException.notFound("数据源不存在");
        }
        return rows.get(0);
    }

    public Map<String, Object> update(long tenantId, UUID id, JsonNode body) {
        Stored stored = require(tenantId, id);
        JsonNode request = body == null ? objectMapper.createObjectNode() : body;
        if (request.has("type") && !request.path("type").asText("").isBlank() && !"rss".equals(request.path("type").asText(""))) {
            throw ApiException.badRequest("目前只支持 RSS 订阅");
        }
        jdbc.update(
                """
                UPDATE data_sources
                SET name = ?, config = ?::jsonb, sync_schedule = ?, sync_mode = ?, status = ?,
                    conflict_strategy = ?, sync_deletions = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                request.has("name") ? name(request.path("name").asText("")) : stored.name(),
                request.has("config") ? writeConfig(request) : stored.config(),
                request.has("sync_schedule") ? schedule(request.path("sync_schedule").asText("")) : stored.schedule(),
                request.has("sync_mode") ? mode(request.path("sync_mode").asText("")) : stored.mode(),
                request.has("status") ? status(request.path("status").asText("")) : stored.status(),
                request.has("conflict_strategy") ? conflict(request.path("conflict_strategy").asText("")) : stored.conflict(),
                request.has("sync_deletions") ? request.path("sync_deletions").asBoolean(false) : stored.syncDeletions(),
                id,
                tenantId);
        return get(tenantId, id);
    }

    public void delete(long tenantId, UUID id) {
        require(tenantId, id);
        jdbc.update(
                "UPDATE data_sources SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ?",
                id,
                tenantId);
    }

    public void validateStored(long tenantId, UUID id) {
        Stored stored = require(tenantId, id);
        RssFeed.read(feedUrls(stored.config()), authHeaders(stored.config()));
    }

    public List<Map<String, Object>> resources(long tenantId, UUID id) {
        Stored stored = require(tenantId, id);
        List<Map<String, Object>> resources = new ArrayList<>();
        for (Item item : RssFeed.read(feedUrls(stored.config()), authHeaders(stored.config()))) {
            Map<String, Object> resource = new LinkedHashMap<>();
            resource.put("external_id", item.id());
            resource.put("name", item.title());
            resource.put("type", "article");
            resource.put("description", snippet(item.content()));
            resource.put("url", item.link());
            resource.put("has_children", false);
            resources.add(resource);
        }
        return resources;
    }

    public Map<String, Object> sync(long tenantId, UUID id) {
        Stored stored = require(tenantId, id);
        if ("paused".equals(stored.status())) {
            throw ApiException.badRequest("数据源已暂停");
        }
        runSync(tenantId, stored, false);
        return get(tenantId, id);
    }

    public void syncDue() {
        List<Due> due = jdbc.query(
                """
                SELECT id, tenant_id, sync_schedule, last_sync_at
                FROM data_sources
                WHERE deleted_at IS NULL AND status = 'active' AND type = 'rss'
                """,
                (rs, row) -> new Due(
                        rs.getObject("id", UUID.class),
                        rs.getLong("tenant_id"),
                        rs.getString("sync_schedule"),
                        rs.getObject("last_sync_at", OffsetDateTime.class)));
        for (Due source : due) {
            if (!overdue(source.lastSyncAt(), source.schedule())) {
                continue;
            }
            try {
                syncScheduled(source.tenantId(), source.id());
            } catch (RuntimeException ignored) {
                // 单次失败已写入同步日志，下一周期继续。
            }
        }
    }

    private void syncScheduled(long tenantId, UUID id) {
        Stored stored = require(tenantId, id);
        if (!"active".equals(stored.status())) {
            return;
        }
        runSync(tenantId, stored, true);
    }

    private void runSync(long tenantId, Stored stored, boolean scheduled) {
        UUID id = stored.id();
        UUID logId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO data_source_sync_logs (id, data_source_id, status) VALUES (?, ?, 'running')",
                logId,
                id);
        int created = 0;
        int skipped = 0;
        int failed = 0;
        String error = null;
        List<Item> items;
        try {
            items = RssFeed.read(feedUrls(stored.config()), authHeaders(stored.config()));
        } catch (RuntimeException ex) {
            finish(logId, id, "failed", 0, 0, 0, 0, 0, ex.getMessage(), scheduled);
            throw ex;
        }
        List<String> selected = selected(stored.config());
        int total = 0;
        for (Item item : items) {
            if (!selected.isEmpty() && !selected.contains(item.id())) {
                continue;
            }
            total++;
            try {
                if (exists(stored.knowledgeBaseId(), id, item.id())) {
                    skipped++;
                    continue;
                }
                String fileName = articleFileName(item);
                UploadResult uploaded = knowledge.createFromFile(tenantId, stored.knowledgeBaseId(), fileName, item.bytes());
                jdbc.update(
                        """
                        UPDATE knowledges
                        SET title = ?, file_name = ?, metadata = ?::jsonb, updated_at = CURRENT_TIMESTAMP
                        WHERE id = ?
                        """,
                        item.title(),
                        fileName,
                        metadata(id, item),
                        uploaded.knowledge().id());
                if (uploaded.duplicate()) {
                    skipped++;
                } else {
                    created++;
                }
            } catch (RuntimeException ex) {
                failed++;
                error = ex.getMessage();
            }
        }
        int deleted = deleteMissing(tenantId, stored, items);
        String status = failed > 0 ? (created > 0 || deleted > 0 ? "partial" : "failed") : "success";
        finish(logId, id, status, total, created, skipped, failed, deleted, error, scheduled);
    }

    private int deleteMissing(long tenantId, Stored stored, List<Item> items) {
        if (!stored.syncDeletions()) {
            return 0;
        }
        Set<String> live = new HashSet<>();
        for (Item item : items) {
            live.add(item.id());
        }
        List<UUID> existing = jdbc.query(
                """
                SELECT id, metadata->>'external_id' AS external_id
                FROM knowledges
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                  AND metadata->>'datasource_id' = ?
                """,
                (rs, row) -> live.contains(rs.getString("external_id")) ? null : rs.getObject("id", UUID.class),
                tenantId,
                stored.knowledgeBaseId(),
                stored.id().toString());
        int deleted = 0;
        for (UUID knowledgeId : existing) {
            if (knowledgeId == null) {
                continue;
            }
            knowledge.delete(tenantId, knowledgeId);
            deleted++;
        }
        return deleted;
    }

    public void pause(long tenantId, UUID id) {
        require(tenantId, id);
        jdbc.update(
                "UPDATE data_sources SET status = 'paused', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ?",
                id,
                tenantId);
    }

    public void resume(long tenantId, UUID id) {
        require(tenantId, id);
        jdbc.update(
                "UPDATE data_sources SET status = 'active', error_message = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ?",
                id,
                tenantId);
    }

    public List<Map<String, Object>> logs(long tenantId, UUID id, int limit, int offset) {
        require(tenantId, id);
        int size = Math.min(Math.max(limit, 1), 100);
        int start = Math.max(offset, 0);
        return jdbc.query(
                """
                SELECT id, data_source_id, status, started_at, finished_at, items_total, items_created,
                       items_updated, items_deleted, items_skipped, items_failed, error_message
                FROM data_source_sync_logs
                WHERE data_source_id = ?
                ORDER BY started_at DESC
                LIMIT ? OFFSET ?
                """,
                (rs, row) -> logView(rs),
                id,
                size,
                start);
    }

    private void finish(
            UUID logId,
            UUID sourceId,
            String status,
            int total,
            int created,
            int skipped,
            int failed,
            int deleted,
            String error,
            boolean scheduled) {
        jdbc.update(
                """
                UPDATE data_source_sync_logs
                SET status = ?, finished_at = CURRENT_TIMESTAMP, items_total = ?, items_created = ?,
                    items_deleted = ?, items_skipped = ?, items_failed = ?, error_message = ?
                WHERE id = ?
                """,
                status,
                total,
                created,
                deleted,
                skipped,
                failed,
                error,
                logId);
        boolean markError = "failed".equals(status) && !scheduled;
        jdbc.update(
                """
                UPDATE data_sources
                SET last_sync_at = CURRENT_TIMESTAMP,
                    status = CASE WHEN ? THEN 'error' ELSE status END,
                    error_message = ?,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """,
                markError,
                error,
                sourceId);
    }

    private static boolean overdue(OffsetDateTime lastSyncAt, String cron) {
        if (lastSyncAt == null) {
            return true;
        }
        return lastSyncAt.plus(interval(cron)).isBefore(OffsetDateTime.now());
    }

    private static Duration interval(String cron) {
        String[] parts = cron == null ? new String[0] : cron.trim().split("\\s+");
        try {
            if (parts.length >= 3 && parts[2].startsWith("*/")) {
                int hours = Integer.parseInt(parts[2].substring(2));
                if (hours > 0) {
                    return Duration.ofHours(hours);
                }
            }
            if (parts.length >= 2 && parts[1].startsWith("*/")) {
                int minutes = Integer.parseInt(parts[1].substring(2));
                if (minutes > 0) {
                    return Duration.ofMinutes(minutes);
                }
            }
        } catch (NumberFormatException ignored) {
            return Duration.ofHours(6);
        }
        return Duration.ofHours(6);
    }

    private record Due(UUID id, long tenantId, String schedule, OffsetDateTime lastSyncAt) {
    }

    private boolean exists(UUID knowledgeBaseId, UUID sourceId, String externalId) {
        Integer count = jdbc.queryForObject(
                """
                SELECT count(*) FROM knowledges
                WHERE knowledge_base_id = ? AND deleted_at IS NULL
                  AND metadata->>'datasource_id' = ? AND metadata->>'external_id' = ?
                """,
                Integer.class,
                knowledgeBaseId,
                sourceId.toString(),
                externalId);
        return count != null && count > 0;
    }

    private String metadata(UUID sourceId, Item item) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("datasource_id", sourceId.toString());
        node.put("external_id", item.id());
        node.put("url", item.link());
        return node.toString();
    }

    private List<Map<String, Object>> listRows(long tenantId, UUID id) {
        return jdbc.query(
                """
                SELECT s.id, s.tenant_id, s.knowledge_base_id, s.name, s.type, s.config::text AS config,
                       s.sync_schedule, s.sync_mode, s.status, s.conflict_strategy, s.sync_deletions,
                       s.last_sync_at, s.error_message, s.created_at, s.updated_at,
                       l.id AS log_id, l.status AS log_status, l.started_at, l.finished_at,
                       l.items_total, l.items_created, l.items_updated, l.items_deleted, l.items_skipped, l.items_failed,
                       l.error_message AS log_error
                FROM data_sources s
                LEFT JOIN LATERAL (
                    SELECT * FROM data_source_sync_logs
                    WHERE data_source_id = s.id
                    ORDER BY started_at DESC
                    LIMIT 1
                ) l ON TRUE
                WHERE s.id = ? AND s.tenant_id = ? AND s.deleted_at IS NULL
                """,
                (rs, row) -> view(rs),
                id,
                tenantId);
    }

    private Map<String, Object> view(java.sql.ResultSet rs) throws java.sql.SQLException {
        String config = rs.getString("config");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getObject("id", UUID.class).toString());
        item.put("tenant_id", rs.getLong("tenant_id"));
        item.put("knowledge_base_id", rs.getObject("knowledge_base_id", UUID.class).toString());
        item.put("name", rs.getString("name"));
        item.put("type", rs.getString("type"));
        item.put("config", publicConfig(config));
        item.put("sync_schedule", rs.getString("sync_schedule"));
        item.put("sync_mode", rs.getString("sync_mode"));
        item.put("status", rs.getString("status"));
        item.put("conflict_strategy", rs.getString("conflict_strategy"));
        item.put("sync_deletions", rs.getBoolean("sync_deletions"));
        OffsetDateTime lastSync = rs.getObject("last_sync_at", OffsetDateTime.class);
        if (lastSync != null) {
            item.put("last_sync_at", lastSync);
        }
        item.put("error_message", rs.getString("error_message") == null ? "" : rs.getString("error_message"));
        item.put("credentials", Map.of("credentials", Map.of("configured", !authHeaders(config).isBlank())));
        item.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
        item.put("updated_at", rs.getObject("updated_at", OffsetDateTime.class));
        UUID logId = rs.getObject("log_id", UUID.class);
        if (logId != null) {
            Map<String, Object> log = new LinkedHashMap<>();
            log.put("id", logId.toString());
            log.put("data_source_id", item.get("id"));
            log.put("status", rs.getString("log_status"));
            log.put("started_at", rs.getObject("started_at", OffsetDateTime.class));
            OffsetDateTime finished = rs.getObject("finished_at", OffsetDateTime.class);
            if (finished != null) {
                log.put("finished_at", finished);
            }
            log.put("items_total", rs.getInt("items_total"));
            log.put("items_created", rs.getInt("items_created"));
            log.put("items_updated", rs.getInt("items_updated"));
            log.put("items_deleted", rs.getInt("items_deleted"));
            log.put("items_skipped", rs.getInt("items_skipped"));
            log.put("items_failed", rs.getInt("items_failed"));
            log.put("error_message", rs.getString("log_error") == null ? "" : rs.getString("log_error"));
            item.put("latest_sync_log", log);
        }
        return item;
    }

    private static Map<String, Object> logView(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> log = new LinkedHashMap<>();
        log.put("id", rs.getObject("id", UUID.class).toString());
        log.put("data_source_id", rs.getObject("data_source_id", UUID.class).toString());
        log.put("status", rs.getString("status"));
        log.put("started_at", rs.getObject("started_at", OffsetDateTime.class));
        OffsetDateTime finished = rs.getObject("finished_at", OffsetDateTime.class);
        if (finished != null) {
            log.put("finished_at", finished);
        }
        log.put("items_total", rs.getInt("items_total"));
        log.put("items_created", rs.getInt("items_created"));
        log.put("items_updated", rs.getInt("items_updated"));
        log.put("items_deleted", rs.getInt("items_deleted"));
        log.put("items_skipped", rs.getInt("items_skipped"));
        log.put("items_failed", rs.getInt("items_failed"));
        log.put("error_message", rs.getString("error_message") == null ? "" : rs.getString("error_message"));
        return log;
    }

    private Map<String, Object> publicConfig(String raw) {
        JsonNode config = read(raw);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("resource_ids", textList(config.path("resource_ids")));
        Map<String, Object> settings = new LinkedHashMap<>();
        JsonNode source = config.path("settings");
        source.fieldNames().forEachRemaining(name -> {
            if (!"credentials".equals(name)) {
                settings.put(name, source.get(name).isTextual() ? source.get(name).asText() : source.get(name));
            }
        });
        if (!settings.containsKey("feed_urls")) {
            settings.put("feed_urls", config.path("credentials").path("feed_urls").asText(""));
        }
        view.put("settings", settings);
        return view;
    }

    private String writeConfig(JsonNode request) {
        ObjectNode config = objectMapper.createObjectNode();
        JsonNode incoming = request.path("config");
        if (incoming.has("credentials")) {
            config.set("credentials", sealHeaders(incoming.get("credentials")));
        }
        if (incoming.has("resource_ids")) {
            config.set("resource_ids", incoming.get("resource_ids"));
        } else {
            config.putArray("resource_ids");
        }
        if (incoming.has("settings")) {
            config.set("settings", incoming.get("settings"));
        } else {
            config.set("settings", objectMapper.createObjectNode());
        }
        return config.toString();
    }

    private Stored require(long tenantId, UUID id) {
        List<Stored> rows = jdbc.query(
                """
                SELECT id, knowledge_base_id, name, config::text AS config, sync_schedule, sync_mode, status,
                       conflict_strategy, sync_deletions
                FROM data_sources
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                (rs, row) -> new Stored(
                        rs.getObject("id", UUID.class),
                        rs.getObject("knowledge_base_id", UUID.class),
                        rs.getString("name"),
                        rs.getString("config"),
                        rs.getString("sync_schedule"),
                        rs.getString("sync_mode"),
                        rs.getString("status"),
                        rs.getString("conflict_strategy"),
                        rs.getBoolean("sync_deletions")),
                id,
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("数据源不存在");
        }
        return rows.get(0);
    }

    private void requireKnowledgeBase(long tenantId, UUID id) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_bases WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                Integer.class,
                id,
                tenantId);
        if (count == null || count == 0) {
            throw ApiException.notFound("知识库不存在");
        }
    }

    private static void requireRss(JsonNode request) {
        if (!"rss".equals(request.path("type").asText(""))) {
            throw ApiException.badRequest("目前只支持 RSS 订阅");
        }
    }

    private JsonNode read(String raw) {
        try {
            return objectMapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private String feedUrls(String config) {
        JsonNode node = read(config);
        String fromSettings = node.path("settings").path("feed_urls").asText("");
        if (!fromSettings.isBlank()) {
            return fromSettings;
        }
        return node.path("credentials").path("feed_urls").asText("");
    }

    private String authHeaders(String config) {
        return secrets.decrypt(read(config).path("credentials").path("auth_headers").asText(""));
    }

    private JsonNode sealHeaders(JsonNode credentials) {
        if (!(credentials instanceof ObjectNode object)) {
            return credentials;
        }
        String headers = object.path("auth_headers").asText("");
        if (!headers.isBlank()) {
            object.put("auth_headers", secrets.encrypt(headers));
        }
        return object;
    }

    private List<String> selected(String config) {
        return textList(read(config).path("resource_ids"));
    }

    private static List<String> textList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                if (!item.asText("").isBlank()) {
                    values.add(item.asText());
                }
            });
        }
        return values;
    }

    private static String articleFileName(Item item) {
        String title = item.title() == null ? "" : item.title().trim();
        title = title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        if (title.isBlank()) {
            title = "rss-" + Integer.toHexString(item.id().hashCode());
        }
        if (title.length() > 240) {
            title = title.substring(0, 240).trim();
        }
        return title + ".md";
    }

    private static String snippet(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 180 ? text : text.substring(0, 180);
    }

    private static String name(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isBlank()) {
            throw ApiException.badRequest("数据源名称不能为空");
        }
        if (value.length() > 255) {
            throw ApiException.badRequest("数据源名称过长");
        }
        return value;
    }

    private static String schedule(String raw) {
        String value = raw == null || raw.isBlank() ? "0 0 */6 * * *" : raw.trim();
        if (value.length() > 64) {
            throw ApiException.badRequest("同步周期无效");
        }
        return value;
    }

    private static String mode(String raw) {
        return "full".equals(raw) ? "full" : "incremental";
    }

    private static String status(String raw) {
        if ("paused".equals(raw) || "error".equals(raw)) {
            return raw;
        }
        return "active";
    }

    private static String conflict(String raw) {
        return "skip".equals(raw) ? "skip" : "overwrite";
    }

    private static UUID uuid(String raw, String message) {
        try {
            return UUID.fromString(raw == null ? "" : raw.trim());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest(message);
        }
    }

    private record Stored(
            UUID id,
            UUID knowledgeBaseId,
            String name,
            String config,
            String schedule,
            String mode,
            String status,
            String conflict,
            boolean syncDeletions) {
    }
}
