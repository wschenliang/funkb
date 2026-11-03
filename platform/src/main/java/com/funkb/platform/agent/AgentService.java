package com.funkb.platform.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.knowledge.KnowledgeBaseService;
import com.funkb.platform.model.ModelService;
import com.funkb.platform.model.ModelService.ModelView;
import com.funkb.platform.web.ApiException;
import com.funkb.platform.websearch.WebSearchService;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AgentService {

    public static final String QUICK_ANSWER_ID = "builtin-quick-answer";
    public static final String SMART_REASONING_ID = "builtin-smart-reasoning";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ModelService modelService;
    private final KnowledgeBaseService knowledgeBases;
    private final WebSearchService webSearch;

    public AgentService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            ModelService modelService,
            KnowledgeBaseService knowledgeBases,
            WebSearchService webSearch) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.modelService = modelService;
        this.knowledgeBases = knowledgeBases;
        this.webSearch = webSearch;
    }

    public List<Map<String, Object>> list(long tenantId) {
        List<Map<String, Object>> agents = new ArrayList<>(builtinAgents(tenantId));
        agents.addAll(load(tenantId, null));
        return agents;
    }

    public Map<String, Object> get(long tenantId, String id) {
        if (isBuiltin(id)) {
            return builtinAgents(tenantId).stream()
                    .filter(agent -> id.equals(agent.get("id")))
                    .findFirst()
                    .orElseThrow(() -> ApiException.notFound("智能体不存在"));
        }
        List<Map<String, Object>> rows = load(tenantId, id);
        if (rows.isEmpty()) {
            throw ApiException.notFound("智能体不存在");
        }
        return rows.get(0);
    }

    public Map<String, Object> create(CurrentUser user, String name, String description, String avatar, JsonNode config) {
        String cleanName = requireName(name);
        String id = UUID.randomUUID().toString();
        jdbc.update(
                """
                INSERT INTO agents (id, tenant_id, created_by, name, description, avatar, config)
                VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """,
                id,
                user.tenantId(),
                user.id(),
                cleanName,
                blank(description),
                blank(avatar),
                writeConfig(config, user.tenantId()));
        return get(user.tenantId(), id);
    }

    public Map<String, Object> update(
            CurrentUser user, String id, String name, String description, String avatar, JsonNode config) {
        if (isBuiltin(id)) {
            throw ApiException.badRequest("内置智能体不能修改");
        }
        get(user.tenantId(), id);
        jdbc.update(
                """
                UPDATE agents
                SET name = ?, description = ?, avatar = ?, config = CAST(? AS jsonb), updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                requireName(name),
                blank(description),
                blank(avatar),
                writeConfig(config, user.tenantId()),
                id,
                user.tenantId());
        return get(user.tenantId(), id);
    }

    public void delete(long tenantId, String id) {
        if (isBuiltin(id)) {
            throw ApiException.badRequest("内置智能体不能删除");
        }
        int updated = jdbc.update(
                """
                UPDATE agents
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                id,
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("智能体不存在");
        }
    }

    public Map<String, Object> copy(CurrentUser user, String id) {
        Map<String, Object> source = get(user.tenantId(), id);
        String name = source.get("name") + " 副本";
        return create(
                user,
                name,
                source.get("description") == null ? null : source.get("description").toString(),
                source.get("avatar") == null ? null : source.get("avatar").toString(),
                objectMapper.valueToTree(source.get("config")));
    }

    public Resolved resolve(long tenantId, String agentId, List<String> requestedKbIds) {
        Map<String, Object> agent = get(tenantId, agentId == null || agentId.isBlank() ? QUICK_ANSWER_ID : agentId);
        JsonNode config = objectMapper.valueToTree(agent.get("config"));
        boolean smart = "smart-reasoning".equals(config.path("agent_mode").asText(""));
        String modelId = text(config, "model_id");
        int maxIterations = config.path("max_iterations").asInt(3);
        String systemPrompt = text(config, "system_prompt");
        List<String> knowledgeBaseIds = requestedKbIds == null || requestedKbIds.isEmpty()
                ? knowledgeBaseIds(tenantId, config)
                : requestedKbIds;
        boolean webSearchEnabled = config.path("web_search_enabled").asBoolean(false);
        String webProviderId = text(config, "web_search_provider_id");
        if (webSearchEnabled && (webProviderId == null || webProviderId.isBlank())) {
            webProviderId = webSearch.defaultId(tenantId);
        }
        return new Resolved(
                smart, modelId, maxIterations, systemPrompt, knowledgeBaseIds, webSearchEnabled, webProviderId);
    }

    public Map<String, Object> placeholders() {
        List<Map<String, String>> all = List.of(
                placeholder("query", "用户当前问题"),
                placeholder("contexts", "检索到的参考资料"),
                placeholder("current_time", "当前时间"),
                placeholder("web_search_status", "是否开启了网络搜索"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("all", all);
        data.put("system_prompt", all);
        data.put("agent_system_prompt", all);
        data.put("context_template", all);
        data.put("rewrite_system_prompt", List.of(placeholder("query", "用户当前问题")));
        data.put("rewrite_prompt", List.of(placeholder("query", "用户当前问题")));
        data.put("fallback_prompt", List.of(placeholder("query", "用户当前问题")));
        return data;
    }

    public List<Map<String, Object>> typePresets() {
        return List.of(
                preset("rag-qa", "文档问答", "检索分块后回答", List.of("knowledge_search", "read_document")),
                preset("custom", "自定义", "不套用预设", List.of()));
    }

    public Map<String, Object> tools() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put(
                "tools",
                List.of(
                        tool("knowledge_search", "检索知识库", "按问题检索已启用的分块"),
                        tool("read_document", "阅读文档", "按文档 id 读取正文"),
                        tool("web_search", "网页搜索", "检索公开网页")));
        data.put("default_tools", List.of("knowledge_search", "read_document", "web_search"));
        data.put("switch_managed_tools", List.of());
        return data;
    }

    private List<String> knowledgeBaseIds(long tenantId, JsonNode config) {
        String mode = config.path("kb_selection_mode").asText("all");
        if ("none".equals(mode)) {
            return List.of();
        }
        if ("selected".equals(mode)) {
            List<String> ids = new ArrayList<>();
            config.path("knowledge_bases").forEach(node -> {
                if (!node.asText("").isBlank()) {
                    ids.add(node.asText());
                }
            });
            return ids;
        }
        return knowledgeBases.list(tenantId).stream().map(kb -> kb.id().toString()).toList();
    }

    private List<Map<String, Object>> load(long tenantId, String id) {
        String sql = """
                SELECT a.id, a.tenant_id, a.created_by, u.username AS creator_name,
                       a.name, a.description, a.avatar, a.config::text AS config,
                       a.created_at, a.updated_at
                FROM agents a
                LEFT JOIN users u ON u.id = a.created_by
                WHERE a.tenant_id = ? AND a.deleted_at IS NULL
                """;
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        if (id != null) {
            sql += " AND a.id = ?";
            args.add(id);
        } else {
            sql += " ORDER BY a.updated_at DESC";
        }
        return jdbc.query(sql, (rs, rowNum) -> {
            Map<String, Object> agent = new LinkedHashMap<>();
            agent.put("id", rs.getString("id"));
            agent.put("name", rs.getString("name"));
            agent.put("description", rs.getString("description"));
            agent.put("avatar", rs.getString("avatar"));
            agent.put("is_builtin", false);
            agent.put("tenant_id", rs.getLong("tenant_id"));
            agent.put("created_by", rs.getString("created_by"));
            agent.put("creator_name", rs.getString("creator_name"));
            agent.put("config", readConfig(rs.getString("config")));
            agent.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
            agent.put("updated_at", rs.getObject("updated_at", OffsetDateTime.class));
            return agent;
        }, args.toArray());
    }

    private List<Map<String, Object>> builtinAgents(long tenantId) {
        String modelId = defaultChatModelId(tenantId);
        return List.of(
                builtin(tenantId, QUICK_ANSWER_ID, "快速问答", "基于知识库检索的问答", "quick-answer", modelId),
                builtin(tenantId, SMART_REASONING_ID, "智能推理", "可以检索知识库并阅读文档后再回答", "smart-reasoning", modelId));
    }

    private Map<String, Object> builtin(
            long tenantId, String id, String name, String description, String mode, String modelId) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("agent_mode", mode);
        config.put("model_id", modelId);
        config.put("kb_selection_mode", "all");
        config.put("knowledge_bases", List.of());
        config.put("multi_turn_enabled", true);
        config.put("history_turns", 5);
        config.put("citation_enabled", true);
        boolean smartMode = "smart-reasoning".equals(mode);
        config.put("web_search_enabled", smartMode);
        if (smartMode) {
            config.put("mcp_selection_mode", "all");
        }
        if (smartMode) {
            String providerId = webSearch.defaultId(tenantId);
            if (providerId != null) {
                config.put("web_search_provider_id", providerId);
            }
        }
        config.put("allowed_tools", List.of("knowledge_search", "read_document", "web_search"));
        config.put("max_iterations", 3);
        if ("smart-reasoning".equals(mode)) {
            String rerankId = defaultRerankModelId(tenantId);
            if (!rerankId.isBlank()) {
                config.put("rerank_model_id", rerankId);
            }
        }
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("id", id);
        agent.put("name", name);
        agent.put("description", description);
        agent.put("is_builtin", true);
        agent.put("tenant_id", tenantId);
        agent.put("config", config);
        return agent;
    }

    private String defaultChatModelId(long tenantId) {
        return firstModelId(tenantId, "KnowledgeQA");
    }

    private String defaultRerankModelId(long tenantId) {
        return firstModelId(tenantId, "Rerank");
    }

    private String firstModelId(long tenantId, String type) {
        return modelService.list(tenantId).stream()
                .filter(model -> type.equals(model.type()))
                .min(Comparator.comparing((ModelView model) -> !model.isDefault()).thenComparing(ModelView::createdAt))
                .map(model -> model.id().toString())
                .orElse("");
    }

    private String writeConfig(JsonNode config, long tenantId) {
        ObjectNode object = config != null && config.isObject() ? (ObjectNode) config.deepCopy() : objectMapper.createObjectNode();
        if (!object.hasNonNull("model_id") || object.get("model_id").asText("").isBlank()) {
            object.put("model_id", defaultChatModelId(tenantId));
        }
        if (!object.has("agent_mode")) {
            object.put("agent_mode", "smart-reasoning");
        }
        if (!object.has("kb_selection_mode")) {
            object.put("kb_selection_mode", "all");
        }
        if ("smart-reasoning".equals(object.path("agent_mode").asText("")) && !object.has("mcp_selection_mode")) {
            object.put("mcp_selection_mode", "all");
        }
        if ("smart-reasoning".equals(object.path("agent_mode").asText(""))
                && (!object.hasNonNull("rerank_model_id") || object.get("rerank_model_id").asText("").isBlank())) {
            String rerankId = defaultRerankModelId(tenantId);
            if (!rerankId.isBlank()) {
                object.put("rerank_model_id", rerankId);
            }
        }
        try {
            return objectMapper.writeValueAsString(object);
        } catch (Exception ex) {
            throw ApiException.badRequest("智能体配置无法保存");
        }
    }

    private JsonNode readConfig(String json) {
        try {
            return json == null || json.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(json);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private static Map<String, String> placeholder(String name, String description) {
        Map<String, String> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("description", description);
        return item;
    }

    private static Map<String, Object> preset(String id, String label, String description, List<String> tools) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("allowed_tools", tools);
        config.put("kb_selection_mode", "all");
        config.put("max_iterations", 3);
        Map<String, String> zh = new LinkedHashMap<>();
        zh.put("label", label);
        zh.put("description", description);
        Map<String, Object> preset = new LinkedHashMap<>();
        preset.put("id", id);
        preset.put("i18n", Map.of("zh-CN", zh));
        preset.put("config", "custom".equals(id) ? null : config);
        return preset;
    }

    private static Map<String, Object> tool(String name, String label, String description) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("label", label);
        tool.put("description", description);
        tool.put("group", "knowledge");
        tool.put("requirement", Map.of());
        return tool;
    }

    private static boolean isBuiltin(String id) {
        return QUICK_ANSWER_ID.equals(id) || SMART_REASONING_ID.equals(id);
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("智能体名称不能为空");
        }
        String clean = name.trim();
        if (clean.length() > 255) {
            throw ApiException.badRequest("智能体名称过长");
        }
        return clean;
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).asText("");
        return value.isBlank() ? null : value;
    }

    public record Resolved(
            boolean smartReasoning,
            String modelId,
            int maxIterations,
            String systemPrompt,
            List<String> knowledgeBaseIds,
            boolean webSearchEnabled,
            String webSearchProviderId) {
    }
}
