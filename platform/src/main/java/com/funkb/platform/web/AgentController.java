package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.agent.AgentService;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.channel.ImChannelService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/agents")
public class AgentController {

    private final AgentService agents;
    private final ImChannelService imChannels;

    public AgentController(AgentService agents, ImChannelService imChannels) {
        this.agents = agents;
        this.imChannels = imChannels;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", agents.list(AuthContext.tenantId(request)));
        body.put("disabled_own_agent_ids", List.of());
        return body;
    }

    @GetMapping("/placeholders")
    public Map<String, Object> placeholders() {
        return Map.of("success", true, "data", agents.placeholders());
    }

    @GetMapping("/type-presets")
    public Map<String, Object> typePresets() {
        return Map.of("success", true, "data", agents.typePresets());
    }

    @GetMapping("/tools")
    public Map<String, Object> tools() {
        return Map.of("success", true, "data", agents.tools());
    }

    @GetMapping("/{id}/suggested-questions")
    public Map<String, Object> suggestedQuestions(@PathVariable("id") String id, HttpServletRequest request) {
        agents.get(AuthContext.tenantId(request), id);
        return Map.of("success", true, "data", Map.of("questions", List.of()));
    }

    @GetMapping("/{id}/im-channels")
    public Map<String, Object> channels(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", imChannels.listForAgent(AuthContext.tenantId(request), id));
    }

    @PostMapping("/{id}/im-channels")
    public Map<String, Object> createChannel(
            @PathVariable("id") String id,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        return Map.of("success", true, "data", imChannels.create(AuthContext.tenantId(request), id, body));
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody AgentWrite request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("智能体名称不能为空");
        }
        CurrentUser user = AuthContext.require(http);
        return Map.of(
                "success",
                true,
                "data",
                agents.create(user, request.name(), request.description(), request.avatar(), request.config()));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody AgentWrite request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("智能体名称不能为空");
        }
        return Map.of(
                "success",
                true,
                "data",
                agents.update(
                        AuthContext.require(http),
                        id,
                        request.name(),
                        request.description(),
                        request.avatar(),
                        request.config()));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        agents.delete(AuthContext.tenantId(request), id);
        return Map.of("success", true);
    }

    @PostMapping("/{id}/copy")
    public Map<String, Object> copy(@PathVariable("id") String id, HttpServletRequest http) {
        return Map.of("success", true, "data", agents.copy(AuthContext.require(http), id));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", agents.get(AuthContext.tenantId(request), id));
    }

    public record AgentWrite(String name, String description, String avatar, JsonNode config) {
    }
}
