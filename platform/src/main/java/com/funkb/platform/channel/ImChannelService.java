package com.funkb.platform.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.agent.AgentService;
import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.web.ApiException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ImChannelService {

    private static final Set<String> PLATFORMS = Set.of(
            "wecom", "feishu", "lark", "slack", "telegram", "dingtalk", "mattermost", "wechat", "qqbot", "yunzhijia");
    private static final Set<String> MODES = Set.of("webhook", "websocket", "longpoll");
    private static final Set<String> OUTPUTS = Set.of("stream", "full");
    private static final Set<String> LOCALES = Set.of("", "zh-CN", "zh-TW", "en-US", "ja-JP", "ko-KR", "ru-RU");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AgentService agents;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String aiBaseUrl;

    public ImChannelService(JdbcTemplate jdbc, ObjectMapper objectMapper, AgentService agents, AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.agents = agents;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
    }

    public List<Map<String, Object>> list(long tenantId) {
        return jdbc.query(
                """
                SELECT id, tenant_id, agent_id, platform, name, enabled, mode, output_mode, locale, session_mode,
                       knowledge_base_id, credentials::text AS credentials, created_at, updated_at
                FROM im_channels
                WHERE tenant_id = ? AND deleted_at IS NULL
                ORDER BY created_at DESC
                """,
                (rs, rowNum) -> overview(rs.getLong("tenant_id"), read(rs)),
                tenantId);
    }

    public List<Map<String, Object>> listForAgent(long tenantId, String agentId) {
        agents.get(tenantId, agentId);
        return jdbc.query(
                """
                SELECT id, tenant_id, agent_id, platform, name, enabled, mode, output_mode, locale, session_mode,
                       knowledge_base_id, credentials::text AS credentials, created_at, updated_at
                FROM im_channels
                WHERE tenant_id = ? AND agent_id = ? AND deleted_at IS NULL
                ORDER BY created_at DESC
                """,
                (rs, rowNum) -> detail(read(rs)),
                tenantId,
                agentId);
    }

    public Map<String, Object> create(long tenantId, String agentId, JsonNode body) {
        agents.get(tenantId, agentId);
        JsonNode request = body == null ? objectMapper.createObjectNode() : body;
        String platform = request.path("platform").asText("").trim().toLowerCase(Locale.ROOT);
        if (!PLATFORMS.contains(platform)) {
            throw ApiException.badRequest("不支持的 IM 平台");
        }
        UUID id = UUID.randomUUID();
        String name = request.path("name").asText("").trim();
        if (name.isBlank()) {
            name = platform;
        }
        String mode = modeOf(platform, request.path("mode").asText(""));
        String output = oneOf(request.path("output_mode").asText("full"), OUTPUTS, "full", "回复方式无效");
        String locale = localeOf(request.path("locale").asText(""));
        String sessionMode = "thread".equals(request.path("session_mode").asText("user")) ? "thread" : "user";
        UUID knowledgeBaseId = knowledgeBase(tenantId, request.path("knowledge_base_id").asText(""));
        String credentials = writeCredentials(request.get("credentials"));
        jdbc.update(
                """
                INSERT INTO im_channels (
                    id, tenant_id, agent_id, platform, name, enabled, mode, output_mode, locale, session_mode,
                    knowledge_base_id, credentials
                ) VALUES (?, ?, ?, ?, ?, TRUE, ?, ?, ?, ?, ?, ?::jsonb)
                """,
                id,
                tenantId,
                agentId,
                platform,
                name,
                mode,
                output,
                locale,
                sessionMode,
                knowledgeBaseId,
                credentials);
        return detail(require(tenantId, id));
    }

    public Map<String, Object> update(long tenantId, UUID id, JsonNode body) {
        Stored current = require(tenantId, id);
        JsonNode request = body == null ? objectMapper.createObjectNode() : body;
        String agentId = request.has("agent_id") ? request.path("agent_id").asText("").trim() : current.agentId();
        if (agentId.isBlank()) {
            agentId = current.agentId();
        }
        agents.get(tenantId, agentId);
        String name = request.has("name") ? request.path("name").asText("").trim() : current.name();
        if (name.isBlank()) {
            name = current.name();
        }
        String mode = request.has("mode") ? modeOf(current.platform(), request.path("mode").asText("")) : current.mode();
        String output = request.has("output_mode")
                ? oneOf(request.path("output_mode").asText(""), OUTPUTS, current.outputMode(), "回复方式无效")
                : current.outputMode();
        String locale = request.has("locale") ? localeOf(request.path("locale").asText("")) : current.locale();
        String sessionMode = request.has("session_mode")
                ? ("thread".equals(request.path("session_mode").asText("")) ? "thread" : "user")
                : current.sessionMode();
        UUID knowledgeBaseId = request.has("knowledge_base_id")
                ? knowledgeBase(tenantId, request.path("knowledge_base_id").asText(""))
                : current.knowledgeBaseId();
        boolean enabled = request.has("enabled") ? request.path("enabled").asBoolean(current.enabled()) : current.enabled();
        String credentials = request.has("credentials") ? writeCredentials(request.get("credentials")) : current.credentialsJson();
        jdbc.update(
                """
                UPDATE im_channels
                SET agent_id = ?, name = ?, enabled = ?, mode = ?, output_mode = ?, locale = ?, session_mode = ?,
                    knowledge_base_id = ?, credentials = ?::jsonb, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                agentId,
                name,
                enabled,
                mode,
                output,
                locale,
                sessionMode,
                knowledgeBaseId,
                credentials,
                id,
                tenantId);
        return detail(require(tenantId, id));
    }

    public Map<String, Object> toggle(long tenantId, UUID id) {
        Stored current = require(tenantId, id);
        jdbc.update(
                """
                UPDATE im_channels
                SET enabled = NOT enabled, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                id,
                tenantId);
        return detail(require(tenantId, id));
    }

    public void delete(long tenantId, UUID id) {
        int updated = jdbc.update(
                """
                UPDATE im_channels
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                id,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("渠道不存在");
        }
    }

    public Map<String, Object> callback(UUID id, String text, String token, String userName) {
        Stored channel = find(id);
        if (channel == null) {
            throw ApiException.notFound("渠道不存在");
        }
        if (!channel.enabled()) {
            throw new ApiException(1002, HttpStatus.FORBIDDEN, "渠道已停用");
        }
        String expected = credentials(channel).path("outgoing_token").asText("").trim();
        if (!expected.isBlank() && !expected.equals(token == null ? "" : token.trim())) {
            throw new ApiException(1002, HttpStatus.FORBIDDEN, "回调令牌无效");
        }
        String question = text == null ? "" : text.trim();
        if (question.isBlank()) {
            return Map.of("text", "");
        }
        return Map.of("text", answer(channel, question));
    }

    private String answer(Stored channel, String question) {
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("tenant_id", channel.tenantId());
            body.put("query", question);
            body.set("knowledge_base_ids", objectMapper.valueToTree(knowledgeBaseIds(channel)));
            String modelId = chatModelId(channel.tenantId());
            if (!modelId.isBlank()) {
                body.put("chat_model_id", modelId);
            }
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/rag/chat/stream"))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<java.io.InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return "暂时无法回答，请稍后再试。";
            }
            StringBuilder text = new StringBuilder();
            List<String> sources = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    JsonNode event = objectMapper.readTree(line.substring(5).trim());
                    String type = event.path("response_type").asText("");
                    if ("answer".equals(type)) {
                        text.append(event.path("content").asText(""));
                    } else if ("references".equals(type) && event.path("knowledge_references").isArray()) {
                        event.path("knowledge_references").forEach(item -> {
                            String title = item.path("knowledge_title").asText("");
                            String citation = "- " + title;
                            if (!title.isBlank() && !sources.contains(citation)) {
                                sources.add(citation);
                            }
                        });
                    }
                }
            }
            if (!sources.isEmpty()) {
                text.append("\n\n引用：\n").append(String.join("\n", sources));
            }
            String value = text.toString().strip();
            return value.isBlank() ? "没有找到可以回答的内容。" : value;
        } catch (Exception ex) {
            return "暂时无法回答，请稍后再试。";
        }
    }

    private List<String> knowledgeBaseIds(Stored channel) {
        if (channel.knowledgeBaseId() != null) {
            return List.of(channel.knowledgeBaseId().toString());
        }
        return jdbc.query(
                """
                SELECT id::text
                FROM knowledge_bases
                WHERE tenant_id = ? AND deleted_at IS NULL AND type = 'document'
                ORDER BY created_at
                """,
                (rs, rowNum) -> rs.getString(1),
                channel.tenantId());
    }

    private String chatModelId(long tenantId) {
        List<String> ids = jdbc.query(
                """
                SELECT id::text
                FROM models
                WHERE tenant_id = ? AND type = 'KnowledgeQA' AND deleted_at IS NULL
                ORDER BY is_default DESC, created_at
                LIMIT 1
                """,
                (rs, rowNum) -> rs.getString(1),
                tenantId);
        return ids.isEmpty() ? "" : ids.get(0);
    }

    private Stored require(long tenantId, UUID id) {
        Stored stored = find(id);
        if (stored == null || stored.tenantId() != tenantId) {
            throw ApiException.notFound("渠道不存在");
        }
        return stored;
    }

    private Stored find(UUID id) {
        List<Stored> rows = jdbc.query(
                """
                SELECT id, tenant_id, agent_id, platform, name, enabled, mode, output_mode, locale, session_mode,
                       knowledge_base_id, credentials::text AS credentials, created_at, updated_at
                FROM im_channels
                WHERE id = ? AND deleted_at IS NULL
                """,
                (rs, rowNum) -> read(rs),
                id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Stored read(java.sql.ResultSet rs) throws java.sql.SQLException {
        String knowledgeBaseId = rs.getString("knowledge_base_id");
        return new Stored(
                UUID.fromString(rs.getString("id")),
                rs.getLong("tenant_id"),
                rs.getString("agent_id"),
                rs.getString("platform"),
                rs.getString("name"),
                rs.getBoolean("enabled"),
                rs.getString("mode"),
                rs.getString("output_mode"),
                rs.getString("locale"),
                rs.getString("session_mode"),
                knowledgeBaseId == null ? null : UUID.fromString(knowledgeBaseId),
                rs.getString("credentials"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private Map<String, Object> detail(Stored stored) {
        Map<String, Object> view = base(stored);
        view.put("credentials", readCredentials(stored.credentialsJson()));
        return view;
    }

    private Map<String, Object> overview(long tenantId, Stored stored) {
        Map<String, Object> view = base(stored);
        view.put("agent_name", agentName(tenantId, stored.agentId()));
        view.put("bot_identity", botIdentity(stored));
        return view;
    }

    private Map<String, Object> base(Stored stored) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", stored.id().toString());
        view.put("tenant_id", stored.tenantId());
        view.put("agent_id", stored.agentId());
        view.put("platform", stored.platform());
        view.put("name", stored.name());
        view.put("enabled", stored.enabled());
        view.put("mode", stored.mode());
        view.put("output_mode", stored.outputMode());
        view.put("locale", stored.locale());
        view.put("session_mode", stored.sessionMode());
        view.put("knowledge_base_id", stored.knowledgeBaseId() == null ? "" : stored.knowledgeBaseId().toString());
        view.put("created_at", stored.createdAt());
        view.put("updated_at", stored.updatedAt());
        return view;
    }

    private String agentName(long tenantId, String agentId) {
        if (AgentService.QUICK_ANSWER_ID.equals(agentId)) {
            return "快速问答";
        }
        if (AgentService.SMART_REASONING_ID.equals(agentId)) {
            return "智能推理";
        }
        List<String> names = jdbc.query(
                "SELECT name FROM agents WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                (rs, rowNum) -> rs.getString("name"),
                tenantId,
                agentId);
        return names.isEmpty() ? "" : names.get(0);
    }

    private String botIdentity(Stored stored) {
        JsonNode credentials = credentials(stored);
        String userId = credentials.path("bot_user_id").asText("").trim();
        if (!userId.isBlank()) {
            return userId;
        }
        return credentials.path("site_url").asText("").trim();
    }

    private JsonNode credentials(Stored stored) {
        try {
            return objectMapper.readTree(stored.credentialsJson() == null ? "{}" : stored.credentialsJson());
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private Map<String, Object> readCredentials(String json) {
        try {
            return objectMapper.readValue(json == null ? "{}" : json, Map.class);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private String writeCredentials(JsonNode node) {
        try {
            if (node == null || node.isNull() || !node.isObject()) {
                return "{}";
            }
            return objectMapper.writeValueAsString(node);
        } catch (Exception ex) {
            throw ApiException.badRequest("凭证格式无效");
        }
    }

    private UUID knowledgeBase(long tenantId, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        UUID id;
        try {
            id = UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("知识库不存在");
        }
        Long found = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_bases WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                Long.class,
                id,
                tenantId);
        if (found == null || found == 0) {
            throw ApiException.badRequest("知识库不存在");
        }
        return id;
    }

    private static String modeOf(String platform, String requested) {
        if ("wechat".equals(platform)) {
            return "longpoll";
        }
        if (requested == null || requested.isBlank()) {
            return "mattermost".equals(platform) || "yunzhijia".equals(platform) ? "webhook" : "websocket";
        }
        if (!MODES.contains(requested)) {
            throw ApiException.badRequest("连接方式无效");
        }
        return requested;
    }

    private static String oneOf(String value, Set<String> allowed, String fallback, String message) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        if (!allowed.contains(value)) {
            throw ApiException.badRequest(message);
        }
        return value;
    }

    private static String localeOf(String value) {
        String locale = value == null ? "" : value.trim();
        if (!LOCALES.contains(locale)) {
            throw ApiException.badRequest("回复语言无效");
        }
        return locale;
    }

    private record Stored(
            UUID id,
            long tenantId,
            String agentId,
            String platform,
            String name,
            boolean enabled,
            String mode,
            String outputMode,
            String locale,
            String sessionMode,
            UUID knowledgeBaseId,
            String credentialsJson,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }
}
