package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.org.OrganizationService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class OrganizationController {

    private final OrganizationService organizations;

    public OrganizationController(OrganizationService organizations) {
        this.organizations = organizations;
    }

    @GetMapping("/organizations")
    public Map<String, Object> list(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", organizations.list(current.id(), AuthContext.tenantId(request)));
    }

    @PostMapping("/organizations")
    public Map<String, Object> create(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", organizations.create(current.id(), AuthContext.tenantId(request), body));
    }

    @GetMapping("/organizations/search")
    public Map<String, Object> search(
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        List<Map<String, Object>> items = organizations.search(current.id(), AuthContext.tenantId(request), query, limit);
        return Map.of("success", true, "data", items, "total", items.size());
    }

    @GetMapping("/organizations/preview/{code}")
    public Map<String, Object> preview(@PathVariable("code") String code, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", organizations.preview(current.id(), AuthContext.tenantId(request), code));
    }

    @PostMapping("/organizations/join")
    public Map<String, Object> join(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        String code = body == null ? "" : body.path("invite_code").asText("");
        return Map.of("success", true, "data", organizations.joinByCode(current.id(), AuthContext.tenantId(request), code));
    }

    @PostMapping("/organizations/join-request")
    public Map<String, Object> joinRequest(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", organizations.submitJoinRequest(current.id(), AuthContext.tenantId(request), body));
    }

    @PostMapping("/organizations/join-by-id")
    public Map<String, Object> joinById(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", organizations.joinById(current.id(), AuthContext.tenantId(request), body));
    }

    @GetMapping("/organizations/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", organizations.get(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PutMapping("/organizations/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.update(current.id(), AuthContext.tenantId(request), Ids.parse(id), body));
    }

    @DeleteMapping("/organizations/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.delete(current.id(), AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @PostMapping("/organizations/{id}/leave")
    public Map<String, Object> leave(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.leave(current.id(), AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @PostMapping("/organizations/{id}/invite-code")
    public Map<String, Object> inviteCode(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.refreshInviteCode(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @GetMapping("/organizations/{id}/members")
    public Map<String, Object> members(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", organizations.members(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PutMapping("/organizations/{id}/members/{tenantId}")
    public Map<String, Object> updateMember(
            @PathVariable("id") String id,
            @PathVariable("tenantId") long memberTenantId,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.updateMemberRole(
                current.id(),
                AuthContext.tenantId(request),
                Ids.parse(id),
                memberTenantId,
                body == null ? "" : body.path("role").asText(""));
        return Map.of("success", true);
    }

    @DeleteMapping("/organizations/{id}/members/{tenantId}")
    public Map<String, Object> removeMember(
            @PathVariable("id") String id, @PathVariable("tenantId") long memberTenantId, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.removeMember(current.id(), AuthContext.tenantId(request), Ids.parse(id), memberTenantId);
        return Map.of("success", true);
    }

    @GetMapping("/organizations/{id}/join-requests")
    public Map<String, Object> joinRequests(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.listJoinRequests(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PutMapping("/organizations/{id}/join-requests/{requestId}/review")
    public Map<String, Object> reviewJoinRequest(
            @PathVariable("id") String id,
            @PathVariable("requestId") String requestId,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.reviewJoinRequest(
                        current.id(), AuthContext.tenantId(request), Ids.parse(id), Ids.parse(requestId), body));
    }

    @PostMapping("/organizations/{id}/request-upgrade")
    public Map<String, Object> requestUpgrade(
            @PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.requestUpgrade(current.id(), AuthContext.tenantId(request), Ids.parse(id), body));
    }

    @GetMapping("/organizations/{id}/shares")
    public Map<String, Object> shares(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success", true, "data", organizations.organizationShares(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @GetMapping("/organizations/{id}/shared-knowledge-bases")
    public Map<String, Object> sharedKnowledgeBases(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.sharedKnowledgeBases(current.id(), AuthContext.tenantId(request), Ids.parse(id), true));
    }

    @GetMapping("/organizations/{id}/shared-agents")
    public Map<String, Object> sharedAgents(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.sharedAgents(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @GetMapping("/organizations/{id}/agent-shares")
    public Map<String, Object> agentShares(@PathVariable("id") String id, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.organizationAgentShares(current.id(), AuthContext.tenantId(request), Ids.parse(id)));
    }

    @GetMapping("/organizations/{id}/search-tenants")
    public Map<String, Object> searchTenants(
            @PathVariable("id") String id, @RequestParam(name = "q", required = false) String query, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.searchTenants(current.id(), AuthContext.tenantId(request), Ids.parse(id), query));
    }

    @PostMapping("/organizations/{id}/invite")
    public Map<String, Object> invite(
            @PathVariable("id") String id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.invite(current.id(), AuthContext.tenantId(request), Ids.parse(id), body);
        return Map.of("success", true);
    }

    @GetMapping("/shared-knowledge-bases")
    public Map<String, Object> sharedToMe(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.sharedKnowledgeBases(current.id(), AuthContext.tenantId(request), null, false));
    }

    @GetMapping("/shared-agents")
    public Map<String, Object> sharedAgentsToMe(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of("success", true, "data", organizations.sharedAgents(current.id(), AuthContext.tenantId(request), null));
    }

    @PostMapping("/shared-agents/disabled")
    public Map<String, Object> sharedAgentDisabled(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.setSharedAgentDisabled(
                current.id(),
                body == null ? "" : body.path("agent_id").asText(""),
                body != null && body.path("disabled").asBoolean(false));
        return Map.of("success", true);
    }

    @PostMapping("/agents/{agentId}/shares")
    public Map<String, Object> shareAgent(
            @PathVariable("agentId") String agentId, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success", true, "data", organizations.shareAgent(current.id(), AuthContext.tenantId(request), agentId, body));
    }

    @GetMapping("/agents/{agentId}/shares")
    public Map<String, Object> agentShareList(@PathVariable("agentId") String agentId, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success", true, "data", organizations.listAgentShares(current.id(), AuthContext.tenantId(request), agentId));
    }

    @PutMapping("/agents/{agentId}/shares/{shareId}")
    public Map<String, Object> updateAgentShare(
            @PathVariable("agentId") String agentId,
            @PathVariable("shareId") String shareId,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.updateAgentShare(
                current.id(),
                AuthContext.tenantId(request),
                agentId,
                Ids.parse(shareId),
                body == null ? "" : body.path("permission").asText(""));
        return Map.of("success", true);
    }

    @DeleteMapping("/agents/{agentId}/shares/{shareId}")
    public Map<String, Object> removeAgentShare(
            @PathVariable("agentId") String agentId, @PathVariable("shareId") String shareId, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.removeAgentShare(current.id(), AuthContext.tenantId(request), agentId, Ids.parse(shareId));
        return Map.of("success", true);
    }

    @PostMapping("/knowledge-bases/{kbId}/shares")
    public Map<String, Object> share(
            @PathVariable("kbId") String kbId, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.shareKnowledgeBase(current.id(), AuthContext.tenantId(request), Ids.parse(kbId), body));
    }

    @GetMapping("/knowledge-bases/{kbId}/shares")
    public Map<String, Object> knowledgeShares(@PathVariable("kbId") String kbId, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        return Map.of(
                "success",
                true,
                "data",
                organizations.listKnowledgeShares(current.id(), AuthContext.tenantId(request), Ids.parse(kbId)));
    }

    @PutMapping("/knowledge-bases/{kbId}/shares/{shareId}")
    public Map<String, Object> updateShare(
            @PathVariable("kbId") String kbId,
            @PathVariable("shareId") String shareId,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.updateShare(
                current.id(),
                AuthContext.tenantId(request),
                Ids.parse(kbId),
                Ids.parse(shareId),
                body == null ? "" : body.path("permission").asText(""));
        return Map.of("success", true);
    }

    @DeleteMapping("/knowledge-bases/{kbId}/shares/{shareId}")
    public Map<String, Object> removeShare(
            @PathVariable("kbId") String kbId, @PathVariable("shareId") String shareId, HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        organizations.removeShare(current.id(), AuthContext.tenantId(request), Ids.parse(kbId), Ids.parse(shareId));
        return Map.of("success", true);
    }
}
