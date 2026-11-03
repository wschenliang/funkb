package com.funkb.platform.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.security.SecretCipher;
import com.funkb.platform.web.ApiException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class McpService {

    public static final String BUILTIN_ID = "builtin-mcp-tools";

    private static final List<String> SECRET_FIELDS = List.of("api_key", "token", "client_secret");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final SecretCipher secrets;
    private final HttpClient httpClient;
    private final String aiBaseUrl;

    public McpService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            StringRedisTemplate redis,
            SecretCipher secrets,
            AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.secrets = secrets;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public List<Map<String, Object>> list(long tenantId) {
        List<Map<String, Object>> services = new ArrayList<>();
        services.add(builtinView(tenantId));
        services.addAll(load(tenantId, null));
        return services;
    }

    public Map<String, Object> get(long tenantId, String id) {
        if (BUILTIN_ID.equals(id)) {
            return builtinView(tenantId);
        }
        List<Map<String, Object>> rows = load(tenantId, parseUserId(id));
        if (rows.isEmpty()) {
            throw ApiException.notFound("MCP 服务不存在");
        }
        return rows.get(0);
    }

    public void requireAdmin(com.funkb.platform.auth.CurrentUser user) {
        List<String> roles = jdbc.query(
                "SELECT role FROM tenant_members WHERE user_id = ? AND tenant_id = ? AND status = 'active'",
                (rs, row) -> rs.getString(1),
                user.id(),
                user.tenantId());
        String role = roles.isEmpty() ? "" : roles.get(0);
        if (!"owner".equals(role) && !"admin".equals(role)) {
            throw ApiException.forbidden("需要空间管理员权限");
        }
    }

    public Map<String, Object> create(long tenantId, JsonNode body) {
        String name = requiredText(body, "name", "服务名称不能为空");
        String transport = transport(body);
        String url = "stdio".equals(transport) ? "" : requiredUrl(body);
        String id = UUID.randomUUID().toString();
        jdbc.update(
                """
                INSERT INTO mcp_services (
                    id, tenant_id, name, description, usage_instructions, enabled, transport_type,
                    url, headers, auth_config, advanced_config, stdio_config, env_vars
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb))
                """,
                UUID.fromString(id),
                tenantId,
                name,
                text(body, "description"),
                text(body, "usage_instructions"),
                body.path("enabled").asBoolean(true),
                transport,
                url,
                json(sealHeaders(body.get("headers"), objectMapper.createObjectNode()), "{}"),
                json(sealAuth(body.get("auth_config"), objectMapper.createObjectNode()), "{}"),
                json(body.get("advanced_config"), "{}"),
                json(stdioConfig(body, transport), "{}"),
                json(objectMapper.createObjectNode(), "{}"));
        return get(tenantId, id);
    }

    public Map<String, Object> update(long tenantId, String id, JsonNode body) {
        if (BUILTIN_ID.equals(id)) {
            throw ApiException.badRequest("内置 MCP 服务不能修改");
        }
        UUID serviceId = parseUserId(id);
        Map<String, Object> current = get(tenantId, id);
        String name = body.has("name") ? requiredText(body, "name", "服务名称不能为空") : String.valueOf(current.get("name"));
        String transport = body.has("transport_type") ? transport(body) : String.valueOf(current.get("transport_type"));
        String url = "stdio".equals(transport)
                ? ""
                : (body.hasNonNull("url") && !body.path("url").asText("").isBlank()
                        ? requiredUrl(body)
                        : String.valueOf(current.get("url") == null ? "" : current.get("url")));
        boolean enabled = body.has("enabled") ? body.path("enabled").asBoolean(true) : Boolean.TRUE.equals(current.get("enabled"));
        String description = body.has("description") ? text(body, "description") : textOf(current.get("description"));
        String usage = body.has("usage_instructions") ? text(body, "usage_instructions") : textOf(current.get("usage_instructions"));
        JsonNode stored = storedSecrets(tenantId, serviceId);
        String headers = body.has("headers")
                ? json(sealHeaders(body.get("headers"), stored.path("headers")), "{}")
                : stored.path("headers").toString();
        String auth = body.has("auth_config")
                ? json(sealAuth(body.get("auth_config"), stored.path("auth_config")), "{}")
                : stored.path("auth_config").toString();
        String advanced = body.has("advanced_config")
                ? json(body.get("advanced_config"), "{}")
                : json(objectMapper.valueToTree(current.get("advanced_config")), "{}");
        String stdio = body.has("stdio_config")
                ? json(stdioConfig(body, transport), "{}")
                : ("stdio".equals(transport)
                        ? json(objectMapper.valueToTree(current.get("stdio_config")), "{}")
                        : "{}");
        jdbc.update(
                """
                UPDATE mcp_services
                SET name = ?, description = ?, usage_instructions = ?, enabled = ?, transport_type = ?,
                    url = ?, headers = CAST(? AS jsonb), auth_config = CAST(? AS jsonb),
                    advanced_config = CAST(? AS jsonb), stdio_config = CAST(? AS jsonb), updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                name, description, usage, enabled, transport, url, headers, auth, advanced, stdio, serviceId, tenantId);
        return get(tenantId, id);
    }

    public void delete(long tenantId, String id) {
        if (BUILTIN_ID.equals(id)) {
            throw ApiException.badRequest("内置 MCP 服务不能删除");
        }
        int updated = jdbc.update(
                """
                UPDATE mcp_services
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                parseUserId(id),
                tenantId);
        if (updated == 0) {
            throw ApiException.notFound("MCP 服务不存在");
        }
    }

    public Map<String, Object> test(long tenantId, String id) {
        Map<String, Object> service = get(tenantId, id);
        try {
            JsonNode inspected = inspectService(service);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("message", "已连上，发现 " + inspected.path("tools").size() + " 个工具");
            result.put("tools", apiTools(inspected.path("tools")));
            return result;
        } catch (ApiException ex) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", false);
            result.put("message", ex.getMessage());
            result.put("tools", List.of());
            return result;
        }
    }

    public List<Map<String, Object>> tools(long tenantId, String id) {
        Map<String, Object> metadata = metadata(tenantId, id);
        if (metadata == null) {
            return List.of();
        }
        Object tools = metadata.get("tools");
        if (tools instanceof List<?> list) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    rows.add(cast(map));
                }
            }
            return rows;
        }
        return List.of();
    }

    public List<Map<String, Object>> resources() {
        return List.of();
    }

    public Map<String, Object> metadata(long tenantId, String id) {
        if (BUILTIN_ID.equals(id)) {
            return toMetadata(id, inspect(builtinUrl()));
        }
        List<String> rows = jdbc.query(
                "SELECT metadata::text FROM mcp_services WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                (rs, rowNum) -> rs.getString(1),
                parseUserId(id),
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MCP 服务不存在");
        }
        if (rows.get(0) == null || rows.get(0).isBlank()) {
            return null;
        }
        try {
            return cast(objectMapper.readValue(rows.get(0), Map.class));
        } catch (Exception ex) {
            return null;
        }
    }

    public Map<String, Object> refresh(long tenantId, String id) {
        Map<String, Object> service = get(tenantId, id);
        Map<String, Object> metadata = toMetadata(id, inspectService(service));
        if (!BUILTIN_ID.equals(id)) {
            jdbc.update(
                    """
                    UPDATE mcp_services
                    SET metadata = CAST(? AS jsonb), updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                    """,
                    write(metadata),
                    parseUserId(id),
                    tenantId);
        }
        return metadata;
    }

    public String usageInstructions(long tenantId, String id) {
        Map<String, Object> metadata = metadata(tenantId, id);
        if (metadata == null) {
            metadata = refresh(tenantId, id);
        }
        Object tools = metadata.get("tools");
        if (!(tools instanceof List<?> list) || list.isEmpty()) {
            throw ApiException.badRequest("请先同步工具");
        }
        StringBuilder text = new StringBuilder();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            text.append(map.get("name")).append("：").append(map.get("description") == null ? "" : map.get("description")).append('\n');
        }
        String instructions = text.toString().trim();
        if (instructions.isBlank()) {
            throw ApiException.badRequest("请先同步工具");
        }
        return instructions;
    }

    public List<Map<String, Object>> toolApprovals(long tenantId, String id) {
        get(tenantId, id);
        Map<String, Policy> saved = policies(tenantId, id);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> tool : knownTools(tenantId, id)) {
            String name = String.valueOf(tool.get("name"));
            Policy policy = saved.get(name);
            boolean approval = policy == null ? Boolean.TRUE.equals(tool.get("require_approval")) : policy.approval;
            boolean enabled = policy == null || policy.enabled;
            rows.add(policyRow(tenantId, id, name, approval, enabled));
        }
        return rows;
    }

    public void setPolicy(long tenantId, String id, String toolName, Boolean requireApproval, Boolean enabled) {
        get(tenantId, id);
        if (toolName == null || toolName.isBlank()) {
            throw ApiException.badRequest("工具名不能为空");
        }
        Policy current = policies(tenantId, id).get(toolName);
        boolean approval = requireApproval != null
                ? requireApproval
                : current != null && current.approval;
        if (requireApproval == null && current == null) {
            approval = defaultApproval(id, toolName);
        }
        boolean on = enabled != null ? enabled : current == null || current.enabled;
        jdbc.update(
                """
                INSERT INTO mcp_tool_policies (tenant_id, service_id, tool_name, require_approval, enabled)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, service_id, tool_name)
                DO UPDATE SET require_approval = EXCLUDED.require_approval, enabled = EXCLUDED.enabled,
                              updated_at = CURRENT_TIMESTAMP
                """,
                tenantId, id, toolName, approval, on);
    }

    public List<Map<String, Object>> toolsForChat(long tenantId, List<String> serviceIds, UUID sessionId) {
        if (serviceIds == null || serviceIds.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> tools = new ArrayList<>();
        for (String serviceId : serviceIds) {
            if (serviceId == null || serviceId.isBlank()) {
                continue;
            }
            Endpoint endpoint = endpoint(tenantId, serviceId);
            if (endpoint == null) {
                continue;
            }
            JsonNode inspected;
            try {
                inspected = endpoint.command.isBlank() ? inspect(endpoint.url) : inspectStdio(endpoint.command, endpoint.args);
            } catch (ApiException ex) {
                continue;
            }
            Map<String, Policy> saved = policies(tenantId, serviceId);
            for (JsonNode tool : inspected.path("tools")) {
                String name = tool.path("name").asText("");
                if (name.isBlank()) {
                    continue;
                }
                Policy policy = saved.get(name);
                if (policy != null && !policy.enabled) {
                    continue;
                }
                boolean approval = policy == null ? tool.path("require_approval").asBoolean(false) : policy.approval;
                if (granted(tenantId, sessionId, serviceId, name)) {
                    approval = false;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("service_id", serviceId);
                row.put("service_name", endpoint.name);
                row.put("url", endpoint.url);
                if (!endpoint.command.isBlank()) {
                    row.put("command", endpoint.command);
                    row.put("args", endpoint.args);
                }
                if (tool.path("input_schema").isObject()) {
                    row.put("input_schema", objectMapper.convertValue(tool.path("input_schema"), Map.class));
                }
                row.put("name", name);
                row.put("description", tool.path("description").asText(""));
                row.put("require_approval", approval);
                tools.add(row);
            }
        }
        return tools;
    }

    public void rememberGrant(long tenantId, UUID sessionId, String serviceId, String toolName) {
        redis.opsForValue().set(grantKey(tenantId, sessionId, serviceId, toolName), "1", Duration.ofHours(2));
    }

    private boolean granted(long tenantId, UUID sessionId, String serviceId, String toolName) {
        if (sessionId == null) {
            return false;
        }
        return Boolean.TRUE.equals(redis.hasKey(grantKey(tenantId, sessionId, serviceId, toolName)));
    }

    private static String grantKey(long tenantId, UUID sessionId, String serviceId, String toolName) {
        return "funkb:mcp-grant:" + tenantId + ":" + sessionId + ":" + serviceId + ":" + toolName;
    }

    private List<Map<String, Object>> knownTools(long tenantId, String id) {
        Map<String, Object> metadata = metadata(tenantId, id);
        if (metadata != null && metadata.get("tools") instanceof List<?> list && !list.isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    tools.add(cast(map));
                }
            }
            return tools;
        }
        if (BUILTIN_ID.equals(id)) {
            return List.of(
                    Map.of("name", "current_datetime", "require_approval", false),
                    Map.of("name", "add_numbers", "require_approval", true));
        }
        return List.of();
    }

    private boolean defaultApproval(String serviceId, String toolName) {
        return BUILTIN_ID.equals(serviceId) && "add_numbers".equals(toolName);
    }

    private Map<String, Policy> policies(long tenantId, String serviceId) {
        Map<String, Policy> saved = new LinkedHashMap<>();
        jdbc.query(
                """
                SELECT tool_name, require_approval, enabled
                FROM mcp_tool_policies
                WHERE tenant_id = ? AND service_id = ?
                """,
                rs -> {
                    saved.put(rs.getString("tool_name"), new Policy(rs.getBoolean("require_approval"), rs.getBoolean("enabled")));
                },
                tenantId,
                serviceId);
        return saved;
    }

    private Endpoint endpoint(long tenantId, String id) {
        if (BUILTIN_ID.equals(id)) {
            return new Endpoint("本地工具", builtinUrl(), "", List.of());
        }
        try {
            UUID serviceId = UUID.fromString(id);
            List<Endpoint> rows = jdbc.query(
                    """
                    SELECT name, url, transport_type, stdio_config::text AS stdio_config
                    FROM mcp_services
                    WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL AND enabled = TRUE
                    """,
                    (rs, rowNum) -> readEndpoint(rs.getString("name"), rs.getString("url"), rs.getString("transport_type"), rs.getString("stdio_config")),
                    serviceId,
                    tenantId);
            if (rows.isEmpty()) {
                return null;
            }
            Endpoint endpoint = rows.get(0);
            if (endpoint.command.isBlank() && (endpoint.url == null || endpoint.url.isBlank())) {
                return null;
            }
            return endpoint;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private JsonNode inspect(String url) {
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("url", url);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/mcp/inspect"))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.unavailable("连接 MCP 失败");
            }
            return objectMapper.readTree(response.body());
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("连接 MCP 失败");
        }
    }

    private Map<String, Object> toMetadata(String serviceId, JsonNode inspected) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("service_id", serviceId);
        metadata.put("tools", apiTools(inspected.path("tools")));
        metadata.put("instructions", inspected.path("instructions").asText(""));
        metadata.put("server_name", inspected.path("server_name").asText(""));
        metadata.put("server_version", inspected.path("server_version").asText(""));
        metadata.put("server_description", inspected.path("server_description").asText(""));
        metadata.put("synced_at", OffsetDateTime.now().toString());
        metadata.put("stale", false);
        return metadata;
    }

    private List<Map<String, Object>> apiTools(JsonNode tools) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (tools == null || !tools.isArray()) {
            return rows;
        }
        for (JsonNode tool : tools) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", tool.path("name").asText(""));
            row.put("description", tool.path("description").asText(""));
            row.put("inputSchema", tool.has("input_schema") ? tool.get("input_schema") : objectMapper.createObjectNode());
            row.put("require_approval", tool.path("require_approval").asBoolean(false));
            rows.add(row);
        }
        return rows;
    }

    private Map<String, Object> builtinView(long tenantId) {
        Map<String, Object> service = new LinkedHashMap<>();
        service.put("id", BUILTIN_ID);
        service.put("tenant_id", tenantId);
        service.put("name", "本地工具");
        service.put("description", "查询当前时间，或把两个数字相加。相加会先请你确认。");
        service.put("usage_instructions", "问现在几点会调用 current_datetime。说把两个数字相加会调用 add_numbers，并先等你确认。");
        service.put("enabled", true);
        service.put("is_builtin", true);
        service.put("transport_type", "http-streamable");
        service.put("url", builtinUrl());
        service.put("headers", Map.of());
        service.put("auth_config", Map.of());
        service.put("advanced_config", Map.of());
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("tool_count", 2);
        catalog.put("stale", false);
        catalog.put("synced_at", OffsetDateTime.now().toString());
        service.put("catalog", catalog);
        return service;
    }

    private String builtinUrl() {
        return aiBaseUrl + "/internal/mcp";
    }

    private List<Map<String, Object>> load(long tenantId, UUID id) {
        String sql = """
                SELECT id, tenant_id, name, description, usage_instructions, enabled, transport_type, url,
                       headers::text AS headers, auth_config::text AS auth_config,
                       advanced_config::text AS advanced_config, stdio_config::text AS stdio_config,
                       metadata::text AS metadata,
                       created_at, updated_at
                FROM mcp_services
                WHERE tenant_id = ? AND deleted_at IS NULL
                """;
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        if (id != null) {
            sql += " AND id = ?";
            args.add(id);
        } else {
            sql += " ORDER BY created_at ASC";
        }
        return jdbc.query(sql, (rs, rowNum) -> {
            Map<String, Object> service = new LinkedHashMap<>();
            String serviceId = rs.getObject("id", UUID.class).toString();
            service.put("id", serviceId);
            service.put("tenant_id", rs.getLong("tenant_id"));
            service.put("name", rs.getString("name"));
            service.put("description", rs.getString("description"));
            service.put("usage_instructions", rs.getString("usage_instructions"));
            service.put("enabled", rs.getBoolean("enabled"));
            service.put("is_builtin", false);
            service.put("transport_type", rs.getString("transport_type"));
            service.put("url", rs.getString("url"));
            service.put("headers", publicHeaders(readMap(rs.getString("headers"))));
            Map<String, Object> rawAuth = readMap(rs.getString("auth_config"));
            service.put("auth_config", publicAuth(rawAuth));
            service.put("credentials", credentialMeta(rawAuth));
            service.put("advanced_config", readMap(rs.getString("advanced_config")));
            service.put("stdio_config", readMap(rs.getString("stdio_config")));
            service.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
            service.put("updated_at", rs.getObject("updated_at", OffsetDateTime.class));
            String metadata = rs.getString("metadata");
            if (metadata != null && !metadata.isBlank()) {
                try {
                    JsonNode node = objectMapper.readTree(metadata);
                    Map<String, Object> catalog = new LinkedHashMap<>();
                    catalog.put("tool_count", node.path("tools").size());
                    catalog.put("stale", node.path("stale").asBoolean(false));
                    catalog.put("synced_at", node.path("synced_at").asText(""));
                    service.put("catalog", catalog);
                } catch (Exception ignored) {
                    // 没有可用目录时，卡片显示尚未同步。
                }
            }
            return service;
        }, args.toArray());
    }

    private Map<String, Object> policyRow(long tenantId, String serviceId, String toolName, boolean approval, boolean enabled) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", tenantId + ":" + serviceId + ":" + toolName);
        row.put("tenant_id", tenantId);
        row.put("service_id", serviceId);
        row.put("tool_name", toolName);
        row.put("require_approval", approval);
        row.put("enabled", enabled);
        return row;
    }

    private Map<String, Object> credentialMeta(Map<String, Object> auth) {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String key : SECRET_FIELDS) {
            Object value = auth.get(key);
            fields.put(key, Map.of("configured", value != null && !String.valueOf(value).isBlank()));
        }
        return fields;
    }

    private Map<String, Object> publicAuth(Map<String, Object> auth) {
        Map<String, Object> copy = new LinkedHashMap<>(auth);
        for (String key : SECRET_FIELDS) {
            Object value = copy.remove(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                copy.put(key + "_configured", true);
            }
        }
        return copy;
    }

    private Map<String, Object> publicHeaders(Map<String, Object> headers) {
        Map<String, Object> copy = new LinkedHashMap<>();
        headers.forEach((key, value) -> copy.put(key, secretHeader(key) && value != null && !String.valueOf(value).isBlank() ? "" : value));
        return copy;
    }

    private JsonNode sealAuth(JsonNode incoming, JsonNode stored) {
        ObjectNode object = incoming instanceof ObjectNode node ? node.deepCopy() : objectMapper.createObjectNode();
        ObjectNode previous = stored instanceof ObjectNode node ? node : objectMapper.createObjectNode();
        for (String key : SECRET_FIELDS) {
            String value = object.path(key).asText("");
            if (value.isBlank()) {
                if (previous.hasNonNull(key) && !previous.get(key).asText("").isBlank()) {
                    object.set(key, previous.get(key));
                } else {
                    object.remove(key);
                }
            } else {
                object.put(key, secrets.encrypt(value));
            }
        }
        return object;
    }

    private JsonNode sealHeaders(JsonNode incoming, JsonNode stored) {
        ObjectNode object = incoming instanceof ObjectNode node ? node.deepCopy() : objectMapper.createObjectNode();
        ObjectNode previous = stored instanceof ObjectNode node ? node : objectMapper.createObjectNode();
        List<String> names = new ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        for (String name : names) {
            if (!secretHeader(name)) {
                continue;
            }
            String value = object.path(name).asText("");
            if (value.isBlank() && previous.hasNonNull(name)) {
                object.set(name, previous.get(name));
            } else if (!value.isBlank()) {
                object.put(name, secrets.encrypt(value));
            }
        }
        return object;
    }

    private JsonNode storedSecrets(long tenantId, UUID serviceId) {
        return jdbc.query(
                """
                SELECT headers::text AS headers, auth_config::text AS auth_config
                FROM mcp_services
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                rs -> {
                    ObjectNode node = objectMapper.createObjectNode();
                    if (!rs.next()) {
                        node.set("headers", objectMapper.createObjectNode());
                        node.set("auth_config", objectMapper.createObjectNode());
                        return node;
                    }
                    node.set("headers", readNode(rs.getString("headers")));
                    node.set("auth_config", readNode(rs.getString("auth_config")));
                    return node;
                },
                serviceId,
                tenantId);
    }

    private JsonNode readNode(String json) {
        try {
            JsonNode node = objectMapper.readTree(json == null || json.isBlank() ? "{}" : json);
            return node.isObject() ? node : objectMapper.createObjectNode();
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private static boolean secretHeader(String name) {
        String key = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
        return "authorization".equals(key) || "x-api-key".equals(key) || "api-key".equals(key);
    }

    private Map<String, Object> readMap(String json) {
        try {
            if (json == null || json.isBlank()) {
                return new LinkedHashMap<>();
            }
            return cast(objectMapper.readValue(json, Map.class));
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private String json(JsonNode node, String fallback) {
        if (node == null || node.isNull()) {
            return fallback;
        }
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception ex) {
            return fallback;
        }
    }

    private String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw ApiException.badRequest("无法保存 MCP 目录");
        }
    }

    private static UUID parseUserId(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound("MCP 服务不存在");
        }
    }

    private static String requiredText(JsonNode body, String field, String message) {
        String value = body == null ? "" : body.path(field).asText("").trim();
        if (value.isBlank()) {
            throw ApiException.badRequest(message);
        }
        return value;
    }

    private static String requiredUrl(JsonNode body) {
        String url = requiredText(body, "url", "服务地址不能为空");
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("服务地址无效");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw ApiException.badRequest("服务地址需要以 http 或 https 开头");
        }
        return url;
    }

    private JsonNode inspectService(Map<String, Object> service) {
        if ("stdio".equals(String.valueOf(service.get("transport_type")))) {
            Object config = service.get("stdio_config");
            Map<String, Object> stdio = config instanceof Map<?, ?> map ? cast(map) : Map.of();
            return inspectStdio(String.valueOf(stdio.get("command")), stdio.get("args"));
        }
        return inspect(String.valueOf(service.get("url")));
    }

    private JsonNode inspectStdio(String command, Object args) {
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("command", command == null ? "" : command);
            if (args instanceof List<?> list) {
                for (Object arg : list) {
                    body.withArray("args").add(String.valueOf(arg));
                }
            }
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/mcp/inspect"))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.unavailable("连接 MCP 失败");
            }
            return objectMapper.readTree(response.body());
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("连接 MCP 失败");
        }
    }

    private JsonNode stdioConfig(JsonNode body, String transport) {
        if (!"stdio".equals(transport)) {
            return objectMapper.createObjectNode();
        }
        JsonNode config = body == null ? null : body.get("stdio_config");
        String command = config == null ? "" : config.path("command").asText("").trim();
        if (!"uvx".equals(command) && !"npx".equals(command) && !"python3".equals(command)) {
            throw ApiException.badRequest("stdio 命令只允许 uvx、npx 或 python3");
        }
        ObjectNode object = objectMapper.createObjectNode();
        object.put("command", command);
        var args = object.putArray("args");
        JsonNode incoming = config.get("args");
        if (incoming != null && incoming.isArray()) {
            int count = 0;
            for (JsonNode arg : incoming) {
                if (count++ >= 8) {
                    break;
                }
                String text = arg.asText("").trim();
                if (!allowedStdioArg(command, text)) {
                    throw ApiException.badRequest("stdio 参数无效");
                }
                args.add(text);
            }
        }
        if (args.isEmpty()) {
            throw ApiException.badRequest("stdio 需要填写启动参数");
        }
        if ("python3".equals(command)) {
            String script = args.get(0).asText("");
            if (!script.endsWith(".py") || script.contains("..")) {
                throw ApiException.badRequest("python3 只能运行一个 .py 脚本");
            }
        }
        return object;
    }

    private static boolean allowedStdioArg(String command, String text) {
        if (text.isBlank() || text.contains("\n") || text.contains("\r") || text.contains(";")
                || text.contains("&") || text.contains("|") || text.contains("`") || text.contains("$")) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if ("-c".equals(lower) || "--command".equals(lower) || "-m".equals(lower) || "--module".equals(lower)
                || lower.startsWith("-c") || lower.startsWith("--command")) {
            return false;
        }
        return !"python3".equals(command) || !text.startsWith("-");
    }

    private static String transport(JsonNode body) {
        String value = body == null ? "" : body.path("transport_type").asText("http-streamable");
        if (!"sse".equals(value) && !"http-streamable".equals(value) && !"stdio".equals(value)) {
            throw ApiException.badRequest("传输方式只支持 SSE、HTTP Streamable 和 stdio");
        }
        return value;
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            return null;
        }
        String value = body.path(field).asText("").trim();
        return value.isBlank() ? null : value;
    }

    private static String textOf(Object value) {
        return value == null ? null : value.toString();
    }

    private record Policy(boolean approval, boolean enabled) {
    }

    private Endpoint readEndpoint(String name, String url, String transport, String stdioJson) {
        if (!"stdio".equals(transport)) {
            return new Endpoint(name, url == null ? "" : url, "", List.of());
        }
        String command = "";
        List<String> args = new ArrayList<>();
        try {
            JsonNode config = objectMapper.readTree(stdioJson == null || stdioJson.isBlank() ? "{}" : stdioJson);
            command = config.path("command").asText("");
            config.path("args").forEach(arg -> args.add(arg.asText("")));
        } catch (Exception ignored) {
            command = "";
        }
        return new Endpoint(name, "", command, args);
    }

    private record Endpoint(String name, String url, String command, List<String> args) {
    }
}
