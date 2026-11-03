package com.funkb.platform.web;

import com.funkb.platform.audit.AuditService;
import com.funkb.platform.auth.AuthService;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.task.RuntimeQueueService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class OpsController {

    private final RuntimeQueueService queues;
    private final AuditService audit;
    private final AuthService auth;

    public OpsController(RuntimeQueueService queues, AuditService audit, AuthService auth) {
        this.queues = queues;
        this.audit = audit;
        this.auth = auth;
    }

    @GetMapping("/system/admin/runtime/queues")
    public Map<String, Object> runtimeQueues(HttpServletRequest request) {
        requireAdmin(request);
        return queues.snapshot();
    }

    @GetMapping("/system/admin/runtime/queues/{queue}/tasks")
    public Map<String, Object> runtimeTasks(
            @PathVariable("queue") String queue,
            @RequestParam(value = "state", required = false) String state,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "page_size", required = false) Integer pageSize,
            HttpServletRequest request) {
        requireAdmin(request);
        return queues.tasks(queue, state, cursor, pageSize == null ? 20 : pageSize);
    }

    @PostMapping("/system/admin/runtime/queues/{queue}/tasks/{taskId}/actions/{action}")
    public Map<String, Object> runtimeTaskAction(
            @PathVariable("queue") String queue,
            @PathVariable("taskId") String taskId,
            @PathVariable("action") String action,
            HttpServletRequest request) {
        CurrentUser current = requireAdmin(request);
        queues.act(current, queue, taskId, action, request.getRequestURI());
        return Map.of("success", true);
    }

    @DeleteMapping("/system/admin/runtime/queues/{queue}/archived")
    public Map<String, Object> purgeArchived(@PathVariable("queue") String queue, HttpServletRequest request) {
        CurrentUser current = requireAdmin(request);
        int deleted = queues.purgeArchived(current, queue, request.getRequestURI());
        return Map.of("success", true, "deleted", deleted);
    }

    @GetMapping("/system/admin/audit-log")
    public Map<String, Object> systemAudit(
            @RequestParam(value = "after_id", required = false) Long afterId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "action", required = false) String action,
            @RequestParam(value = "outcome", required = false) String outcome,
            HttpServletRequest request) {
        requireAdmin(request);
        return audit.listSystem(afterId, limit, action, outcome);
    }

    @GetMapping("/knowledge-bases/{id}/activity")
    public Map<String, Object> knowledgeActivity(
            @PathVariable("id") String id,
            @RequestParam(value = "after_id", required = false) Long afterId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "action", required = false) String action,
            @RequestParam(value = "outcome", required = false) String outcome,
            @RequestParam(value = "actor", required = false) String actor,
            HttpServletRequest request) {
        UUID knowledgeBaseId;
        try {
            knowledgeBaseId = UUID.fromString(id);
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("知识库标识无效");
        }
        return audit.listKnowledgeBase(
                AuthContext.tenantId(request), knowledgeBaseId, afterId, limit, action, outcome, actor);
    }

    private CurrentUser requireAdmin(HttpServletRequest request) {
        CurrentUser current = AuthContext.require(request);
        if (!auth.isSystemAdmin(current.id())) {
            throw ApiException.forbidden("需要系统管理员");
        }
        return current;
    }
}
