package com.funkb.platform.web;

import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.session.ChatService;
import com.funkb.platform.session.SessionService;
import com.funkb.platform.session.SessionService.PageResult;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class SessionController {

    private final SessionService sessionService;
    private final ChatService chatService;

    public SessionController(SessionService sessionService, ChatService chatService) {
        this.sessionService = sessionService;
        this.chatService = chatService;
    }

    @PostMapping("/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody(required = false) SessionWrite request, HttpServletRequest http) {
        CurrentUser current = AuthContext.require(http);
        SessionWrite body = request == null ? new SessionWrite(null, null) : request;
        return Map.of("success", true, "data", sessionService.create(current, body.title(), body.description()));
    }

    @GetMapping("/sessions")
    public Map<String, Object> list(
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "page_size", required = false) Integer pageSize,
            @RequestParam(value = "source", required = false) String source,
            @RequestParam(value = "kind", required = false) String kind,
            HttpServletRequest request) {
        PageResult result = sessionService.list(AuthContext.require(request), page, pageSize, source, kind);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", result.data());
        body.put("total", result.total());
        body.put("page", result.page());
        body.put("page_size", result.pageSize());
        return body;
    }

    @GetMapping("/sessions/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", sessionService.get(AuthContext.require(request), Ids.parse(id)));
    }

    @PutMapping("/sessions/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody SessionWrite request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("标题不能为空");
        }
        return Map.of(
                "success",
                true,
                "data",
                sessionService.update(AuthContext.require(http), Ids.parse(id), request.title(), request.description()));
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        sessionService.delete(AuthContext.require(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @GetMapping("/sessions/{id}/background-work")
    public Map<String, Object> backgroundWork(@PathVariable("id") String id, HttpServletRequest request) {
        sessionService.get(AuthContext.require(request), Ids.parse(id));
        return Map.of("success", true, "data", List.of());
    }

    @PostMapping("/sessions/{id}/pin")
    public Map<String, Object> pin(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", sessionService.setPinned(AuthContext.require(request), Ids.parse(id), true));
    }

    @DeleteMapping("/sessions/{id}/pin")
    public Map<String, Object> unpin(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", sessionService.setPinned(AuthContext.require(request), Ids.parse(id), false));
    }

    @DeleteMapping("/sessions/{id}/messages")
    public Map<String, Object> clearMessages(@PathVariable("id") String id, HttpServletRequest request) {
        sessionService.clearMessages(AuthContext.require(request), Ids.parse(id));
        return Map.of("success", true);
    }

    @PostMapping("/sessions/{id}/rewind")
    public Map<String, Object> rewind(
            @PathVariable("id") String id, @RequestBody MessagePoint request, HttpServletRequest http) {
        UUID sessionId = Ids.parse(id);
        if (request == null || request.messageId() == null || request.messageId().isBlank()) {
            throw ApiException.badRequest("缺少 message_id");
        }
        CurrentUser user = AuthContext.require(http);
        return Map.of(
                "success",
                true,
                "data",
                sessionService.rewind(user, sessionId, Ids.parse(request.messageId()), chatService.isGenerating(sessionId)));
    }

    @PostMapping("/sessions/{id}/fork")
    public Map<String, Object> fork(
            @PathVariable("id") String id, @RequestBody ForkRequest request, HttpServletRequest http) {
        UUID sessionId = Ids.parse(id);
        if (request == null || request.messageId() == null || request.messageId().isBlank()) {
            throw ApiException.badRequest("缺少 message_id");
        }
        CurrentUser user = AuthContext.require(http);
        return Map.of(
                "success",
                true,
                "data",
                sessionService.fork(
                        user,
                        sessionId,
                        Ids.parse(request.messageId()),
                        request.title(),
                        chatService.isGenerating(sessionId)));
    }

    @PostMapping("/sessions/{id}/generate_title")
    public Map<String, Object> generateTitle(
            @PathVariable("id") String id, @RequestBody(required = false) TitleRequest request, HttpServletRequest http) {
        CurrentUser user = AuthContext.require(http);
        UUID sessionId = Ids.parse(id);
        String query = request == null ? null : request.queryText();
        if (query == null || query.isBlank()) {
            query = sessionService.latestUserContent(user, sessionId);
        }
        String title = chatService.generateTitle(user, sessionId, query, null);
        return Map.of("success", true, "data", title);
    }

    @DeleteMapping("/messages/{sessionId}/{id}")
    public Map<String, Object> deleteMessage(
            @PathVariable("sessionId") String sessionId, @PathVariable("id") String id, HttpServletRequest request) {
        sessionService.deleteMessage(AuthContext.require(request), Ids.parse(sessionId), Ids.parse(id));
        return Map.of("success", true, "message", "消息已删除");
    }

    @GetMapping("/messages/{sessionId}/load")
    public Map<String, Object> loadMessages(
            @PathVariable("sessionId") String sessionId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "before_time", required = false) String beforeTime,
            HttpServletRequest request) {
        return Map.of(
                "success",
                true,
                "data",
                sessionService.loadMessages(AuthContext.require(request), Ids.parse(sessionId), limit, beforeTime));
    }

    public record SessionWrite(String title, String description) {
    }

    public record MessagePoint(String messageId) {
    }

    public record ForkRequest(String messageId, String title) {
    }

    public record TitleRequest(List<TitleMessage> messages) {
        String queryText() {
            if (messages == null || messages.isEmpty()) {
                return null;
            }
            for (int i = messages.size() - 1; i >= 0; i--) {
                TitleMessage message = messages.get(i);
                if (message != null && message.content() != null && !message.content().isBlank()) {
                    return message.content();
                }
            }
            return null;
        }
    }

    public record TitleMessage(String role, String content) {
    }
}
