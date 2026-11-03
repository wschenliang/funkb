package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.session.ChatService;
import com.funkb.platform.session.ChatService.ChatRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping("/agent-chat/{sessionId}")
    public SseEmitter agentChat(
            @PathVariable("sessionId") String sessionId,
            @RequestBody ChatRequest request,
            HttpServletRequest http,
            HttpServletResponse response) {
        return chatService.agentStream(AuthContext.require(http), Ids.parse(sessionId), request, response);
    }

    @PostMapping("/knowledge-chat/{sessionId}")
    public SseEmitter chat(
            @PathVariable("sessionId") String sessionId,
            @RequestBody ChatRequest request,
            HttpServletRequest http,
            HttpServletResponse response) {
        return chatService.stream(AuthContext.require(http), Ids.parse(sessionId), request, response);
    }

    @GetMapping("/sessions/continue-stream/{sessionId}")
    public SseEmitter continueStream(
            @PathVariable("sessionId") String sessionId,
            @RequestParam("message_id") String messageId,
            @RequestParam(value = "resume_pending_id", required = false) String resumePendingId,
            HttpServletRequest http,
            HttpServletResponse response) {
        return chatService.continueStream(
                AuthContext.require(http), Ids.parse(sessionId), Ids.parse(messageId), resumePendingId, response);
    }

    @PostMapping("/agent/tool-approvals/{pendingId}")
    public Map<String, Object> approve(
            @PathVariable("pendingId") String pendingId,
            @RequestBody ApprovalDecision request,
            HttpServletRequest http) {
        return chatService.decideApproval(
                AuthContext.require(http),
                pendingId,
                request == null ? null : request.decision(),
                request == null ? null : request.modifiedArgs(),
                request == null ? null : request.reason(),
                request == null ? null : request.allowInSession());
    }

    @PostMapping("/knowledge-search")
    public Map<String, Object> search(@RequestBody SearchRequest request, HttpServletRequest http) {
        if (request == null || request.query() == null || request.query().isBlank()) {
            throw ApiException.badRequest("检索内容不能为空");
        }
        List<String> knowledgeBaseIds = request.knowledgeBaseIds();
        if ((knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()) && request.knowledgeBaseId() != null) {
            knowledgeBaseIds = List.of(request.knowledgeBaseId());
        }
        if (knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()) {
            throw ApiException.badRequest("请选择知识库");
        }
        return Map.of(
                "success",
                true,
                "data",
                chatService.search(AuthContext.tenantId(http), request.query().strip(), knowledgeBaseIds, request.matchCount()));
    }

    @PostMapping("/sessions/{sessionId}/stop")
    public Map<String, Object> stop(
            @PathVariable("sessionId") String sessionId,
            @RequestBody StopRequest request,
            HttpServletRequest http) {
        if (request == null || request.messageId() == null || request.messageId().isBlank()) {
            throw ApiException.badRequest("缺少 message_id");
        }
        chatService.stop(AuthContext.require(http), Ids.parse(sessionId), Ids.parse(request.messageId()));
        return Map.of("success", true);
    }

    public record StopRequest(String messageId) {
    }

    public record ApprovalDecision(String decision, JsonNode modifiedArgs, String reason, Boolean allowInSession) {
    }

    public record SearchRequest(String query, String knowledgeBaseId, List<String> knowledgeBaseIds, Integer matchCount) {
    }
}
