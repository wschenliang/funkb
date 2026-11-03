package com.funkb.platform.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AuditService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AuditService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void record(Entry entry) {
        String details = "{}";
        try {
            details = objectMapper.writeValueAsString(entry.details() == null ? Map.of() : entry.details());
        } catch (Exception ignored) {
            details = "{}";
        }
        jdbc.update(
                """
                INSERT INTO audit_logs (
                    tenant_id, actor_user_id, actor_role, action, scope_type, scope_id,
                    target_type, target_id, request_path, request_method, outcome, details
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                """,
                entry.tenantId(),
                entry.actorUserId(),
                entry.actorRole(),
                entry.action(),
                entry.scopeType(),
                entry.scopeId(),
                entry.targetType(),
                entry.targetId(),
                entry.requestPath(),
                entry.requestMethod(),
                entry.outcome(),
                details);
    }

    public Map<String, Object> listSystem(Long afterId, Integer limit, String action, String outcome) {
        return list("tenant_id = 0", List.of(), afterId, limit, action, outcome, null);
    }

    public Map<String, Object> listKnowledgeBase(
            long tenantId, UUID knowledgeBaseId, Long afterId, Integer limit, String action, String outcome, String actor) {
        Integer owned = jdbc.queryForObject(
                """
                SELECT count(*) FROM knowledge_bases
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                Integer.class,
                knowledgeBaseId,
                tenantId);
        if (owned == null || owned == 0) {
            throw com.funkb.platform.web.ApiException.notFound("知识库不存在");
        }
        return list(
                "tenant_id = ? AND scope_type = 'knowledge_base' AND scope_id = ?",
                List.of(tenantId, knowledgeBaseId.toString()),
                afterId,
                limit,
                action,
                outcome,
                actor);
    }

    private Map<String, Object> list(
            String where, List<Object> args, Long afterId, Integer limit, String action, String outcome, String actor) {
        int size = limit == null ? 50 : Math.min(Math.max(limit, 1), 100);
        StringBuilder sql = new StringBuilder(
                """
                SELECT id, tenant_id, actor_user_id, actor_role, action, scope_type, scope_id,
                       target_type, target_id, target_user_id, request_path, request_method,
                       outcome, details::text AS details, created_at
                FROM audit_logs
                WHERE 
                """);
        sql.append(where);
        List<Object> params = new ArrayList<>(args);
        if (afterId != null && afterId > 0) {
            sql.append(" AND id < ?");
            params.add(afterId);
        }
        if (action != null && !action.isBlank()) {
            sql.append(" AND action = ?");
            params.add(action.trim());
        }
        if (outcome != null && !outcome.isBlank()) {
            sql.append(" AND outcome = ?");
            params.add(outcome.trim());
        }
        if (actor != null && !actor.isBlank()) {
            sql.append(" AND actor_user_id::text = ?");
            params.add(actor.trim());
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        params.add(size);
        List<Map<String, Object>> rows = jdbc.query(sql.toString(), (rs, row) -> view(rs), params.toArray());
        long next = rows.size() == size ? ((Number) rows.get(rows.size() - 1).get("id")).longValue() : 0L;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", rows);
        body.put("next_cursor", next);
        return body;
    }

    private Map<String, Object> view(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("tenant_id", rs.getLong("tenant_id"));
        row.put("actor_user_id", text(rs, "actor_user_id"));
        row.put("actor_role", rs.getString("actor_role") == null ? "" : rs.getString("actor_role"));
        row.put("action", rs.getString("action"));
        row.put("scope_type", rs.getString("scope_type") == null ? "" : rs.getString("scope_type"));
        row.put("scope_id", rs.getString("scope_id") == null ? "" : rs.getString("scope_id"));
        row.put("target_type", rs.getString("target_type") == null ? "" : rs.getString("target_type"));
        row.put("target_id", rs.getString("target_id") == null ? "" : rs.getString("target_id"));
        row.put("target_user_id", text(rs, "target_user_id"));
        row.put("request_path", rs.getString("request_path") == null ? "" : rs.getString("request_path"));
        row.put("request_method", rs.getString("request_method") == null ? "" : rs.getString("request_method"));
        row.put("outcome", rs.getString("outcome"));
        row.put("details", details(rs.getString("details")));
        row.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
        return row;
    }

    private Object details(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(raw, Map.class);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static String text(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        return value == null ? "" : value.toString();
    }

    public record Entry(
            long tenantId,
            UUID actorUserId,
            String actorRole,
            String action,
            String scopeType,
            String scopeId,
            String targetType,
            String targetId,
            String requestPath,
            String requestMethod,
            String outcome,
            Map<String, Object> details) {
    }
}
