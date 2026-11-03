package com.funkb.platform.session;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.web.ApiException;
import com.funkb.platform.web.PageQuery;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public SessionService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public SessionView create(CurrentUser user, String title, String description) {
        long tenantId = requireTenant(user);
        String cleanTitle = title == null ? "" : title.trim();
        if (cleanTitle.length() > 255) {
            throw ApiException.badRequest("标题不能超过 255 个字符");
        }
        UUID id = jdbc.queryForObject(
                """
                INSERT INTO sessions (tenant_id, user_id, title, description)
                VALUES (?, ?, ?, ?)
                RETURNING id
                """,
                UUID.class,
                tenantId,
                user.id(),
                cleanTitle,
                blankToNull(description));
        return get(user, id);
    }

    public PageResult list(CurrentUser user, Integer page, Integer pageSize, String source, String kind) {
        PageQuery query = PageQuery.of(page, pageSize, 20, 100);
        if ((source != null && !source.isBlank() && !"web".equalsIgnoreCase(source.trim()))
                || (kind != null && !kind.isBlank())) {
            return new PageResult(List.of(), 0, query.page(), query.pageSize());
        }
        long tenantId = requireTenant(user);
        Integer total = jdbc.queryForObject(
                """
                SELECT count(*) FROM sessions
                WHERE tenant_id = ? AND user_id = ? AND deleted_at IS NULL
                """,
                Integer.class,
                tenantId,
                user.id());
        List<SessionView> rows = jdbc.query(
                """
                SELECT id, tenant_id, title, description, is_pinned, pinned_at, created_at, updated_at
                FROM sessions
                WHERE tenant_id = ? AND user_id = ? AND deleted_at IS NULL
                ORDER BY is_pinned DESC, updated_at DESC
                LIMIT ? OFFSET ?
                """,
                (rs, rowNum) -> mapSession(rs),
                tenantId,
                user.id(),
                query.pageSize(),
                query.offset());
        return new PageResult(rows, total == null ? 0 : total, query.page(), query.pageSize());
    }

    public SessionView get(CurrentUser user, UUID id) {
        List<SessionView> rows = jdbc.query(
                """
                SELECT id, tenant_id, title, description, is_pinned, pinned_at, created_at, updated_at
                FROM sessions
                WHERE id = ? AND tenant_id = ? AND user_id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> mapSession(rs),
                id,
                requireTenant(user),
                user.id());
        if (rows.isEmpty()) {
            throw ApiException.notFound("会话不存在");
        }
        return rows.get(0);
    }

    @Transactional
    public SessionView update(CurrentUser user, UUID id, String title, String description) {
        SessionView current = get(user, id);
        if (title == null || title.isBlank()) {
            throw ApiException.badRequest("标题不能为空");
        }
        String cleanTitle = title.trim();
        if (cleanTitle.length() > 255) {
            throw ApiException.badRequest("标题不能超过 255 个字符");
        }
        jdbc.update(
                """
                UPDATE sessions
                SET title = ?, description = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ? AND deleted_at IS NULL
                """,
                cleanTitle,
                description == null ? current.description() : blankToNull(description),
                id,
                user.tenantId(),
                user.id());
        return get(user, id);
    }

    @Transactional
    public void delete(CurrentUser user, UUID id) {
        get(user, id);
        jdbc.update(
                """
                UPDATE sessions
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                id,
                user.tenantId(),
                user.id());
        jdbc.update(
                """
                UPDATE messages
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE session_id = ? AND deleted_at IS NULL
                """,
                id);
    }

    /** 会话还没有标题时写入问题摘要，并返回这个新标题；已有标题时返回 null。 */
    public String touchTitle(CurrentUser user, UUID sessionId, String query) {
        SessionView session = get(user, sessionId);
        if (session.title() != null && !session.title().isBlank()) {
            return null;
        }
        String title = query == null ? "" : query.strip();
        if (title.length() > 30) {
            title = title.substring(0, 30);
        }
        jdbc.update(
                """
                UPDATE sessions
                SET title = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                title,
                sessionId,
                user.tenantId(),
                user.id());
        return title;
    }

    public List<MessageView> loadMessages(CurrentUser user, UUID sessionId, Integer limit, String beforeTime) {
        get(user, sessionId);
        int size = limit == null || limit < 1 ? 20 : Math.min(limit, 100);
        OffsetDateTime before = parseTime(beforeTime);
        List<Object> args = new ArrayList<>();
        String sql = """
                SELECT id, session_id, request_id, role, content, knowledge_references::text AS knowledge_references,
                       agent_steps::text AS agent_steps, is_completed, created_at
                FROM (
                    SELECT id, session_id, request_id, role, content, knowledge_references, agent_steps, is_completed, created_at
                    FROM messages
                    WHERE session_id = ? AND tenant_id = ? AND deleted_at IS NULL
                """;
        args.add(sessionId);
        args.add(user.tenantId());
        if (before != null) {
            sql += " AND created_at < ?";
            args.add(before);
        }
        sql += " ORDER BY created_at DESC LIMIT ?) recent ORDER BY created_at ASC";
        args.add(size);
        return jdbc.query(sql, (rs, rowNum) -> new MessageView(
                rs.getObject("id", UUID.class),
                rs.getObject("session_id", UUID.class),
                rs.getString("request_id"),
                rs.getString("role"),
                rs.getString("content"),
                rs.getBoolean("is_completed"),
                readJson(rs.getString("knowledge_references")),
                readJson(rs.getString("agent_steps")),
                rs.getObject("created_at", OffsetDateTime.class)), args.toArray());
    }

    public SessionView setPinned(CurrentUser user, UUID id, boolean pinned) {
        get(user, id);
        jdbc.update(
                """
                UPDATE sessions
                SET is_pinned = ?, pinned_at = CASE WHEN ? THEN CURRENT_TIMESTAMP ELSE NULL END,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                pinned,
                pinned,
                id,
                user.tenantId(),
                user.id());
        return get(user, id);
    }

    public int clearMessages(CurrentUser user, UUID sessionId) {
        get(user, sessionId);
        return jdbc.update(
                """
                UPDATE messages
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE session_id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                sessionId,
                user.tenantId());
    }

    public void deleteMessage(CurrentUser user, UUID sessionId, UUID messageId) {
        get(user, sessionId);
        int updated = jdbc.update(
                """
                UPDATE messages
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND session_id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                messageId,
                sessionId,
                user.tenantId());
        if (updated == 0) {
            throw ApiException.notFound("消息不存在");
        }
    }

    public Map<String, Object> rewind(CurrentUser user, UUID sessionId, UUID messageId, boolean busy) {
        if (busy) {
            throw ApiException.conflict("请等本轮回答结束后再回滚");
        }
        get(user, sessionId);
        List<MessagePoint> points = messagePoint(user.tenantId(), sessionId, messageId);
        if (points.isEmpty()) {
            throw ApiException.notFound("消息不存在");
        }
        MessagePoint point = points.get(0);
        if (!"user".equals(point.role()) && !"assistant".equals(point.role())) {
            throw ApiException.badRequest("只能回滚到用户或助手消息");
        }
        boolean inclusive = "user".equals(point.role());
        int deleted = jdbc.update(
                inclusive
                        ? """
                        UPDATE messages
                        SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                        WHERE session_id = ? AND tenant_id = ? AND deleted_at IS NULL AND created_at >= ?
                        """
                        : """
                        UPDATE messages
                        SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                        WHERE session_id = ? AND tenant_id = ? AND deleted_at IS NULL AND created_at > ?
                        """,
                sessionId,
                user.tenantId(),
                point.createdAt());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted_messages", deleted);
        data.put("workspace_reset", false);
        data.put("reason", "no_workspace");
        return data;
    }

    public Map<String, Object> fork(CurrentUser user, UUID sessionId, UUID messageId, String title, boolean busy) {
        if (busy) {
            throw ApiException.conflict("请等本轮回答结束后再分叉");
        }
        SessionView source = get(user, sessionId);
        List<MessagePoint> points = messagePoint(user.tenantId(), sessionId, messageId);
        if (points.isEmpty()) {
            throw ApiException.notFound("消息不存在");
        }
        MessagePoint point = points.get(0);
        if (!"user".equals(point.role()) && !"assistant".equals(point.role())) {
            throw ApiException.badRequest("只能从用户或助手消息分叉");
        }
        String nextTitle = title == null || title.isBlank()
                ? trimTitle((source.title() == null || source.title().isBlank() ? "对话" : source.title()) + "（分支）")
                : trimTitle(title);
        UUID forked = jdbc.queryForObject(
                """
                INSERT INTO sessions (tenant_id, user_id, title, description, parent_session_id)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id
                """,
                UUID.class,
                user.tenantId(),
                user.id(),
                nextTitle,
                source.description(),
                sessionId);
        boolean throughAnswer = "assistant".equals(point.role());
        jdbc.update(
                """
                INSERT INTO messages (
                    tenant_id, session_id, request_id, role, content, knowledge_references, agent_steps, is_completed, created_at, updated_at
                )
                SELECT tenant_id, ?, request_id, role, content, knowledge_references, agent_steps, is_completed, created_at, updated_at
                FROM messages
                WHERE session_id = ? AND tenant_id = ? AND deleted_at IS NULL
                  AND (created_at < ? OR (? AND created_at = ?))
                ORDER BY created_at
                """,
                forked,
                sessionId,
                user.tenantId(),
                point.createdAt(),
                throughAnswer,
                point.createdAt());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("session_id", forked);
        data.put("degraded", false);
        return data;
    }

    public String replaceProvisionalTitle(long tenantId, UUID sessionId, String provisional, String title) {
        String clean = trimTitle(title);
        if (clean.isBlank() || provisional == null) {
            return null;
        }
        int updated = jdbc.update(
                """
                UPDATE sessions
                SET title = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND title = ?
                """,
                clean,
                sessionId,
                tenantId,
                provisional);
        return updated == 1 ? clean : null;
    }

    public String forceTitle(CurrentUser user, UUID sessionId, String title) {
        get(user, sessionId);
        String clean = trimTitle(title);
        if (clean.isBlank()) {
            throw ApiException.badRequest("标题不能为空");
        }
        jdbc.update(
                """
                UPDATE sessions SET title = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                clean,
                sessionId,
                user.tenantId(),
                user.id());
        return clean;
    }

    public String latestUserContent(CurrentUser user, UUID sessionId) {
        get(user, sessionId);
        List<String> rows = jdbc.query(
                """
                SELECT content FROM messages
                WHERE session_id = ? AND tenant_id = ? AND role = 'user' AND deleted_at IS NULL
                ORDER BY created_at DESC
                LIMIT 1
                """,
                (rs, rowNum) -> rs.getString("content"),
                sessionId,
                user.tenantId());
        return rows.isEmpty() ? "" : rows.get(0);
    }

    public List<HistoryTurn> recentHistory(long tenantId, UUID sessionId, OffsetDateTime before, int limit) {
        return jdbc.query(
                """
                SELECT role, content FROM (
                    SELECT role, content, created_at
                    FROM messages
                    WHERE session_id = ? AND tenant_id = ? AND deleted_at IS NULL
                      AND is_completed = TRUE AND created_at < ?
                    ORDER BY created_at DESC
                    LIMIT ?
                ) recent
                ORDER BY created_at ASC
                """,
                (rs, rowNum) -> new HistoryTurn(rs.getString("role"), rs.getString("content")),
                sessionId,
                tenantId,
                before,
                limit);
    }

    private List<MessagePoint> messagePoint(long tenantId, UUID sessionId, UUID messageId) {
        return jdbc.query(
                """
                SELECT role, created_at FROM messages
                WHERE id = ? AND session_id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> new MessagePoint(rs.getString("role"), rs.getObject("created_at", OffsetDateTime.class)),
                messageId,
                sessionId,
                tenantId);
    }

    private static String trimTitle(String title) {
        String clean = title == null ? "" : title.trim();
        return clean.length() > 30 ? clean.substring(0, 30) : clean;
    }

    private SessionView mapSession(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new SessionView(
                rs.getObject("id", UUID.class),
                rs.getLong("tenant_id"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getBoolean("is_pinned"),
                rs.getObject("pinned_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private JsonNode readJson(String json) {
        if (json == null || json.isBlank()) {
            return objectMapper.createArrayNode();
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception ex) {
            return objectMapper.createArrayNode();
        }
    }

    private static OffsetDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw.trim());
        } catch (Exception ex) {
            throw ApiException.badRequest("before_time 需要 ISO8601 时间");
        }
    }

    private static long requireTenant(CurrentUser user) {
        if (user.tenantId() <= 0) {
            throw ApiException.badRequest("当前账号还没有工作空间");
        }
        return user.tenantId();
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    public record SessionView(
            UUID id,
            long tenantId,
            String title,
            String description,
            boolean isPinned,
            OffsetDateTime pinnedAt,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    private record MessagePoint(String role, OffsetDateTime createdAt) {
    }

    public record MessageView(
            UUID id,
            UUID sessionId,
            String requestId,
            String role,
            String content,
            boolean isCompleted,
            JsonNode knowledgeReferences,
            @JsonProperty("agent_steps") JsonNode agentSteps,
            OffsetDateTime createdAt) {
    }

    public record HistoryTurn(String role, String content) {
    }

    public record PageResult(List<SessionView> data, int total, int page, int pageSize) {
    }
}
