package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.channel.EmbedChannelService;
import com.funkb.platform.channel.EmbedChannelService.ChannelWrite;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.funkb.platform.knowledge.GalleryService;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class EmbedController {

    private final EmbedChannelService embeds;

    public EmbedController(EmbedChannelService embeds) {
        this.embeds = embeds;
    }

    @GetMapping("/api/v1/embed-channels")
    public Map<String, Object> list(HttpServletRequest request) {
        return ok(embeds.list(AuthContext.tenantId(request), null));
    }

    @GetMapping("/api/v1/agents/{agentId}/embed-channels")
    public Map<String, Object> listForAgent(@PathVariable("agentId") String agentId, HttpServletRequest request) {
        return ok(embeds.list(AuthContext.tenantId(request), agentId));
    }

    @PostMapping("/api/v1/agents/{agentId}/embed-channels")
    public Map<String, Object> create(
            @PathVariable("agentId") String agentId,
            @RequestBody(required = false) ChannelWrite body,
            HttpServletRequest request) {
        CurrentUser user = AuthContext.require(request);
        return ok(embeds.create(user, agentId, body));
    }

    @GetMapping("/api/v1/embed-channels/{channelId}")
    public Map<String, Object> get(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        return ok(embeds.get(AuthContext.tenantId(request), parse(channelId)));
    }

    @PutMapping("/api/v1/embed-channels/{channelId}")
    public Map<String, Object> update(
            @PathVariable("channelId") String channelId,
            @RequestBody ChannelWrite body,
            HttpServletRequest request) {
        return ok(embeds.update(AuthContext.tenantId(request), parse(channelId), body));
    }

    @DeleteMapping("/api/v1/embed-channels/{channelId}")
    public Map<String, Object> delete(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        embeds.delete(AuthContext.tenantId(request), parse(channelId));
        return Map.of("success", true);
    }

    @PostMapping("/api/v1/embed-channels/{channelId}/rotate-token")
    public Map<String, Object> rotate(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        return ok(embeds.rotate(AuthContext.tenantId(request), parse(channelId)));
    }

    @GetMapping("/api/v1/embed-channels/{channelId}/stats")
    public Map<String, Object> stats(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        return ok(embeds.stats(AuthContext.tenantId(request), parse(channelId)));
    }

    @PostMapping("/api/v1/embed-channels/{channelId}/preview-session")
    public Map<String, Object> preview(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        return ok(embeds.previewSession(AuthContext.tenantId(request), parse(channelId)));
    }

    @PostMapping("/api/v1/embed/{channelId}/exchange")
    public Map<String, Object> exchange(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        return ok(embeds.exchange(channelId, request));
    }

    @GetMapping("/api/v1/embed/{channelId}/files")
    public ResponseEntity<byte[]> files(
            @PathVariable("channelId") String channelId,
            @RequestParam("file_path") String filePath,
            HttpServletRequest request) {
        GalleryService.StoredFile file = embeds.readFile(channelId, filePath, request);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.mediaType()))
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Disposition", "inline")
                .body(file.bytes());
    }

    @GetMapping("/api/v1/embed/{channelId}/config")
    public Map<String, Object> config(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        return ok(embeds.config(channelId, request));
    }

    @PostMapping("/api/v1/embed/{channelId}/sessions")
    public Map<String, Object> session(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        return ok(embeds.createSession(channelId, request));
    }

    @GetMapping("/api/v1/embed/{channelId}/messages/{sessionId}/load")
    public Map<String, Object> messages(
            @PathVariable("channelId") String channelId,
            @PathVariable("sessionId") String sessionId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "before_time", required = false) String beforeTime,
            HttpServletRequest request) {
        return ok(embeds.messages(channelId, sessionId, limit, beforeTime, request));
    }

    @GetMapping("/api/v1/embed/{channelId}/suggested-questions")
    public Map<String, Object> suggested(@PathVariable("channelId") String channelId, HttpServletRequest request) {
        embeds.config(channelId, request);
        return ok(embeds.suggestedQuestions());
    }

    @PostMapping("/api/v1/embed/{channelId}/sessions/{sessionId}/events")
    public Map<String, Object> events(
            @PathVariable("channelId") String channelId,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request) {
        embeds.messages(channelId, sessionId, 1, null, request);
        return Map.of("success", true);
    }

    @PostMapping("/api/v1/embed/{channelId}/knowledge-chat/{sessionId}")
    public SseEmitter chat(
            @PathVariable("channelId") String channelId,
            @PathVariable("sessionId") String sessionId,
            @RequestBody JsonNode body,
            HttpServletRequest request,
            HttpServletResponse response) {
        if (body instanceof com.fasterxml.jackson.databind.node.ObjectNode object && !object.hasNonNull("session_id")) {
            object.put("session_id", sessionId);
        }
        return embeds.chat(channelId, body, request, response);
    }

    private static Map<String, Object> ok(Object data) {
        return Map.of("success", true, "data", data);
    }

    private static UUID parse(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound("嵌入页不存在");
        }
    }
}
