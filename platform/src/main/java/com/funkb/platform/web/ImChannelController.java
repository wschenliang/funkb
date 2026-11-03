package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.funkb.platform.channel.ImChannelService;
import jakarta.servlet.http.HttpServletRequest;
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
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class ImChannelController {

    private final ImChannelService channels;
    private final ObjectMapper objectMapper;

    public ImChannelController(ImChannelService channels, ObjectMapper objectMapper) {
        this.channels = channels;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/im-channels")
    public Map<String, Object> list(HttpServletRequest request) {
        return Map.of("success", true, "data", channels.list(AuthContext.tenantId(request)));
    }

    @PutMapping("/im-channels/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        return Map.of("success", true, "data", channels.update(AuthContext.tenantId(request), parse(id), body));
    }

    @PostMapping("/im-channels/{id}/toggle")
    public Map<String, Object> toggle(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", channels.toggle(AuthContext.tenantId(request), parse(id)));
    }

    @DeleteMapping("/im-channels/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        channels.delete(AuthContext.tenantId(request), parse(id));
        return Map.of("success", true);
    }

    @RequestMapping(value = "/im/callback/{id}", method = {org.springframework.web.bind.annotation.RequestMethod.GET, org.springframework.web.bind.annotation.RequestMethod.POST})
    public ResponseEntity<Map<String, Object>> callback(@PathVariable("id") String id, HttpServletRequest request) throws Exception {
        if ("GET".equalsIgnoreCase(request.getMethod())) {
            channels.callback(parse(id), "", request.getParameter("token"), "");
            return ResponseEntity.ok(Map.of("success", true));
        }
        String text;
        String token;
        String userName;
        String contentType = request.getContentType();
        if (contentType != null && contentType.contains(MediaType.APPLICATION_JSON_VALUE)) {
            JsonNode body = objectMapper.readTree(request.getInputStream());
            text = body.path("text").asText(body.path("message").asText(""));
            token = body.path("token").asText("");
            userName = body.path("user_name").asText("");
        } else {
            text = request.getParameter("text");
            token = request.getParameter("token");
            userName = request.getParameter("user_name");
        }
        return ResponseEntity.ok(channels.callback(parse(id), text, token, userName));
    }

    private static UUID parse(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound("渠道不存在");
        }
    }
}
