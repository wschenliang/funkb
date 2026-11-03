package com.funkb.platform.org;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.funkb.platform.web.ApiException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrganizationService {

    private static final char[] CODE = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public OrganizationService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> list(UUID userId, long tenantId) {
        requireTenantMember(userId, tenantId);
        List<Map<String, Object>> organizations = jdbc.query(
                baseSelect() + """
                 WHERE o.deleted_at IS NULL AND m.tenant_id = ?
                 ORDER BY (o.owner_tenant_id = ?) DESC, o.created_at DESC
                """,
                (rs, row) -> organization(rs, tenantId),
                tenantId,
                tenantId);
        Map<String, Integer> knowledge = new LinkedHashMap<>();
        Map<String, Integer> agents = new LinkedHashMap<>();
        for (Map<String, Object> organization : organizations) {
            String id = String.valueOf(organization.get("id"));
            knowledge.put(id, ((Number) organization.get("share_count")).intValue());
            agents.put(id, ((Number) organization.get("agent_share_count")).intValue());
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizations", organizations);
        data.put("total", organizations.size());
        data.put("resource_counts", Map.of(
                "knowledge_bases", Map.of("by_organization", knowledge),
                "agents", Map.of("by_organization", agents)));
        return data;
    }

    @Transactional
    public Map<String, Object> create(UUID userId, long tenantId, JsonNode body) {
        requireTenantAdmin(userId, tenantId);
        JsonNode request = body == null ? empty() : body;
        String name = name(request.path("name").asText(""));
        String description = text(request.path("description").asText(""), 2000);
        String avatar = avatar(request.path("avatar").asText(""));
        int validity = validity(request, 7);
        int limit = memberLimit(request, 50);
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        insertOrganization(id, name, description, avatar, userId, tenantId, newCode(), expires(now, validity), validity, false, false, limit);
        insertMember(UUID.randomUUID(), id, tenantId, userId, "admin");
        return get(userId, tenantId, id);
    }

    public Map<String, Object> get(UUID userId, long tenantId, UUID id) {
        requireTenantMember(userId, tenantId);
        return organization(requireMembership(id, tenantId), tenantId);
    }

    @Transactional
    public Map<String, Object> update(UUID userId, long tenantId, UUID id, JsonNode body) {
        requireTenantAdmin(userId, tenantId);
        Membership membership = requireMembership(id, tenantId);
        requireOwner(membership, tenantId);
        JsonNode request = body == null ? empty() : body;
        String name = request.has("name") ? name(request.path("name").asText("")) : membership.name();
        String description = request.has("description") ? text(request.path("description").asText(""), 2000) : membership.description();
        String avatar = request.has("avatar") ? avatar(request.path("avatar").asText("")) : membership.avatar();
        boolean approval = request.has("require_approval") ? request.path("require_approval").asBoolean(false) : membership.requireApproval();
        boolean searchable = request.has("searchable") ? request.path("searchable").asBoolean(false) : membership.searchable();
        int validity = request.has("invite_code_validity_days") ? validity(request, membership.validityDays()) : membership.validityDays();
        int limit = request.has("member_limit") ? memberLimit(request, membership.memberLimit()) : membership.memberLimit();
        OffsetDateTime expires = validity == membership.validityDays() ? membership.inviteExpiresAt() : expires(OffsetDateTime.now(ZoneOffset.UTC), validity);
        jdbc.update(
                """
                UPDATE organizations
                SET name = ?, description = ?, avatar = ?, require_approval = ?, searchable = ?,
                    invite_code_validity_days = ?, invite_code_expires_at = ?, member_limit = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND deleted_at IS NULL
                """,
                name,
                description,
                avatar,
                approval,
                searchable,
                validity,
                expires,
                limit,
                id);
        return get(userId, tenantId, id);
    }

    @Transactional
    public void delete(UUID userId, long tenantId, UUID id) {
        requireTenantAdmin(userId, tenantId);
        Membership membership = requireMembership(id, tenantId);
        requireOwner(membership, tenantId);
        jdbc.update("DELETE FROM knowledge_base_shares WHERE organization_id = ?", id);
        jdbc.update("DELETE FROM agent_shares WHERE organization_id = ?", id);
        jdbc.update("DELETE FROM organization_join_requests WHERE organization_id = ?", id);
        jdbc.update("UPDATE organizations SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP WHERE id = ?", id);
    }

    public List<Map<String, Object>> search(UUID userId, long tenantId, String query, int limit) {
        requireTenantAdmin(userId, tenantId);
        String keyword = query == null ? "" : query.trim();
        int size = Math.min(Math.max(limit, 1), 50);
        String like = "%" + keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return jdbc.query(
                """
                SELECT o.id, o.name, o.description, o.avatar, o.require_approval, o.member_limit,
                       (SELECT count(*) FROM organization_members m WHERE m.organization_id = o.id) AS member_count,
                       (SELECT count(*) FROM knowledge_base_shares s WHERE s.organization_id = o.id) AS share_count,
                       (SELECT count(*) FROM agent_shares a WHERE a.organization_id = o.id) AS agent_share_count,
                       EXISTS (
                         SELECT 1 FROM organization_members mine
                         WHERE mine.organization_id = o.id AND mine.tenant_id = ?
                       ) AS already_member
                FROM organizations o
                WHERE o.deleted_at IS NULL AND o.searchable = TRUE
                  AND (? = '' OR o.name ILIKE ? ESCAPE '\\')
                ORDER BY o.created_at DESC
                LIMIT ?
                """,
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", rs.getObject("id", UUID.class).toString());
                    item.put("name", rs.getString("name"));
                    put(item, "description", rs.getString("description"));
                    put(item, "avatar", rs.getString("avatar"));
                    item.put("member_count", rs.getInt("member_count"));
                    item.put("member_limit", rs.getInt("member_limit"));
                    item.put("share_count", rs.getInt("share_count"));
                    item.put("agent_share_count", rs.getInt("agent_share_count"));
                    item.put("is_already_member", rs.getBoolean("already_member"));
                    item.put("require_approval", rs.getBoolean("require_approval"));
                    return item;
                },
                tenantId,
                keyword,
                like,
                size);
    }

    public Map<String, Object> preview(UUID userId, long tenantId, String code) {
        requireTenantAdmin(userId, tenantId);
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT o.id, o.name, o.description, o.avatar, o.require_approval, o.created_at,
                       (SELECT count(*) FROM organization_members m WHERE m.organization_id = o.id) AS member_count,
                       (SELECT count(*) FROM knowledge_base_shares s WHERE s.organization_id = o.id) AS share_count,
                       (SELECT count(*) FROM agent_shares a WHERE a.organization_id = o.id) AS agent_share_count,
                       EXISTS (
                         SELECT 1 FROM organization_members mine
                         WHERE mine.organization_id = o.id AND mine.tenant_id = ?
                       ) AS already_member
                FROM organizations o
                WHERE o.deleted_at IS NULL AND upper(o.invite_code) = upper(?)
                  AND (o.invite_code_expires_at IS NULL OR o.invite_code_expires_at > CURRENT_TIMESTAMP)
                """,
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", rs.getObject("id", UUID.class).toString());
                    item.put("name", rs.getString("name"));
                    item.put("description", rs.getString("description") == null ? "" : rs.getString("description"));
                    put(item, "avatar", rs.getString("avatar"));
                    item.put("member_count", rs.getInt("member_count"));
                    item.put("share_count", rs.getInt("share_count"));
                    item.put("agent_share_count", rs.getInt("agent_share_count"));
                    item.put("is_already_member", rs.getBoolean("already_member"));
                    item.put("require_approval", rs.getBoolean("require_approval"));
                    item.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
                    return item;
                },
                tenantId,
                code == null ? "" : code.trim());
        if (rows.isEmpty()) {
            throw ApiException.notFound("邀请码无效或已过期");
        }
        return rows.get(0);
    }

    @Transactional
    public Map<String, Object> joinByCode(UUID userId, long tenantId, String code) {
        requireTenantAdmin(userId, tenantId);
        Map<String, Object> preview = preview(userId, tenantId, code);
        if (Boolean.TRUE.equals(preview.get("is_already_member"))) {
            throw ApiException.conflict("当前空间已经在这个组织里");
        }
        if (Boolean.TRUE.equals(preview.get("require_approval"))) {
            return submitRequest(UUID.fromString(String.valueOf(preview.get("id"))), tenantId, userId, null, "viewer", null, "join");
        }
        addMember(UUID.fromString(String.valueOf(preview.get("id"))), tenantId, userId, "viewer");
        return get(userId, tenantId, UUID.fromString(String.valueOf(preview.get("id"))));
    }

    @Transactional
    public Map<String, Object> joinById(UUID userId, long tenantId, JsonNode body) {
        requireTenantAdmin(userId, tenantId);
        UUID id = uuid(body == null ? "" : body.path("organization_id").asText(""), "组织不存在");
        List<Boolean> approval = jdbc.query(
                """
                SELECT o.require_approval
                FROM organizations o
                WHERE o.id = ? AND o.deleted_at IS NULL AND o.searchable = TRUE
                """,
                (rs, row) -> rs.getBoolean("require_approval"),
                id);
        if (approval.isEmpty()) {
            throw ApiException.notFound("组织不存在或未开放搜索");
        }
        if (already(id, tenantId)) {
            throw ApiException.conflict("当前空间已经在这个组织里");
        }
        String role = role(body == null ? "" : body.path("role").asText("viewer"));
        if (Boolean.TRUE.equals(approval.get(0))) {
            String message = body == null ? "" : body.path("message").asText("");
            return submitRequest(id, tenantId, userId, message, role, null, "join");
        }
        addMember(id, tenantId, userId, role);
        return get(userId, tenantId, id);
    }

    @Transactional
    public void leave(UUID userId, long tenantId, UUID id) {
        requireTenantAdmin(userId, tenantId);
        Membership membership = requireMembership(id, tenantId);
        if (membership.ownerTenantId() == tenantId) {
            throw ApiException.badRequest("创建者不能退出组织");
        }
        jdbc.update("DELETE FROM organization_members WHERE organization_id = ? AND tenant_id = ?", id, tenantId);
    }

    @Transactional
    public Map<String, Object> submitJoinRequest(UUID userId, long tenantId, JsonNode body) {
        requireTenantAdmin(userId, tenantId);
        Map<String, Object> preview = preview(userId, tenantId, body == null ? "" : body.path("invite_code").asText(""));
        if (Boolean.TRUE.equals(preview.get("is_already_member"))) {
            throw ApiException.conflict("当前空间已经在这个组织里");
        }
        if (!Boolean.TRUE.equals(preview.get("require_approval"))) {
            throw ApiException.badRequest("该组织无需审批，可直接加入");
        }
        return submitRequest(
                UUID.fromString(String.valueOf(preview.get("id"))),
                tenantId,
                userId,
                body == null ? "" : body.path("message").asText(""),
                role(body == null ? "" : body.path("role").asText("viewer")),
                null,
                "join");
    }

    @Transactional
    public Map<String, Object> requestUpgrade(UUID userId, long tenantId, UUID organizationId, JsonNode body) {
        requireTenantMember(userId, tenantId);
        Membership membership = requireMembership(organizationId, tenantId);
        if (membership.ownerTenantId() == tenantId) {
            throw ApiException.badRequest("创建者已经是组织管理员");
        }
        String requested = role(body == null ? "" : body.path("requested_role").asText(""));
        if (rank(requested) <= rank(membership.myRole())) {
            throw ApiException.badRequest("只能申请更高的角色");
        }
        return submitRequest(
                organizationId,
                tenantId,
                userId,
                body == null ? "" : body.path("message").asText(""),
                requested,
                membership.myRole(),
                "upgrade");
    }

    public Map<String, Object> listJoinRequests(UUID userId, long tenantId, UUID organizationId) {
        Membership membership = requireMembership(organizationId, tenantId);
        requireOrgAdmin(membership);
        List<Map<String, Object>> requests = jdbc.query(
                """
                SELECT r.id, r.user_id, u.username, u.email, r.message, r.request_type, r.prev_role,
                       r.requested_role, r.status, r.created_at, r.reviewed_at
                FROM organization_join_requests r
                JOIN users u ON u.id = r.user_id
                WHERE r.organization_id = ? AND r.status = 'pending'
                ORDER BY r.created_at ASC
                """,
                (rs, row) -> joinRequest(rs),
                organizationId);
        return Map.of("requests", requests, "total", requests.size());
    }

    @Transactional
    public Map<String, Object> reviewJoinRequest(UUID userId, long tenantId, UUID organizationId, UUID requestId, JsonNode body) {
        Membership membership = requireMembership(organizationId, tenantId);
        requireOrgAdmin(membership);
        List<RequestRow> rows = jdbc.query(
                """
                SELECT id, tenant_id, user_id, request_type, requested_role, status
                FROM organization_join_requests
                WHERE id = ? AND organization_id = ?
                """,
                (rs, row) -> new RequestRow(
                        rs.getObject("id", UUID.class),
                        rs.getLong("tenant_id"),
                        rs.getObject("user_id", UUID.class),
                        rs.getString("request_type"),
                        rs.getString("requested_role"),
                        rs.getString("status")),
                requestId,
                organizationId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("加入申请不存在");
        }
        RequestRow request = rows.get(0);
        if (!"pending".equals(request.status())) {
            throw ApiException.conflict("申请已经处理");
        }
        boolean approved = body != null && body.path("approved").asBoolean(false);
        String assigned = body != null && body.hasNonNull("role") && !body.path("role").asText("").isBlank()
                ? role(body.path("role").asText(""))
                : request.requestedRole();
        String reviewMessage = body == null ? "" : body.path("message").asText("");
        if (approved && "upgrade".equals(request.type())) {
            jdbc.update(
                    "UPDATE organization_members SET role = ? WHERE organization_id = ? AND tenant_id = ?",
                    assigned,
                    organizationId,
                    request.tenantId());
        } else if (approved) {
            if (!already(organizationId, request.tenantId())) {
                addMember(organizationId, request.tenantId(), request.userId(), assigned);
            }
        }
        jdbc.update(
                """
                UPDATE organization_join_requests
                SET status = ?, review_message = ?, reviewed_by = ?, reviewed_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """,
                approved ? "approved" : "rejected",
                text(reviewMessage, 1000),
                userId,
                requestId);
        return Map.of("id", requestId.toString(), "status", approved ? "approved" : "rejected");
    }

    @Transactional
    public Map<String, Object> refreshInviteCode(UUID userId, long tenantId, UUID id) {
        requireTenantAdmin(userId, tenantId);
        Membership membership = requireMembership(id, tenantId);
        requireOwner(membership, tenantId);
        String code = newCode();
        jdbc.update(
                """
                UPDATE organizations
                SET invite_code = ?, invite_code_expires_at = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """,
                code,
                expires(OffsetDateTime.now(ZoneOffset.UTC), membership.validityDays()),
                id);
        return Map.of("invite_code", code);
    }

    public Map<String, Object> members(UUID userId, long tenantId, UUID id) {
        requireTenantMember(userId, tenantId);
        requireMembership(id, tenantId);
        List<Map<String, Object>> members = jdbc.query(
                """
                SELECT m.id, m.user_id, u.username, u.email, m.role, m.tenant_id, t.name AS tenant_name, m.joined_at
                FROM organization_members m
                JOIN users u ON u.id = m.user_id
                JOIN tenants t ON t.id = m.tenant_id
                WHERE m.organization_id = ?
                ORDER BY (m.tenant_id = (SELECT owner_tenant_id FROM organizations WHERE id = ?)) DESC, m.joined_at
                """,
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    UUID memberUser = rs.getObject("user_id", UUID.class);
                    item.put("id", rs.getObject("id", UUID.class).toString());
                    item.put("user_id", memberUser.toString());
                    item.put("representative_user_id", memberUser.toString());
                    item.put("username", rs.getString("username"));
                    item.put("email", rs.getString("email"));
                    item.put("role", rs.getString("role"));
                    item.put("tenant_id", rs.getLong("tenant_id"));
                    item.put("tenant_name", rs.getString("tenant_name"));
                    item.put("joined_at", rs.getObject("joined_at", OffsetDateTime.class));
                    return item;
                },
                id,
                id);
        return Map.of("members", members, "total", members.size());
    }

    @Transactional
    public void updateMemberRole(UUID userId, long tenantId, UUID id, long memberTenantId, String rawRole) {
        requireTenantAdmin(userId, tenantId);
        Membership membership = requireMembership(id, tenantId);
        requireOrgAdmin(membership);
        if (membership.ownerTenantId() == memberTenantId) {
            throw ApiException.badRequest("不能修改创建者的角色");
        }
        int updated = jdbc.update(
                "UPDATE organization_members SET role = ? WHERE organization_id = ? AND tenant_id = ?",
                role(rawRole),
                id,
                memberTenantId);
        if (updated == 0) {
            throw ApiException.notFound("成员不存在");
        }
    }

    @Transactional
    public void removeMember(UUID userId, long tenantId, UUID id, long memberTenantId) {
        requireTenantAdmin(userId, tenantId);
        Membership membership = requireMembership(id, tenantId);
        requireOrgAdmin(membership);
        if (membership.ownerTenantId() == memberTenantId) {
            throw ApiException.badRequest("不能移除创建者");
        }
        int updated = jdbc.update(
                "DELETE FROM organization_members WHERE organization_id = ? AND tenant_id = ?", id, memberTenantId);
        if (updated == 0) {
            throw ApiException.notFound("成员不存在");
        }
    }

    public List<Map<String, Object>> searchTenants(UUID userId, long tenantId, UUID id, String query) {
        requireTenantAdmin(userId, tenantId);
        Membership membership = requireMembership(id, tenantId);
        requireOrgAdmin(membership);
        long target;
        try {
            target = Long.parseLong(query == null ? "" : query.trim());
        } catch (NumberFormatException ex) {
            return List.of();
        }
        if (already(id, target)) {
            return List.of();
        }
        return jdbc.query(
                """
                SELECT t.id, t.name, u.id AS user_id, u.username, u.email
                FROM tenants t
                JOIN tenant_members tm ON tm.tenant_id = t.id AND tm.status = 'active'
                JOIN users u ON u.id = tm.user_id AND u.deleted_at IS NULL
                WHERE t.id = ? AND t.deleted_at IS NULL
                ORDER BY CASE tm.role WHEN 'owner' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END
                LIMIT 1
                """,
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("tenant_id", rs.getLong("id"));
                    item.put("tenant_name", rs.getString("name"));
                    item.put("representative_user_id", rs.getObject("user_id", UUID.class).toString());
                    item.put("representative_username", rs.getString("username"));
                    item.put("representative_email", rs.getString("email"));
                    return item;
                },
                target);
    }

    @Transactional
    public void invite(UUID userId, long tenantId, UUID id, JsonNode body) {
        requireTenantAdmin(userId, tenantId);
        Membership membership = requireMembership(id, tenantId);
        requireOrgAdmin(membership);
        long target = body == null ? 0 : body.path("tenant_id").asLong(0);
        if (target <= 0) {
            throw ApiException.badRequest("请填写要邀请的空间");
        }
        if (already(id, target)) {
            throw ApiException.conflict("该空间已经在组织里");
        }
        List<UUID> users = jdbc.query(
                """
                SELECT u.id
                FROM tenants t
                JOIN tenant_members tm ON tm.tenant_id = t.id AND tm.status = 'active'
                JOIN users u ON u.id = tm.user_id AND u.deleted_at IS NULL
                WHERE t.id = ? AND t.deleted_at IS NULL
                ORDER BY CASE tm.role WHEN 'owner' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END
                LIMIT 1
                """,
                (rs, row) -> rs.getObject("id", UUID.class),
                target);
        if (users.isEmpty()) {
            throw ApiException.notFound("空间不存在");
        }
        addMember(id, target, users.get(0), role(body.path("role").asText("viewer")));
    }

    public Map<String, Object> listKnowledgeShares(UUID userId, long tenantId, UUID knowledgeBaseId) {
        requireTenantMember(userId, tenantId);
        requireOwnedKnowledgeBase(tenantId, knowledgeBaseId);
        List<Map<String, Object>> shares = shareRows(
                """
                SELECT s.id, s.knowledge_base_id, kb.name AS knowledge_base_name, kb.type AS knowledge_base_type,
                       s.organization_id, o.name AS organization_name, s.shared_by_user_id, u.username AS shared_by_username,
                       s.source_tenant_id, s.permission, s.created_at, mine.role AS my_role,
                       (o.owner_tenant_id = ?) AS is_owner
                FROM knowledge_base_shares s
                JOIN knowledge_bases kb ON kb.id = s.knowledge_base_id
                JOIN organizations o ON o.id = s.organization_id AND o.deleted_at IS NULL
                JOIN users u ON u.id = s.shared_by_user_id
                JOIN organization_members mine ON mine.organization_id = o.id AND mine.tenant_id = ?
                WHERE s.knowledge_base_id = ?
                ORDER BY s.created_at DESC
                """,
                tenantId,
                tenantId,
                knowledgeBaseId);
        return Map.of("shares", shares, "total", shares.size());
    }

    @Transactional
    public Map<String, Object> shareKnowledgeBase(UUID userId, long tenantId, UUID knowledgeBaseId, JsonNode body) {
        requireTenantAdmin(userId, tenantId);
        requireOwnedKnowledgeBase(tenantId, knowledgeBaseId);
        UUID organizationId = uuid(body == null ? "" : body.path("organization_id").asText(""), "请选择组织");
        Membership membership = requireMembership(organizationId, tenantId);
        if (membership.ownerTenantId() != tenantId && rank(membership.myRole()) < rank("editor")) {
            throw forbidden("需要组织编辑者权限才能共享");
        }
        String permission = permission(body == null ? "" : body.path("permission").asText("viewer"));
        UUID shareId = UUID.randomUUID();
        try {
            jdbc.update(
                    """
                    INSERT INTO knowledge_base_shares (
                        id, knowledge_base_id, organization_id, permission, shared_by_user_id, source_tenant_id
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    shareId,
                    knowledgeBaseId,
                    organizationId,
                    permission,
                    userId,
                    tenantId);
        } catch (DataIntegrityViolationException ex) {
            throw ApiException.conflict("这个知识库已经共享到该组织");
        }
        List<Map<String, Object>> shares = listKnowledgeShares(userId, tenantId, knowledgeBaseId).get("shares") instanceof List<?> rows
                ? cast(rows)
                : List.of();
        return shares.stream().filter(item -> shareId.toString().equals(item.get("id"))).findFirst().orElseGet(Map::of);
    }

    @Transactional
    public void updateShare(UUID userId, long tenantId, UUID knowledgeBaseId, UUID shareId, String rawPermission) {
        requireTenantAdmin(userId, tenantId);
        requireOwnedKnowledgeBase(tenantId, knowledgeBaseId);
        int updated = jdbc.update(
                "UPDATE knowledge_base_shares SET permission = ? WHERE id = ? AND knowledge_base_id = ? AND source_tenant_id = ?",
                permission(rawPermission),
                shareId,
                knowledgeBaseId,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("共享不存在");
        }
    }

    @Transactional
    public void removeShare(UUID userId, long tenantId, UUID knowledgeBaseId, UUID shareId) {
        requireTenantAdmin(userId, tenantId);
        int updated = jdbc.update(
                """
                DELETE FROM knowledge_base_shares s
                USING organizations o
                WHERE s.id = ? AND s.knowledge_base_id = ? AND o.id = s.organization_id
                  AND (
                    s.source_tenant_id = ?
                    OR (o.owner_tenant_id = ? OR EXISTS (
                      SELECT 1 FROM organization_members m
                      WHERE m.organization_id = o.id AND m.tenant_id = ? AND m.role = 'admin'
                    ))
                  )
                """,
                shareId,
                knowledgeBaseId,
                tenantId,
                tenantId,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("共享不存在");
        }
    }

    @Transactional
    public Map<String, Object> shareAgent(UUID userId, long tenantId, String agentId, JsonNode body) {
        requireTenantAdmin(userId, tenantId);
        String id = agentId(agentId);
        requireOwnedAgent(tenantId, id);
        UUID organizationId = uuid(body == null ? "" : body.path("organization_id").asText(""), "请选择组织");
        Membership membership = requireMembership(organizationId, tenantId);
        if (membership.ownerTenantId() != tenantId && rank(membership.myRole()) < rank("editor")) {
            throw forbidden("需要组织编辑者权限才能共享");
        }
        String permission = permission(body == null ? "" : body.path("permission").asText("viewer"));
        UUID shareId = UUID.randomUUID();
        try {
            jdbc.update(
                    """
                    INSERT INTO agent_shares (
                        id, agent_id, organization_id, permission, shared_by_user_id, source_tenant_id
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    shareId,
                    id,
                    organizationId,
                    permission,
                    userId,
                    tenantId);
        } catch (DataIntegrityViolationException ex) {
            throw ApiException.conflict("这个智能体已经共享到该组织");
        }
        return agentShareRows("AND s.id = ?", List.of(tenantId, shareId)).stream().findFirst().orElseGet(Map::of);
    }

    public Map<String, Object> listAgentShares(UUID userId, long tenantId, String agentId) {
        requireTenantMember(userId, tenantId);
        requireOwnedAgent(tenantId, agentId(agentId));
        List<Map<String, Object>> shares = agentShareRows(
                "AND s.agent_id = ? AND s.source_tenant_id = ?", List.of(tenantId, agentId(agentId), tenantId));
        return Map.of("shares", shares, "total", shares.size());
    }

    @Transactional
    public void updateAgentShare(UUID userId, long tenantId, String agentId, UUID shareId, String rawPermission) {
        requireTenantAdmin(userId, tenantId);
        requireOwnedAgent(tenantId, agentId(agentId));
        int updated = jdbc.update(
                "UPDATE agent_shares SET permission = ? WHERE id = ? AND agent_id = ? AND source_tenant_id = ?",
                permission(rawPermission),
                shareId,
                agentId(agentId),
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("共享不存在");
        }
    }

    @Transactional
    public void removeAgentShare(UUID userId, long tenantId, String agentId, UUID shareId) {
        requireTenantAdmin(userId, tenantId);
        int updated = jdbc.update(
                """
                DELETE FROM agent_shares s
                USING organizations o
                WHERE s.id = ? AND s.agent_id = ? AND o.id = s.organization_id
                  AND (
                    s.source_tenant_id = ?
                    OR (o.owner_tenant_id = ? OR EXISTS (
                      SELECT 1 FROM organization_members m
                      WHERE m.organization_id = o.id AND m.tenant_id = ? AND m.role = 'admin'
                    ))
                  )
                """,
                shareId,
                agentId(agentId),
                tenantId,
                tenantId,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("共享不存在");
        }
    }

    public Map<String, Object> organizationAgentShares(UUID userId, long tenantId, UUID organizationId) {
        requireMembership(organizationId, tenantId);
        List<Map<String, Object>> shares = agentShareRows("AND s.organization_id = ?", List.of(tenantId, organizationId));
        return Map.of("shares", shares, "total", shares.size());
    }

    public List<Map<String, Object>> sharedAgents(UUID userId, long tenantId, UUID organizationId) {
        requireTenantMember(userId, tenantId);
        if (organizationId != null) {
            requireMembership(organizationId, tenantId);
        }
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        args.add(userId);
        args.add(organizationId == null ? tenantId : organizationId);
        String extra = organizationId == null ? " AND s.source_tenant_id <> ? " : " AND s.organization_id = ? ";
        return jdbc.query(
                """
                SELECT s.id, s.agent_id, a.name AS agent_name, a.description, a.avatar, a.config::text AS config,
                       s.organization_id, o.name AS organization_name, s.permission, s.source_tenant_id,
                       s.created_at, s.shared_by_user_id, u.username AS shared_by_username,
                       (d.user_id IS NOT NULL) AS disabled_by_me
                FROM agent_shares s
                JOIN agents a ON a.id = s.agent_id AND a.deleted_at IS NULL
                JOIN organizations o ON o.id = s.organization_id AND o.deleted_at IS NULL
                JOIN users u ON u.id = s.shared_by_user_id
                JOIN organization_members mine ON mine.organization_id = o.id AND mine.tenant_id = ?
                LEFT JOIN shared_agent_disabled d ON d.agent_id = s.agent_id AND d.user_id = ?
                WHERE 1 = 1
                """
                        + extra
                        + " ORDER BY s.created_at DESC",
                (rs, row) -> sharedAgent(rs, tenantId),
                args.toArray());
    }

    @Transactional
    public void setSharedAgentDisabled(UUID userId, String agentId, boolean disabled) {
        String id = agentId(agentId);
        if (disabled) {
            jdbc.update(
                    "INSERT INTO shared_agent_disabled (user_id, agent_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                    userId,
                    id);
        } else {
            jdbc.update("DELETE FROM shared_agent_disabled WHERE user_id = ? AND agent_id = ?", userId, id);
        }
    }

    public Map<String, Object> organizationShares(UUID userId, long tenantId, UUID id) {
        requireTenantMember(userId, tenantId);
        requireMembership(id, tenantId);
        List<Map<String, Object>> shares = shareRows(
                """
                SELECT s.id, s.knowledge_base_id, kb.name AS knowledge_base_name, kb.type AS knowledge_base_type,
                       s.organization_id, o.name AS organization_name, s.shared_by_user_id, u.username AS shared_by_username,
                       s.source_tenant_id, s.permission, s.created_at, mine.role AS my_role,
                       (o.owner_tenant_id = ?) AS is_owner
                FROM knowledge_base_shares s
                JOIN knowledge_bases kb ON kb.id = s.knowledge_base_id AND kb.deleted_at IS NULL
                JOIN organizations o ON o.id = s.organization_id AND o.deleted_at IS NULL
                JOIN users u ON u.id = s.shared_by_user_id
                JOIN organization_members mine ON mine.organization_id = o.id AND mine.tenant_id = ?
                WHERE s.organization_id = ?
                ORDER BY s.created_at DESC
                """,
                tenantId,
                tenantId,
                id);
        return Map.of("shares", shares, "total", shares.size());
    }

    public List<Map<String, Object>> sharedKnowledgeBases(UUID userId, long tenantId, UUID organizationId, boolean includeMine) {
        requireTenantMember(userId, tenantId);
        if (organizationId != null) {
            requireMembership(organizationId, tenantId);
        }
        String scope = organizationId == null ? "" : " AND s.organization_id = ?";
        String mine = includeMine ? "" : " AND s.source_tenant_id <> ?";
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        if (organizationId != null) {
            args.add(organizationId);
        }
        if (!includeMine) {
            args.add(tenantId);
        }
        return jdbc.query(
                """
                SELECT s.id AS share_id, s.organization_id, o.name AS org_name, s.permission, s.source_tenant_id,
                       s.created_at AS shared_at, kb.id, kb.name, kb.description, kb.type, kb.created_at, kb.updated_at,
                       (SELECT count(*) FROM knowledges k
                         WHERE k.knowledge_base_id = kb.id AND k.deleted_at IS NULL) AS knowledge_count,
                       (SELECT count(*) FROM chunks c
                         WHERE c.knowledge_base_id = kb.id
                           AND EXISTS (
                             SELECT 1 FROM knowledges k
                             WHERE k.id = c.knowledge_id AND k.deleted_at IS NULL
                           )) AS chunk_count
                FROM knowledge_base_shares s
                JOIN organizations o ON o.id = s.organization_id AND o.deleted_at IS NULL
                JOIN knowledge_bases kb ON kb.id = s.knowledge_base_id AND kb.deleted_at IS NULL
                JOIN organization_members mine ON mine.organization_id = o.id AND mine.tenant_id = ?
                WHERE 1 = 1
                """
                        + scope
                        + mine
                        + " ORDER BY (s.source_tenant_id = mine.tenant_id) DESC, s.created_at DESC",
                (rs, row) -> {
                    Map<String, Object> knowledgeBase = new LinkedHashMap<>();
                    knowledgeBase.put("id", rs.getObject("id", UUID.class).toString());
                    knowledgeBase.put("name", rs.getString("name"));
                    knowledgeBase.put("description", rs.getString("description") == null ? "" : rs.getString("description"));
                    knowledgeBase.put("type", rs.getString("type"));
                    knowledgeBase.put("knowledge_count", rs.getLong("knowledge_count"));
                    knowledgeBase.put("chunk_count", rs.getLong("chunk_count"));
                    knowledgeBase.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
                    knowledgeBase.put("updated_at", rs.getObject("updated_at", OffsetDateTime.class));
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("knowledge_base", knowledgeBase);
                    item.put("share_id", rs.getObject("share_id", UUID.class).toString());
                    item.put("organization_id", rs.getObject("organization_id", UUID.class).toString());
                    item.put("org_name", rs.getString("org_name"));
                    item.put("permission", rs.getString("permission"));
                    item.put("source_tenant_id", rs.getLong("source_tenant_id"));
                    item.put("shared_at", rs.getObject("shared_at", OffsetDateTime.class));
                    item.put("is_mine", rs.getLong("source_tenant_id") == tenantId);
                    return item;
                },
                args.toArray());
    }

    private List<Map<String, Object>> shareRows(String sql, Object... args) {
        return jdbc.query(sql, (rs, row) -> {
            boolean owner = rs.getBoolean("is_owner");
            String myRole = owner ? "admin" : rs.getString("my_role");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getObject("id", UUID.class).toString());
            item.put("knowledge_base_id", rs.getObject("knowledge_base_id", UUID.class).toString());
            item.put("knowledge_base_name", rs.getString("knowledge_base_name"));
            item.put("knowledge_base_type", rs.getString("knowledge_base_type"));
            item.put("organization_id", rs.getObject("organization_id", UUID.class).toString());
            item.put("organization_name", rs.getString("organization_name"));
            item.put("shared_by_user_id", rs.getObject("shared_by_user_id", UUID.class).toString());
            item.put("shared_by_username", rs.getString("shared_by_username"));
            item.put("source_tenant_id", rs.getLong("source_tenant_id"));
            item.put("permission", rs.getString("permission"));
            item.put("my_role_in_org", myRole);
            item.put("my_permission", lesser(rs.getString("permission"), myRole));
            item.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
            return item;
        }, args);
    }

    private Map<String, Object> submitRequest(
            UUID organizationId,
            long tenantId,
            UUID userId,
            String message,
            String requestedRole,
            String previousRole,
            String type) {
        Integer pending = jdbc.queryForObject(
                """
                SELECT count(*) FROM organization_join_requests
                WHERE organization_id = ? AND tenant_id = ? AND status = 'pending'
                """,
                Integer.class,
                organizationId,
                tenantId);
        if (pending != null && pending > 0) {
            throw ApiException.conflict("已有待审批的申请");
        }
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO organization_join_requests (
                    id, organization_id, tenant_id, user_id, message, request_type, prev_role, requested_role
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id,
                organizationId,
                tenantId,
                userId,
                text(message == null ? "" : message, 1000),
                type,
                previousRole,
                requestedRole);
        return Map.of("id", id.toString(), "status", "pending");
    }

    private static Map<String, Object> joinRequest(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getObject("id", UUID.class).toString());
        item.put("user_id", rs.getObject("user_id", UUID.class).toString());
        item.put("username", rs.getString("username"));
        item.put("email", rs.getString("email"));
        item.put("message", rs.getString("message") == null ? "" : rs.getString("message"));
        item.put("request_type", rs.getString("request_type"));
        put(item, "prev_role", rs.getString("prev_role"));
        item.put("requested_role", rs.getString("requested_role"));
        item.put("status", rs.getString("status"));
        item.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
        put(item, "reviewed_at", rs.getObject("reviewed_at", OffsetDateTime.class));
        return item;
    }

    private List<Map<String, Object>> agentShareRows(String extra, List<Object> args) {
        return jdbc.query(
                """
                SELECT s.id, s.agent_id, a.name AS agent_name, a.avatar, a.config::text AS config,
                       s.organization_id, o.name AS organization_name, s.shared_by_user_id, u.username AS shared_by_username,
                       s.source_tenant_id, s.permission, s.created_at, mine.role AS my_role
                FROM agent_shares s
                JOIN agents a ON a.id = s.agent_id AND a.deleted_at IS NULL
                JOIN organizations o ON o.id = s.organization_id AND o.deleted_at IS NULL
                JOIN users u ON u.id = s.shared_by_user_id
                JOIN organization_members mine ON mine.organization_id = o.id AND mine.tenant_id = ?
                WHERE 1 = 1
                """
                        + extra
                        + " ORDER BY s.created_at DESC",
                (rs, row) -> agentShare(rs),
                args.toArray());
    }

    private Map<String, Object> agentShare(java.sql.ResultSet rs) throws java.sql.SQLException {
        String myRole = rs.getString("my_role");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getObject("id", UUID.class).toString());
        item.put("agent_id", rs.getString("agent_id"));
        item.put("agent_name", rs.getString("agent_name"));
        put(item, "agent_avatar", rs.getString("avatar"));
        item.put("organization_id", rs.getObject("organization_id", UUID.class).toString());
        item.put("organization_name", rs.getString("organization_name"));
        item.put("shared_by_user_id", rs.getObject("shared_by_user_id", UUID.class).toString());
        item.put("shared_by_username", rs.getString("shared_by_username"));
        item.put("source_tenant_id", rs.getLong("source_tenant_id"));
        item.put("permission", rs.getString("permission"));
        item.put("my_role_in_org", myRole);
        item.put("my_permission", lesser(rs.getString("permission"), myRole));
        item.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
        applyScope(item, rs.getString("config"));
        return item;
    }

    private Map<String, Object> sharedAgent(java.sql.ResultSet rs, long tenantId) throws java.sql.SQLException {
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("id", rs.getString("agent_id"));
        agent.put("name", rs.getString("agent_name"));
        put(agent, "description", rs.getString("description"));
        put(agent, "avatar", rs.getString("avatar"));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("agent", agent);
        item.put("share_id", rs.getObject("id", UUID.class).toString());
        item.put("organization_id", rs.getObject("organization_id", UUID.class).toString());
        item.put("org_name", rs.getString("organization_name"));
        item.put("permission", rs.getString("permission"));
        item.put("source_tenant_id", rs.getLong("source_tenant_id"));
        item.put("shared_at", rs.getObject("created_at", OffsetDateTime.class));
        item.put("shared_by_user_id", rs.getObject("shared_by_user_id", UUID.class).toString());
        item.put("shared_by_username", rs.getString("shared_by_username"));
        JsonNode config = readConfig(rs.getString("config"));
        item.put("web_search_ready", config.path("web_search_enabled").asBoolean(false));
        item.put("disabled_by_me", rs.getBoolean("disabled_by_me"));
        item.put("is_mine", rs.getLong("source_tenant_id") == tenantId);
        return item;
    }

    private void applyScope(Map<String, Object> item, String configText) {
        JsonNode config = readConfig(configText);
        String kbMode = config.path("kb_selection_mode").asText("all");
        item.put("scope_kb", kbMode);
        if (config.path("knowledge_bases").isArray()) {
            item.put("scope_kb_count", config.path("knowledge_bases").size());
        }
        item.put("scope_web_search", config.path("web_search_enabled").asBoolean(false));
        String mcpMode = config.path("mcp_selection_mode").asText("");
        if (!mcpMode.isBlank()) {
            item.put("scope_mcp", mcpMode);
        }
        if (config.path("mcp_services").isArray()) {
            item.put("scope_mcp_count", config.path("mcp_services").size());
        }
    }

    private JsonNode readConfig(String raw) {
        if (raw == null || raw.isBlank()) {
            return empty();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (JsonProcessingException ex) {
            return empty();
        }
    }

    private void requireOwnedAgent(long tenantId, String agentId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM agents WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                Integer.class,
                agentId,
                tenantId);
        if (count == null || count == 0) {
            throw ApiException.notFound("智能体不存在");
        }
    }

    private static String agentId(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isBlank() || value.length() > 64) {
            throw ApiException.badRequest("智能体不存在");
        }
        return value;
    }

    private void addMember(UUID organizationId, long tenantId, UUID userId, String role) {
        Integer limit = jdbc.queryForObject(
                "SELECT member_limit FROM organizations WHERE id = ? AND deleted_at IS NULL", Integer.class, organizationId);
        if (limit == null) {
            throw ApiException.notFound("组织不存在");
        }
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM organization_members WHERE organization_id = ?", Integer.class, organizationId);
        if (limit > 0 && count != null && count >= limit) {
            throw ApiException.badRequest("组织成员已达上限");
        }
        insertMember(UUID.randomUUID(), organizationId, tenantId, userId, role);
    }

    private void insertOrganization(
            UUID id,
            String name,
            String description,
            String avatar,
            UUID ownerId,
            long ownerTenantId,
            String code,
            OffsetDateTime expires,
            int validity,
            boolean approval,
            boolean searchable,
            int limit) {
        try {
            jdbc.update(
                    """
                    INSERT INTO organizations (
                        id, name, description, avatar, owner_id, owner_tenant_id, invite_code, invite_code_expires_at,
                        invite_code_validity_days, require_approval, searchable, member_limit
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    id,
                    name,
                    description,
                    avatar,
                    ownerId,
                    ownerTenantId,
                    code,
                    expires,
                    validity,
                    approval,
                    searchable,
                    limit);
        } catch (DataIntegrityViolationException ex) {
            throw ApiException.conflict("邀请码冲突，请重试");
        }
    }

    private void insertMember(UUID id, UUID organizationId, long tenantId, UUID userId, String role) {
        jdbc.update(
                """
                INSERT INTO organization_members (id, organization_id, tenant_id, user_id, role)
                VALUES (?, ?, ?, ?, ?)
                """,
                id,
                organizationId,
                tenantId,
                userId,
                role);
    }

    private Membership requireMembership(UUID id, long tenantId) {
        List<Membership> rows = jdbc.query(
                baseSelect() + " WHERE o.id = ? AND o.deleted_at IS NULL AND m.tenant_id = ?",
                (rs, row) -> membership(rs),
                id,
                tenantId);
        if (!rows.isEmpty()) {
            return rows.get(0);
        }
        Integer exists = jdbc.queryForObject(
                "SELECT count(*) FROM organizations WHERE id = ? AND deleted_at IS NULL", Integer.class, id);
        if (exists != null && exists > 0) {
            throw forbidden("没有权限查看该组织");
        }
        throw ApiException.notFound("组织不存在");
    }

    private void requireOwnedKnowledgeBase(long tenantId, UUID id) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_bases WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                Integer.class,
                id,
                tenantId);
        if (count == null || count == 0) {
            throw ApiException.notFound("知识库不存在");
        }
    }

    private void requireTenantMember(UUID userId, long tenantId) {
        if (tenantRole(userId, tenantId) == null) {
            throw forbidden("你不在当前空间");
        }
    }

    private void requireTenantAdmin(UUID userId, long tenantId) {
        String role = tenantRole(userId, tenantId);
        if (!"owner".equals(role) && !"admin".equals(role)) {
            throw forbidden("需要空间管理员权限");
        }
    }

    private String tenantRole(UUID userId, long tenantId) {
        List<String> roles = jdbc.query(
                """
                SELECT role FROM tenant_members
                WHERE user_id = ? AND tenant_id = ? AND status = 'active'
                """,
                (rs, row) -> rs.getString("role"),
                userId,
                tenantId);
        return roles.isEmpty() ? null : roles.get(0);
    }

    private static void requireOwner(Membership membership, long tenantId) {
        if (membership.ownerTenantId() != tenantId) {
            throw forbidden("只有创建者可以修改组织");
        }
    }

    private static void requireOrgAdmin(Membership membership) {
        if (!"admin".equals(membership.myRole())) {
            throw forbidden("需要组织管理员权限");
        }
    }

    private boolean already(UUID organizationId, long tenantId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM organization_members WHERE organization_id = ? AND tenant_id = ?",
                Integer.class,
                organizationId,
                tenantId);
        return count != null && count > 0;
    }

    private String baseSelect() {
        return """
                SELECT o.id, o.name, o.description, o.avatar, o.owner_id, o.owner_tenant_id, o.invite_code,
                       o.invite_code_expires_at, o.invite_code_validity_days, o.require_approval, o.searchable,
                       o.member_limit, o.created_at, o.updated_at, m.role AS my_role,
                       (SELECT count(*) FROM organization_members members WHERE members.organization_id = o.id) AS member_count,
                       (SELECT count(*) FROM knowledge_base_shares shares WHERE shares.organization_id = o.id) AS share_count,
                       (SELECT count(*) FROM agent_shares agent_shares WHERE agent_shares.organization_id = o.id) AS agent_share_count,
                       (SELECT count(*) FROM organization_join_requests requests
                         WHERE requests.organization_id = o.id AND requests.status = 'pending') AS pending_join_count,
                       EXISTS (
                         SELECT 1 FROM organization_join_requests pending
                         WHERE pending.organization_id = o.id AND pending.tenant_id = m.tenant_id
                           AND pending.status = 'pending' AND pending.request_type = 'upgrade'
                       ) AS has_pending_upgrade
                FROM organizations o
                JOIN organization_members m ON m.organization_id = o.id
                """;
    }

    private static Map<String, Object> organization(java.sql.ResultSet rs, long tenantId) throws java.sql.SQLException {
        return organization(membership(rs), tenantId);
    }

    private static Map<String, Object> organization(Membership membership, long tenantId) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", membership.id().toString());
        item.put("name", membership.name());
        item.put("description", membership.description() == null ? "" : membership.description());
        put(item, "avatar", membership.avatar());
        item.put("owner_id", membership.ownerId().toString());
        item.put("owner_tenant_id", membership.ownerTenantId());
        put(item, "invite_code", membership.inviteCode());
        put(item, "invite_code_expires_at", membership.inviteExpiresAt());
        item.put("invite_code_validity_days", membership.validityDays());
        item.put("require_approval", membership.requireApproval());
        item.put("searchable", membership.searchable());
        item.put("member_limit", membership.memberLimit());
        item.put("member_count", membership.memberCount());
        item.put("share_count", membership.shareCount());
        item.put("agent_share_count", membership.agentShareCount());
        item.put("pending_join_request_count", membership.pendingJoinCount());
        item.put("is_owner", membership.ownerTenantId() == tenantId);
        item.put("my_role", membership.ownerTenantId() == tenantId ? "admin" : membership.myRole());
        item.put("has_pending_upgrade", membership.hasPendingUpgrade());
        item.put("created_at", membership.createdAt());
        item.put("updated_at", membership.updatedAt());
        return item;
    }

    private static Membership membership(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Membership(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("avatar"),
                rs.getObject("owner_id", UUID.class),
                rs.getLong("owner_tenant_id"),
                rs.getString("invite_code"),
                rs.getObject("invite_code_expires_at", OffsetDateTime.class),
                rs.getInt("invite_code_validity_days"),
                rs.getBoolean("require_approval"),
                rs.getBoolean("searchable"),
                rs.getInt("member_limit"),
                rs.getInt("member_count"),
                rs.getInt("share_count"),
                rs.getInt("agent_share_count"),
                rs.getInt("pending_join_count"),
                rs.getBoolean("has_pending_upgrade"),
                rs.getString("my_role"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private static String name(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isBlank()) {
            throw ApiException.badRequest("组织名称不能为空");
        }
        if (value.length() > 255) {
            throw ApiException.badRequest("组织名称过长");
        }
        return value;
    }

    private static String text(String raw, int max) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() > max) {
            throw ApiException.badRequest("内容过长");
        }
        return value.isEmpty() ? null : value;
    }

    private static String avatar(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.length() > 64) {
            throw ApiException.badRequest("头像内容过长");
        }
        return value;
    }

    private static int validity(JsonNode request, int fallback) {
        int days = request.path("invite_code_validity_days").asInt(fallback);
        if (days != 0 && days != 1 && days != 7 && days != 30) {
            throw ApiException.badRequest("邀请码有效期无效");
        }
        return days;
    }

    private static int memberLimit(JsonNode request, int fallback) {
        int limit = request.path("member_limit").asInt(fallback);
        if (limit < 0 || limit > 10000) {
            throw ApiException.badRequest("成员上限无效");
        }
        return limit;
    }

    private static OffsetDateTime expires(OffsetDateTime now, int days) {
        return days == 0 ? null : now.plusDays(days);
    }

    private static String role(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!value.equals("admin") && !value.equals("editor") && !value.equals("viewer")) {
            throw ApiException.badRequest("角色无效");
        }
        return value;
    }

    private static String permission(String raw) {
        String value = raw == null || raw.isBlank() ? "viewer" : raw.trim();
        if (!value.equals("admin") && !value.equals("editor") && !value.equals("viewer")) {
            throw ApiException.badRequest("权限无效");
        }
        return value;
    }

    private static String lesser(String permission, String role) {
        return rank(permission) <= rank(role) ? permission : role;
    }

    private static int rank(String role) {
        return switch (role) {
            case "admin" -> 3;
            case "editor" -> 2;
            case "viewer" -> 1;
            default -> 0;
        };
    }

    private static UUID uuid(String raw, String message) {
        try {
            return UUID.fromString(raw == null ? "" : raw.trim());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest(message);
        }
    }

    private static String newCode() {
        StringBuilder code = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            code.append(CODE[RANDOM.nextInt(CODE.length)]);
        }
        return code.toString();
    }

    private static JsonNode empty() {
        return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    }

    private static void put(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static ApiException forbidden(String message) {
        return new ApiException(1002, HttpStatus.FORBIDDEN, message);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> cast(List<?> rows) {
        return (List<Map<String, Object>>) rows;
    }

    private record RequestRow(UUID id, long tenantId, UUID userId, String type, String requestedRole, String status) {
    }

    private record Membership(
            UUID id,
            String name,
            String description,
            String avatar,
            UUID ownerId,
            long ownerTenantId,
            String inviteCode,
            OffsetDateTime inviteExpiresAt,
            int validityDays,
            boolean requireApproval,
            boolean searchable,
            int memberLimit,
            int memberCount,
            int shareCount,
            int agentShareCount,
            int pendingJoinCount,
            boolean hasPendingUpgrade,
            String myRole,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }
}
