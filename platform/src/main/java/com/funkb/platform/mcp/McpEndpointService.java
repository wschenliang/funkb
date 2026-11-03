package com.funkb.platform.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.session.ChatService;
import com.funkb.platform.web.ApiException;
import com.funkb.platform.web.Ids;
import com.funkb.platform.wiki.WikiPageService;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class McpEndpointService {

    private static final List<ToolDef> CATALOG = List.of(
            new ToolDef("list_knowledge_bases", "retrieve", false),
            new ToolDef("search_knowledge", "retrieve", false),
            new ToolDef("grep_chunks", "retrieve", false),
            new ToolDef("list_documents", "retrieve", false),
            new ToolDef("read_document", "retrieve", false),
            new ToolDef("ask", "chat", false),
            new ToolDef("wiki_search", "wiki", false),
            new ToolDef("wiki_read_page", "wiki", false),
            new ToolDef("wiki_index", "wiki", false),
            new ToolDef("add_document", "ingest", true),
            new ToolDef("update_document", "ingest", true),
            new ToolDef("delete_document", "ingest", true));

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final ChatService chatService;
    private final WikiPageService wikiPages;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String aiBaseUrl;
    private final SecureRandom random = new SecureRandom();

    public McpEndpointService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            StringRedisTemplate redis,
            ChatService chatService,
            WikiPageService wikiPages,
            AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.chatService = chatService;
        this.wikiPages = wikiPages;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
    }

    public Map<String, Object> catalog() {
        List<String> defaults = CATALOG.stream().filter(tool -> !tool.destructive()).map(ToolDef::name).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("groups", List.of("retrieve", "chat", "wiki", "ingest"));
        data.put("tools", CATALOG);
        data.put("default_tools", defaults);
        return data;
    }

    public List<EndpointView> list(long tenantId) {
        return jdbc.query(
                """
                SELECT id, tenant_id, name, description, enabled, token_hint, knowledge_base_ids::text AS knowledge_base_ids,
                       tools::text AS tools, default_agent_id, rate_limit_per_minute, last_used_at, created_at, updated_at
                FROM mcp_endpoints
                WHERE tenant_id = ? AND deleted_at IS NULL
                ORDER BY created_at DESC
                """,
                (rs, row) -> view(rs, null),
                tenantId);
    }

    public EndpointView create(long tenantId, JsonNode body) {
        String name = text(body, "name");
        if (name.isBlank()) {
            throw ApiException.badRequest("端点名称不能为空");
        }
        String token = newToken();
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO mcp_endpoints (
                    id, tenant_id, name, description, enabled, token_hash, token_hint,
                    knowledge_base_ids, tools, default_agent_id, rate_limit_per_minute
                ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?)
                """,
                id,
                tenantId,
                clip(name, 255),
                clip(text(body, "description"), 2000),
                !body.has("enabled") || body.path("enabled").asBoolean(true),
                sha256(token),
                token.substring(0, Math.min(12, token.length())),
                json(strings(body, "knowledge_base_ids")),
                json(toolsOrDefault(body)),
                clip(text(body, "default_agent_id"), 64),
                rateLimit(body));
        return get(tenantId, id, token);
    }

    public EndpointView get(long tenantId, UUID id) {
        return get(tenantId, id, null);
    }

    public EndpointView update(long tenantId, UUID id, JsonNode body) {
        EndpointView current = get(tenantId, id, null);
        String name = body != null && body.has("name") ? clip(text(body, "name"), 255) : current.name();
        if (name.isBlank()) {
            throw ApiException.badRequest("端点名称不能为空");
        }
        String description = body != null && body.has("description") ? clip(text(body, "description"), 2000) : current.description();
        boolean enabled = body != null && body.has("enabled") ? body.path("enabled").asBoolean(true) : current.enabled();
        List<String> knowledgeBaseIds = body != null && body.has("knowledge_base_ids")
                ? strings(body, "knowledge_base_ids")
                : current.knowledgeBaseIds();
        List<String> tools = body != null && body.has("tools") ? normalizeTools(strings(body, "tools")) : current.tools();
        if (tools.isEmpty()) {
            throw ApiException.badRequest("至少勾选一个工具");
        }
        String agentId = body != null && body.has("default_agent_id")
                ? clip(text(body, "default_agent_id"), 64)
                : current.defaultAgentId();
        int limit = body != null && body.has("rate_limit_per_minute") ? rateLimit(body) : current.rateLimitPerMinute();
        jdbc.update(
                """
                UPDATE mcp_endpoints
                SET name = ?, description = ?, enabled = ?, knowledge_base_ids = CAST(? AS jsonb),
                    tools = CAST(? AS jsonb), default_agent_id = ?, rate_limit_per_minute = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                name,
                description,
                enabled,
                json(knowledgeBaseIds),
                json(tools),
                agentId,
                limit,
                id,
                tenantId);
        return get(tenantId, id, null);
    }

    public EndpointView rotate(long tenantId, UUID id) {
        get(tenantId, id, null);
        String token = newToken();
        jdbc.update(
                """
                UPDATE mcp_endpoints
                SET token_hash = ?, token_hint = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                sha256(token),
                token.substring(0, Math.min(12, token.length())),
                id,
                tenantId);
        return get(tenantId, id, token);
    }

    public void delete(long tenantId, UUID id) {
        int updated = jdbc.update(
                "UPDATE mcp_endpoints SET deleted_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                id,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("MCP 端点不存在");
        }
    }

    public JsonNode handle(UUID endpointId, String authorization, JsonNode body) {
        Stored stored = authenticate(endpointId, authorization);
        ensureEnabled(stored);
        if (body != null && body.isArray()) {
            ArrayNode responses = objectMapper.createArrayNode();
            body.forEach(item -> {
                JsonNode response = dispatch(stored, item);
                if (response != null) {
                    responses.add(response);
                }
            });
            return responses;
        }
        JsonNode response = dispatch(stored, body);
        return response == null ? objectMapper.createObjectNode() : response;
    }

    public boolean isNotification(JsonNode body) {
        if (body == null || body.isArray()) {
            return false;
        }
        String method = body.path("method").asText("");
        return !body.hasNonNull("id") || method.startsWith("notifications/");
    }

    private JsonNode dispatch(Stored stored, JsonNode body) {
        if (body == null || !body.isObject() || body.path("method").asText("").isBlank()) {
            return error(body, -32600, "无效的 MCP 请求");
        }
        String method = body.path("method").asText();
        if (method.startsWith("notifications/")) {
            return null;
        }
        JsonNode params = body.path("params");
        try {
            ObjectNode result = switch (method) {
                case "initialize" -> initialize(params);
                case "ping" -> objectMapper.createObjectNode();
                case "tools/list" -> toolsList(stored);
                case "tools/call" -> toolsCall(stored, params);
                default -> null;
            };
            if (result == null) {
                return error(body, -32601, "不支持的方法 " + method);
            }
            ObjectNode response = objectMapper.createObjectNode();
            response.put("jsonrpc", "2.0");
            if (body.has("id")) {
                response.set("id", body.get("id"));
            }
            response.set("result", result);
            return response;
        } catch (ApiException ex) {
            if (ex.status() == HttpStatus.TOO_MANY_REQUESTS) {
                throw ex;
            }
            return error(body, -32602, ex.getMessage());
        }
    }

    private ObjectNode initialize(JsonNode params) {
        String version = params.path("protocolVersion").asText("2024-11-05");
        if (!version.startsWith("2024") && !version.startsWith("2025") && !version.startsWith("2026")) {
            version = "2024-11-05";
        }
        ObjectNode result = objectMapper.createObjectNode();
        result.put("protocolVersion", version);
        ObjectNode capabilities = result.putObject("capabilities");
        capabilities.putObject("tools");
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", "funKB");
        info.put("version", "0.1.0");
        return result;
    }

    private ObjectNode toolsList(Stored stored) {
        ArrayNode tools = objectMapper.createArrayNode();
        for (ToolDef tool : CATALOG) {
            if (!stored.tools().contains(tool.name())) {
                continue;
            }
            ObjectNode item = tools.addObject();
            item.put("name", tool.name());
            item.put("description", toolDescription(tool.name()));
            item.set("inputSchema", schema(tool.name()));
        }
        ObjectNode result = objectMapper.createObjectNode();
        result.set("tools", tools);
        return result;
    }

    private ObjectNode toolsCall(Stored stored, JsonNode params) {
        String name = params.path("name").asText("").trim();
        if (!stored.tools().contains(name) || CATALOG.stream().noneMatch(tool -> tool.name().equals(name))) {
            throw ApiException.badRequest("工具不在这个端点的白名单里");
        }
        consumeRate(stored);
        JsonNode arguments = params.path("arguments");
        String text;
        boolean failed = false;
        try {
            text = switch (name) {
                case "list_knowledge_bases" -> listKnowledgeBases(stored);
                case "search_knowledge" -> searchKnowledge(stored, arguments);
                case "grep_chunks" -> grepChunks(stored, arguments);
                case "list_documents" -> listDocuments(stored, arguments);
                case "read_document" -> readDocument(stored, arguments);
                case "ask" -> ask(stored, arguments);
                case "wiki_search" -> wikiSearch(stored, arguments);
                case "wiki_read_page" -> wikiRead(stored, arguments);
                case "wiki_index" -> wikiIndex(stored, arguments);
                default -> {
                    failed = true;
                    yield "写入工具还没开放";
                }
            };
        } catch (ApiException ex) {
            if (ex.status() == HttpStatus.TOO_MANY_REQUESTS) {
                throw ex;
            }
            failed = true;
            text = ex.getMessage();
        } catch (RuntimeException ex) {
            failed = true;
            text = "工具执行失败";
        }
        touch(stored.id());
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", text == null ? "" : text);
        result.put("isError", failed);
        return result;
    }

    private String listKnowledgeBases(Stored stored) {
        StringBuilder text = new StringBuilder();
        for (String id : scope(stored)) {
            List<String> names = jdbc.query(
                    "SELECT name FROM knowledge_bases WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                    (rs, row) -> rs.getString(1),
                    UUID.fromString(id),
                    stored.tenantId());
            if (!names.isEmpty()) {
                text.append("- ").append(names.get(0)).append(" (").append(id).append(")\n");
            }
        }
        return text.isEmpty() ? "没有可访问的知识库" : text.toString().strip();
    }

    private String searchKnowledge(Stored stored, JsonNode arguments) {
        String query = arguments.path("query").asText("").strip();
        if (query.isBlank()) {
            throw ApiException.badRequest("缺少 query");
        }
        List<String> bases = oneOrScope(stored, arguments.path("knowledge_base_id").asText(""));
        int count = arguments.path("match_count").asInt(5);
        List<JsonNode> hits = chatService.search(stored.tenantId(), query, bases, count);
        if (hits.isEmpty()) {
            return "没有检索到相关内容";
        }
        StringBuilder text = new StringBuilder();
        int shown = 0;
        for (JsonNode hit : hits) {
            if (shown >= 5) {
                break;
            }
            shown++;
            text.append(shown)
                    .append(". ")
                    .append(hit.path("knowledge_title").asText("未命名文档"))
                    .append("\n")
                    .append(clip(hit.path("content").asText(""), 400))
                    .append("\n\n");
        }
        return text.toString().strip();
    }

    private String grepChunks(Stored stored, JsonNode arguments) {
        String pattern = arguments.path("pattern").asText(arguments.path("query").asText("")).strip();
        if (pattern.isBlank() || pattern.length() > 80) {
            throw ApiException.badRequest("pattern 需要 1 到 80 个字符");
        }
        List<String> bases = oneOrScope(stored, arguments.path("knowledge_base_id").asText(""));
        String placeholders = String.join(",", bases.stream().map(ignored -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(stored.tenantId());
        bases.forEach(id -> args.add(UUID.fromString(id)));
        args.add(pattern);
        try {
            List<String> rows = jdbc.query(
                    """
                    SELECT COALESCE(NULLIF(k.title, ''), k.file_name, '未命名文档') AS title,
                           c.chunk_index, left(c.content, 240) AS excerpt
                    FROM chunks c
                    JOIN knowledges k ON k.id = c.knowledge_id
                    WHERE c.tenant_id = ? AND k.knowledge_base_id IN (%s)
                      AND k.deleted_at IS NULL AND c.is_enabled AND c.content ~* ?
                    ORDER BY c.chunk_index
                    LIMIT 8
                    """.formatted(placeholders),
                    (rs, row) -> rs.getString("title") + " #" + rs.getInt("chunk_index") + "\n" + rs.getString("excerpt"),
                    args.toArray());
            return rows.isEmpty() ? "没有匹配的分块" : String.join("\n\n", rows);
        } catch (RuntimeException ex) {
            throw ApiException.badRequest("正则无法执行");
        }
    }

    private String listDocuments(Stored stored, JsonNode arguments) {
        List<String> bases = oneOrScope(stored, arguments.path("knowledge_base_id").asText(""));
        StringBuilder text = new StringBuilder();
        for (String baseId : bases) {
            List<String> rows = jdbc.query(
                    """
                    SELECT id::text AS id, COALESCE(NULLIF(title, ''), file_name, '未命名文档') AS title, parse_status
                    FROM knowledges
                    WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                    ORDER BY created_at DESC
                    LIMIT 20
                    """,
                    (rs, row) -> "- " + rs.getString("title") + " [" + rs.getString("parse_status") + "] " + rs.getString("id"),
                    stored.tenantId(),
                    UUID.fromString(baseId));
            text.append(String.join("\n", rows));
            if (!rows.isEmpty()) {
                text.append('\n');
            }
        }
        return text.isEmpty() ? "没有文档" : text.toString().strip();
    }

    private String readDocument(Stored stored, JsonNode arguments) {
        String knowledgeId = arguments.path("knowledge_id").asText("").strip();
        if (knowledgeId.isBlank()) {
            throw ApiException.badRequest("缺少 knowledge_id");
        }
        UUID id = Ids.parse(knowledgeId);
        List<String> bases = scope(stored);
        String placeholders = String.join(",", bases.stream().map(ignored -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(stored.tenantId());
        args.add(id);
        bases.forEach(baseId -> args.add(UUID.fromString(baseId)));
        List<String> titles = jdbc.query(
                """
                SELECT COALESCE(NULLIF(title, ''), file_name, '未命名文档')
                FROM knowledges
                WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL AND knowledge_base_id IN (%s)
                """.formatted(placeholders),
                (rs, row) -> rs.getString(1),
                args.toArray());
        if (titles.isEmpty()) {
            throw ApiException.notFound("文档不存在或不在端点范围内");
        }
        int limit = Math.min(Math.max(arguments.path("limit").asInt(6), 1), 12);
        List<String> chunks = jdbc.query(
                """
                SELECT content FROM chunks
                WHERE tenant_id = ? AND knowledge_id = ? AND is_enabled AND chunk_type <> 'parent'
                ORDER BY chunk_index
                LIMIT ?
                """,
                (rs, row) -> rs.getString(1),
                stored.tenantId(),
                id,
                limit);
        return titles.get(0) + "\n\n" + String.join("\n\n", chunks);
    }

    private String ask(Stored stored, JsonNode arguments) {
        String query = arguments.path("query").asText("").strip();
        if (query.isBlank()) {
            throw ApiException.badRequest("缺少 query");
        }
        UUID sessionId = sessionId(arguments.path("session_id").asText(""));
        List<Map<String, String>> history = history(stored.id(), sessionId);
        AgentChoice choice = agentChoice(stored);
        List<String> bases = choice.knowledgeBaseIds();
        ObjectNode body = objectMapper.createObjectNode();
        body.put("tenant_id", stored.tenantId());
        body.put("session_id", sessionId.toString());
        body.put("request_id", UUID.randomUUID().toString());
        body.put("query", query);
        body.set("knowledge_base_ids", objectMapper.valueToTree(bases));
        String modelId = choice.modelId() != null ? choice.modelId() : chatModel(bases);
        if (modelId != null) {
            body.put("chat_model_id", modelId);
        }
        if (choice.agent()) {
            body.put("max_iterations", choice.maxIterations());
            if (choice.systemPrompt() != null) {
                body.put("system_prompt", choice.systemPrompt());
            }
            body.put("web_search_enabled", choice.webSearch());
        }
        body.set("history", objectMapper.valueToTree(history));
        Answer answer = complete(body, choice.agent());
        saveTurn(stored.id(), sessionId, "user", query);
        saveTurn(stored.id(), sessionId, "assistant", answer.text());
        StringBuilder text = new StringBuilder();
        text.append("session_id: ").append(sessionId).append("\n\n").append(answer.text());
        if (!answer.sources().isEmpty()) {
            text.append("\n\n引用：\n").append(String.join("\n", answer.sources()));
        }
        return text.toString().strip();
    }

    private String wikiSearch(Stored stored, JsonNode arguments) {
        String query = arguments.path("query").asText("").strip();
        if (query.isBlank()) {
            throw ApiException.badRequest("缺少 query");
        }
        StringBuilder text = new StringBuilder();
        for (String baseId : oneOrScope(stored, arguments.path("knowledge_base_id").asText(""))) {
            Map<String, Object> found = wikiPages.search(stored.tenantId(), UUID.fromString(baseId), query, 5);
            Object pages = found.get("pages");
            if (pages instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> page) {
                        text.append("- ")
                                .append(page.get("title"))
                                .append(" (")
                                .append(page.get("slug"))
                                .append(")\n");
                    }
                }
            }
        }
        return text.isEmpty() ? "没有匹配的 Wiki 页面" : text.toString().strip();
    }

    private String wikiRead(Stored stored, JsonNode arguments) {
        String slug = arguments.path("slug").asText("").strip();
        if (slug.isBlank()) {
            throw ApiException.badRequest("缺少 slug");
        }
        List<String> bases = oneOrScope(stored, arguments.path("knowledge_base_id").asText(""));
        for (String baseId : bases) {
            try {
                Map<String, Object> page = wikiPages.get(stored.tenantId(), UUID.fromString(baseId), slug);
                return page.get("title") + "\n\n" + clip(String.valueOf(page.getOrDefault("content", "")), 4000);
            } catch (ApiException ignored) {
                // 下一知识库继续找。
            }
        }
        throw ApiException.notFound("Wiki 页面不存在");
    }

    private String wikiIndex(Stored stored, JsonNode arguments) {
        StringBuilder text = new StringBuilder();
        for (String baseId : oneOrScope(stored, arguments.path("knowledge_base_id").asText(""))) {
            Map<String, Object> index = wikiPages.index(stored.tenantId(), UUID.fromString(baseId), "");
            text.append(clip(String.valueOf(index.getOrDefault("intro", index.getOrDefault("content", ""))), 1500));
            text.append('\n');
        }
        String value = text.toString().strip();
        return value.isBlank() ? "这个知识库还没有 Wiki 目录" : value;
    }

    private AgentChoice agentChoice(Stored stored) {
        String agentId = stored.defaultAgentId() == null ? "" : stored.defaultAgentId().trim();
        if (agentId.isBlank()) {
            return new AgentChoice(scope(stored), false, null, 3, null, false);
        }
        List<String> configs = jdbc.query(
                "SELECT config::text FROM agents WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                (rs, row) -> rs.getString(1),
                agentId,
                stored.tenantId());
        if (configs.isEmpty()) {
            return new AgentChoice(scope(stored), false, null, 3, null, false);
        }
        JsonNode config;
        try {
            config = objectMapper.readTree(configs.get(0));
        } catch (Exception ex) {
            return new AgentChoice(scope(stored), false, null, 3, null, false);
        }
        List<String> allowed = scope(stored);
        String mode = config.path("kb_selection_mode").asText("all");
        List<String> bases;
        if ("none".equals(mode)) {
            bases = List.of();
        } else if ("selected".equals(mode)) {
            List<String> selected = new ArrayList<>();
            config.path("knowledge_bases").forEach(node -> {
                String value = node.asText("");
                if (allowed.contains(value)) {
                    selected.add(value);
                }
            });
            bases = selected;
        } else {
            bases = allowed;
        }
        String modelId = config.path("model_id").asText("");
        String prompt = config.path("system_prompt").asText("");
        return new AgentChoice(
                bases,
                "smart-reasoning".equals(config.path("agent_mode").asText("")),
                modelId.isBlank() ? null : modelId,
                Math.max(1, config.path("max_iterations").asInt(3)),
                prompt.isBlank() ? null : prompt,
                config.path("web_search_enabled").asBoolean(false));
    }

    private Answer complete(ObjectNode body) {
        return complete(body, false);
    }

    private Answer complete(ObjectNode body, boolean agent) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + (agent ? "/internal/v1/agent/stream" : "/internal/v1/rag/chat/stream")))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<java.io.InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.unavailable("问答服务不可用");
            }
            StringBuilder answer = new StringBuilder();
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
                        answer.append(event.path("content").asText(""));
                    } else if ("references".equals(type) && event.path("knowledge_references").isArray()) {
                        event.path("knowledge_references").forEach(item -> {
                            String title = item.path("knowledge_title").asText("");
                            String citation = "- " + title;
                            if (!title.isBlank() && !sources.contains(citation)) {
                                sources.add(citation);
                            }
                        });
                    } else if ("error".equals(type)) {
                        throw ApiException.unavailable(event.path("content").asText("问答失败"));
                    }
                }
            }
            if (answer.isEmpty()) {
                throw ApiException.unavailable("没有生成回答");
            }
            return new Answer(answer.toString().strip(), sources);
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("问答服务不可用");
        }
    }

    private Stored authenticate(UUID endpointId, String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw ApiException.unauthorized("缺少端点令牌");
        }
        String token = authorization.substring(7).trim();
        try {
            return jdbc.queryForObject(
                    """
                    SELECT id, tenant_id, enabled, tools::text AS tools, knowledge_base_ids::text AS knowledge_base_ids,
                           rate_limit_per_minute, default_agent_id
                    FROM mcp_endpoints
                    WHERE id = ? AND token_hash = ? AND deleted_at IS NULL
                    """,
                    (rs, row) -> new Stored(
                            rs.getObject("id", UUID.class),
                            rs.getLong("tenant_id"),
                            rs.getBoolean("enabled"),
                            readStrings(rs.getString("tools")),
                            readStrings(rs.getString("knowledge_base_ids")),
                            rs.getInt("rate_limit_per_minute"),
                            rs.getString("default_agent_id")),
                    endpointId,
                    sha256(token));
        } catch (EmptyResultDataAccessException ex) {
            throw ApiException.unauthorized("端点令牌无效");
        }
    }

    public void ensureEnabled(Stored stored) {
        if (!stored.enabled()) {
            throw new ApiException(1002, HttpStatus.FORBIDDEN, "端点已停用");
        }
    }

    public Stored requireStored(UUID endpointId, String authorization) {
        Stored stored = authenticate(endpointId, authorization);
        ensureEnabled(stored);
        return stored;
    }

    private void consumeRate(Stored stored) {
        int limit = stored.rateLimit() < 1 ? 60 : stored.rateLimit();
        try {
            String key = "funkb:mcp-rl:" + stored.id() + ":" + (System.currentTimeMillis() / 60000);
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1) {
                redis.expire(key, Duration.ofSeconds(70));
            }
            if (count != null && count > limit) {
                throw new ApiException(1004, HttpStatus.TOO_MANY_REQUESTS, "调用过于频繁");
            }
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ignored) {
            // Redis 不可用时不拦截这次调用。
        }
    }

    private void touch(UUID id) {
        jdbc.update("UPDATE mcp_endpoints SET last_used_at = CURRENT_TIMESTAMP WHERE id = ?", id);
    }

    private List<String> scope(Stored stored) {
        if (!stored.knowledgeBaseIds().isEmpty()) {
            return stored.knowledgeBaseIds();
        }
        return jdbc.query(
                "SELECT id::text FROM knowledge_bases WHERE tenant_id = ? AND deleted_at IS NULL ORDER BY created_at",
                (rs, row) -> rs.getString(1),
                stored.tenantId());
    }

    private List<String> oneOrScope(Stored stored, String requested) {
        List<String> allowed = scope(stored);
        if (requested == null || requested.isBlank()) {
            return allowed;
        }
        String id = Ids.parse(requested).toString();
        if (!allowed.contains(id)) {
            throw ApiException.badRequest("知识库不在端点范围内");
        }
        return List.of(id);
    }

    private String chatModel(List<String> bases) {
        if (bases.isEmpty()) {
            return null;
        }
        return jdbc.query(
                "SELECT summary_model_id FROM knowledge_bases WHERE id = ? AND deleted_at IS NULL",
                rs -> rs.next() ? blankToNull(rs.getString(1)) : null,
                UUID.fromString(bases.get(0)));
    }

    private List<Map<String, String>> history(UUID endpointId, UUID sessionId) {
        List<Map<String, String>> rows = jdbc.query(
                """
                SELECT role, content FROM mcp_ask_turns
                WHERE endpoint_id = ? AND session_id = ?
                ORDER BY id DESC
                LIMIT 6
                """,
                (rs, row) -> Map.of("role", rs.getString("role"), "content", clip(rs.getString("content"), 2000)),
                endpointId,
                sessionId);
        List<Map<String, String>> ordered = new ArrayList<>();
        for (int i = rows.size() - 1; i >= 0; i--) {
            ordered.add(rows.get(i));
        }
        return ordered;
    }

    private void saveTurn(UUID endpointId, UUID sessionId, String role, String content) {
        jdbc.update(
                "INSERT INTO mcp_ask_turns (endpoint_id, session_id, role, content) VALUES (?, ?, ?, ?)",
                endpointId,
                sessionId,
                role,
                clip(content, 4000));
    }

    private EndpointView get(long tenantId, UUID id, String token) {
        List<EndpointView> rows = jdbc.query(
                """
                SELECT id, tenant_id, name, description, enabled, token_hint, knowledge_base_ids::text AS knowledge_base_ids,
                       tools::text AS tools, default_agent_id, rate_limit_per_minute, last_used_at, created_at, updated_at
                FROM mcp_endpoints
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                (rs, row) -> view(rs, token),
                id,
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MCP 端点不存在");
        }
        return rows.get(0);
    }

    private EndpointView view(java.sql.ResultSet rs, String token) throws java.sql.SQLException {
        return new EndpointView(
                rs.getObject("id", UUID.class).toString(),
                rs.getLong("tenant_id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getBoolean("enabled"),
                rs.getString("token_hint"),
                readStrings(rs.getString("knowledge_base_ids")),
                readStrings(rs.getString("tools")),
                rs.getString("default_agent_id"),
                rs.getInt("rate_limit_per_minute"),
                "/mcp/" + rs.getObject("id", UUID.class),
                rs.getObject("last_used_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                token);
    }

    private List<String> toolsOrDefault(JsonNode body) {
        if (body == null || !body.has("tools")) {
            return CATALOG.stream().filter(tool -> !tool.destructive()).map(ToolDef::name).toList();
        }
        List<String> tools = normalizeTools(strings(body, "tools"));
        if (tools.isEmpty()) {
            throw ApiException.badRequest("至少勾选一个工具");
        }
        return tools;
    }

    private List<String> normalizeTools(List<String> requested) {
        List<String> tools = new ArrayList<>();
        for (ToolDef tool : CATALOG) {
            if (requested.contains(tool.name())) {
                tools.add(tool.name());
            }
        }
        return tools;
    }

    private List<String> strings(JsonNode body, String field) {
        List<String> values = new ArrayList<>();
        JsonNode node = body == null ? null : body.get(field);
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                String value = item.asText("").trim();
                if (!value.isBlank() && !values.contains(value)) {
                    values.add(value);
                }
            });
        }
        return values;
    }

    private List<String> readStrings(String json) {
        try {
            JsonNode node = objectMapper.readTree(json == null || json.isBlank() ? "[]" : json);
            List<String> values = new ArrayList<>();
            if (node.isArray()) {
                node.forEach(item -> {
                    String value = item.asText("").trim();
                    if (!value.isBlank() && !values.contains(value)) {
                        values.add(value);
                    }
                });
            }
            return values;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String json(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private int rateLimit(JsonNode body) {
        int value = body == null ? 60 : body.path("rate_limit_per_minute").asInt(60);
        if (value < 1) {
            return 60;
        }
        return Math.min(value, 6000);
    }

    private JsonNode error(JsonNode body, int code, String message) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        if (body != null && body.has("id")) {
            response.set("id", body.get("id"));
        } else {
            response.putNull("id");
        }
        ObjectNode error = response.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return response;
    }

    private ObjectNode schema(String name) {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = objectMapper.createArrayNode();
        switch (name) {
            case "search_knowledge" -> {
                properties.putObject("query").put("type", "string");
                properties.putObject("knowledge_base_id").put("type", "string");
                properties.putObject("match_count").put("type", "integer");
                required.add("query");
            }
            case "grep_chunks" -> {
                properties.putObject("pattern").put("type", "string");
                properties.putObject("knowledge_base_id").put("type", "string");
                required.add("pattern");
            }
            case "list_documents", "wiki_index" -> properties.putObject("knowledge_base_id").put("type", "string");
            case "read_document" -> {
                properties.putObject("knowledge_id").put("type", "string");
                properties.putObject("limit").put("type", "integer");
                required.add("knowledge_id");
            }
            case "ask" -> {
                properties.putObject("query").put("type", "string");
                properties.putObject("session_id").put("type", "string");
                required.add("query");
            }
            case "wiki_search" -> {
                properties.putObject("query").put("type", "string");
                properties.putObject("knowledge_base_id").put("type", "string");
                required.add("query");
            }
            case "wiki_read_page" -> {
                properties.putObject("slug").put("type", "string");
                properties.putObject("knowledge_base_id").put("type", "string");
                required.add("slug");
            }
            default -> {
                // 列表和写入工具没有必填参数，写入调用会直接拒绝。
            }
        }
        schema.set("required", required);
        return schema;
    }

    private static String toolDescription(String name) {
        return switch (name) {
            case "list_knowledge_bases" -> "列出这个端点可以访问的知识库";
            case "search_knowledge" -> "按自然语言问题检索相关片段";
            case "grep_chunks" -> "用正则在分块原文里查找精确词";
            case "list_documents" -> "列出知识库中的文档";
            case "read_document" -> "按文档 id 读取正文";
            case "ask" -> "基于知识库回答问题，返回引用，并可用 session_id 续聊";
            case "wiki_search" -> "在 Wiki 页面中搜索";
            case "wiki_read_page" -> "按 slug 读取一篇 Wiki 页面";
            case "wiki_index" -> "查看 Wiki 目录";
            default -> "写入知识库。当前版本会拒绝执行";
        };
    }

    private String newToken() {
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        return "mcp_" + HexFormat.of().formatHex(bytes);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static UUID sessionId(String raw) {
        try {
            return raw == null || raw.isBlank() ? UUID.randomUUID() : UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return UUID.randomUUID();
        }
    }

    private static String text(JsonNode body, String field) {
        return body == null ? "" : body.path(field).asText("").trim();
    }

    private static String clip(String value, int limit) {
        String text = value == null ? "" : value.strip();
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public record Stored(
            UUID id,
            long tenantId,
            boolean enabled,
            List<String> tools,
            List<String> knowledgeBaseIds,
            int rateLimit,
            String defaultAgentId) {
    }

    private record Answer(String text, List<String> sources) {
    }

    private record AgentChoice(
            List<String> knowledgeBaseIds,
            boolean agent,
            String modelId,
            int maxIterations,
            String systemPrompt,
            boolean webSearch) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolDef(String name, String group, boolean destructive) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EndpointView(
            String id,
            @JsonProperty("tenant_id") long tenantId,
            String name,
            String description,
            boolean enabled,
            @JsonProperty("token_hint") String tokenHint,
            @JsonProperty("knowledge_base_ids") List<String> knowledgeBaseIds,
            List<String> tools,
            @JsonProperty("default_agent_id") String defaultAgentId,
            @JsonProperty("rate_limit_per_minute") int rateLimitPerMinute,
            String path,
            @JsonProperty("last_used_at") OffsetDateTime lastUsedAt,
            @JsonProperty("created_at") OffsetDateTime createdAt,
            @JsonProperty("updated_at") OffsetDateTime updatedAt,
            String token) {
    }
}
