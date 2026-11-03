package com.funkb.platform.channel;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.knowledge.GalleryService;
import com.funkb.platform.session.ChatService;
import com.funkb.platform.storage.LocalFileStore;
import com.funkb.platform.session.ChatService.ChatRequest;
import com.funkb.platform.session.SessionService;
import com.funkb.platform.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class EmbedChannelService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Duration ACCESS_TTL = Duration.ofHours(12);
    private static final String ACCESS_PREFIX = "funkb:embed-access:";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final ChatService chatService;
    private final SessionService sessions;
    private final LocalFileStore files;

    public EmbedChannelService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            StringRedisTemplate redis,
            ChatService chatService,
            SessionService sessions,
            LocalFileStore files) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.chatService = chatService;
        this.sessions = sessions;
        this.files = files;
    }

    public List<ChannelView> list(long tenantId, String agentId) {
        String agent = agentId == null || agentId.isBlank() ? null : agentId.trim();
        return jdbc.query(
                SELECT + """
                 WHERE tenant_id = ? AND deleted_at IS NULL
                   AND (?::text IS NULL OR agent_id = ?)
                 ORDER BY created_at DESC
                """,
                (rs, rowNum) -> map(rs),
                tenantId,
                agent,
                agent);
    }

    public ChannelView get(long tenantId, UUID id) {
        return view(requireOwned(tenantId, id));
    }

    public ChannelView create(CurrentUser user, String agentId, ChannelWrite request) {
        String agent = agentId == null || agentId.isBlank() ? "builtin-quick-answer" : agentId.trim();
        String name = nameOf(request, "嵌入页");
        UUID id = jdbc.queryForObject(
                """
                INSERT INTO embed_channels (
                    tenant_id, creator_id, agent_id, name, welcome_message, allowed_origins,
                    rate_limit_per_minute, primary_color, page_title, header_title_mode,
                    show_suggested_questions, widget_position, allow_web_search, allow_file_upload,
                    default_locale, knowledge_base_ids, publish_token
                ) VALUES (
                    ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?
                )
                RETURNING id
                """,
                UUID.class,
                user.tenantId(),
                user.id(),
                agent,
                name,
                text(request == null ? null : request.welcomeMessage()),
                json(origins(request == null ? null : request.allowedOrigins())),
                limit(request == null ? null : request.rateLimitPerMinute()),
                blankToNull(request == null ? null : request.primaryColor()),
                blankToNull(request == null ? null : request.pageTitle()),
                mode(request == null ? null : request.headerTitleMode()),
                request == null || request.showSuggestedQuestions() == null || request.showSuggestedQuestions(),
                position(request == null ? null : request.widgetPosition()),
                request != null && Boolean.TRUE.equals(request.allowWebSearch()),
                request != null && Boolean.TRUE.equals(request.allowFileUpload()),
                locale(request == null ? null : request.defaultLocale()),
                json(cleanIds(request == null ? null : request.knowledgeBaseIds())),
                token(""));
        return get(user.tenantId(), id);
    }

    public ChannelView update(long tenantId, UUID id, ChannelWrite request) {
        Channel current = requireOwned(tenantId, id);
        if (request == null) {
            return view(current);
        }
        jdbc.update(
                """
                UPDATE embed_channels
                SET name = ?, welcome_message = ?, allowed_origins = CAST(? AS jsonb),
                    rate_limit_per_minute = ?, primary_color = ?, page_title = ?, header_title_mode = ?,
                    show_suggested_questions = ?, widget_position = ?, allow_web_search = ?, allow_file_upload = ?,
                    default_locale = ?, knowledge_base_ids = CAST(? AS jsonb), enabled = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                request.name() == null || request.name().isBlank() ? current.name() : request.name().strip(),
                request.welcomeMessage() == null ? current.welcomeMessage() : request.welcomeMessage(),
                json(request.allowedOrigins() == null ? current.allowedOrigins() : origins(request.allowedOrigins())),
                request.rateLimitPerMinute() == null ? current.rateLimitPerMinute() : limit(request.rateLimitPerMinute()),
                request.primaryColor() == null ? current.primaryColor() : blankToNull(request.primaryColor()),
                request.pageTitle() == null ? current.pageTitle() : blankToNull(request.pageTitle()),
                request.headerTitleMode() == null ? current.headerTitleMode() : mode(request.headerTitleMode()),
                request.showSuggestedQuestions() == null ? current.showSuggestedQuestions() : request.showSuggestedQuestions(),
                request.widgetPosition() == null ? current.widgetPosition() : position(request.widgetPosition()),
                request.allowWebSearch() == null ? current.allowWebSearch() : request.allowWebSearch(),
                request.allowFileUpload() == null ? current.allowFileUpload() : request.allowFileUpload(),
                request.defaultLocale() == null ? current.defaultLocale() : locale(request.defaultLocale()),
                json(request.knowledgeBaseIds() == null ? current.knowledgeBaseIds() : cleanIds(request.knowledgeBaseIds())),
                request.enabled() == null ? current.enabled() : request.enabled(),
                id,
                tenantId);
        return get(tenantId, id);
    }

    public void delete(long tenantId, UUID id) {
        requireOwned(tenantId, id);
        jdbc.update(
                "UPDATE embed_channels SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ?",
                id,
                tenantId);
    }

    public ChannelView rotate(long tenantId, UUID id) {
        requireOwned(tenantId, id);
        jdbc.update(
                "UPDATE embed_channels SET publish_token = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ?",
                token(""),
                id,
                tenantId);
        return get(tenantId, id);
    }

    public Map<String, Integer> stats(long tenantId, UUID id) {
        requireOwned(tenantId, id);
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM embed_sessions WHERE channel_id = ?",
                Integer.class,
                id);
        return Map.of("session_count", count == null ? 0 : count);
    }

    public Map<String, Object> previewSession(long tenantId, UUID id) {
        Channel channel = requireOwned(tenantId, id);
        return issue(channel);
    }

    public Map<String, Object> exchange(String channelId, HttpServletRequest request) {
        Channel channel = requireVisitor(channelId, request);
        return issue(channel);
    }

    public PublicConfig config(String channelId, HttpServletRequest request) {
        Channel channel = requireVisitor(channelId, request);
        String title = channel.pageTitle() == null || channel.pageTitle().isBlank() ? channel.name() : channel.pageTitle();
        return new PublicConfig(
                channel.id().toString(),
                channel.name(),
                title,
                channel.knowledgeBaseIds(),
                channel.agentId(),
                agentName(channel.agentId()),
                channel.welcomeMessage(),
                channel.primaryColor(),
                channel.pageTitle(),
                channel.headerTitleMode(),
                channel.showSuggestedQuestions(),
                channel.widgetPosition(),
                channel.allowWebSearch(),
                channel.allowFileUpload(),
                false,
                false,
                channel.defaultLocale());
    }

    public Map<String, String> createSession(String channelId, HttpServletRequest request) {
        Channel channel = requireVisitor(channelId, request);
        if (channel.creatorId() == null) {
            throw ApiException.badRequest("嵌入页还没有所属用户");
        }
        UUID sessionId = jdbc.queryForObject(
                "INSERT INTO sessions (tenant_id, user_id, title) VALUES (?, ?, '') RETURNING id",
                UUID.class,
                channel.tenantId(),
                channel.creatorId());
        String sig = token("");
        jdbc.update(
                "INSERT INTO embed_sessions (session_id, channel_id, sig) VALUES (?, ?, ?)",
                sessionId,
                channel.id(),
                sig);
        return Map.of("id", sessionId.toString(), "sig", sig);
    }

    public List<SessionService.MessageView> messages(String channelId, String sessionId, Integer limit, String beforeTime, HttpServletRequest request) {
        Channel channel = requireVisitor(channelId, request);
        UUID id = parse(sessionId, "会话不存在");
        requireSig(channel, id, request.getHeader("X-Embed-Session"));
        return sessions.loadMessages(visitor(channel), id, limit, beforeTime);
    }

    public Map<String, Object> suggestedQuestions() {
        return Map.of("questions", List.of());
    }

    public SseEmitter chat(String channelId, JsonNode body, HttpServletRequest request, HttpServletResponse response) {
        Channel channel = requireVisitor(channelId, request);
        String query = body == null ? "" : body.path("query").asText("");
        UUID sessionId = parse(body == null ? "" : body.path("session_id").asText(""), "会话不存在");
        requireSig(channel, sessionId, request.getHeader("X-Embed-Session"));
        ChatRequest chat = new ChatRequest(
                query,
                channel.knowledgeBaseIds(),
                List.of(),
                false,
                "embed",
                null,
                "builtin-quick-answer",
                false,
                List.of());
        return chatService.stream(visitor(channel), sessionId, chat, response);
    }

    private Map<String, Object> issue(Channel channel) {
        String access = token("ems_");
        redis.opsForValue().set(ACCESS_PREFIX + access, channel.id().toString(), ACCESS_TTL);
        return Map.of("session_token", access, "expires_in", ACCESS_TTL.toSeconds());
    }

    public GalleryService.StoredFile readFile(String channelId, String filePath, HttpServletRequest request) {
        Channel channel = requireVisitor(channelId, request, false);
        String path = filePath == null ? "" : filePath.trim();
        if (path.isEmpty() || path.contains("..") || path.contains("\\") || path.indexOf('\0') >= 0) {
            throw ApiException.badRequest("文件路径无效");
        }
        if (!path.startsWith("local://" + channel.tenantId() + "/")) {
            throw ApiException.forbidden("文件不在这个嵌入页的知识库里");
        }
        List<UUID> bases = new ArrayList<>();
        for (String raw : channel.knowledgeBaseIds()) {
            try {
                bases.add(UUID.fromString(raw));
            } catch (IllegalArgumentException ignored) {
                // 渠道上的无效知识库编号不参与匹配。
            }
        }
        if (bases.isEmpty()) {
            throw ApiException.notFound("文件不存在");
        }
        String placeholders = String.join(", ", bases.stream().map(id -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(channel.tenantId());
        args.add(path);
        args.addAll(bases);
        Long found = jdbc.queryForObject(
                "SELECT count(*) FROM knowledges WHERE tenant_id = ? AND file_path = ? AND deleted_at IS NULL AND knowledge_base_id IN ("
                        + placeholders
                        + ")",
                Long.class,
                args.toArray());
        if (found == null || found == 0) {
            throw ApiException.notFound("文件不存在");
        }
        try {
            return new GalleryService.StoredFile(files.read(path), mediaType(path));
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound("文件不存在");
        }
    }

    private Channel requireVisitor(String channelId, HttpServletRequest request) {
        return requireVisitor(channelId, request, true);
    }

    private Channel requireVisitor(String channelId, HttpServletRequest request, boolean countQuestions) {
        Channel channel = requirePublic(channelId);
        if (!channel.enabled()) {
            throw ApiException.unauthorized("channel disabled");
        }
        String presented = embedToken(request);
        if (presented.equals(channel.publishToken()) || channel.id().toString().equals(redis.opsForValue().get(ACCESS_PREFIX + presented))) {
            checkOrigin(channel, request);
            if (countQuestions) {
                consumeRate(channel, request);
            }
            return channel;
        }
        throw ApiException.unauthorized("嵌入凭证无效");
    }

    private static String mediaType(String storedPath) {
        String lower = storedPath.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".pdf")) {
            return "application/pdf";
        }
        if (lower.endsWith(".md") || lower.endsWith(".txt")) {
            return "text/plain;charset=UTF-8";
        }
        return "application/octet-stream";
    }

    private void consumeRate(Channel channel, HttpServletRequest request) {
        int limit = channel.rateLimitPerMinute() < 1 ? 30 : channel.rateLimitPerMinute();
        String key = "funkb:rl:embed:" + channel.id() + ":" + clientIp(request) + ":" + (System.currentTimeMillis() / 60000);
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1) {
                redis.expire(key, Duration.ofSeconds(70));
            }
            if (count != null && count > limit) {
                throw new ApiException(1004, HttpStatus.TOO_MANY_REQUESTS, "提问太频繁，请稍后再试");
            }
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ignored) {
            // Redis 不可用时不拦截这次访问。
        }
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        String raw = forwarded == null || forwarded.isBlank() ? request.getRemoteAddr() : forwarded.split(",")[0];
        return raw == null ? "" : raw.trim();
    }

    private void checkOrigin(Channel channel, HttpServletRequest request) {
        List<String> allowed = channel.allowedOrigins();
        if (allowed.isEmpty() || allowed.contains("*")) {
            return;
        }
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank() || allowed.contains(origin)) {
            return;
        }
        throw ApiException.badRequest("origin not allowed");
    }

    private void requireSig(Channel channel, UUID sessionId, String sig) {
        List<String> rows = jdbc.query(
                "SELECT sig FROM embed_sessions WHERE session_id = ? AND channel_id = ?",
                (rs, rowNum) -> rs.getString("sig"),
                sessionId,
                channel.id());
        if (rows.isEmpty() || sig == null || !sig.equals(rows.get(0))) {
            throw ApiException.notFound("会话不存在");
        }
    }

    private Channel requirePublic(String channelId) {
        UUID id = parse(channelId, "嵌入页不存在");
        List<Channel> rows = jdbc.query(SELECT + " WHERE id = ? AND deleted_at IS NULL", (rs, rowNum) -> channel(rs), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound("嵌入页不存在");
        }
        return rows.get(0);
    }

    private Channel requireOwned(long tenantId, UUID id) {
        List<Channel> rows = jdbc.query(
                SELECT + " WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                (rs, rowNum) -> channel(rs),
                id,
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("嵌入页不存在");
        }
        return rows.get(0);
    }

    private ChannelView view(Channel channel) {
        return mapChannel(channel);
    }

    private static CurrentUser visitor(Channel channel) {
        return new CurrentUser(channel.creatorId(), "embed", "", channel.tenantId(), channel.tenantId());
    }

    private static String agentName(String agentId) {
        if ("builtin-quick-answer".equals(agentId)) {
            return "快速问答";
        }
        if ("builtin-smart-reasoning".equals(agentId)) {
            return "智能推理";
        }
        return agentId;
    }

    private static String embedToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, "Embed ", 0, 6)) {
            String token = header.substring(6).trim();
            if (!token.isEmpty()) {
                return token;
            }
        }
        throw ApiException.unauthorized("嵌入凭证无效");
    }

    private static final String SELECT = """
            SELECT id, tenant_id, creator_id, agent_id, name, enabled, allowed_origins::text AS allowed_origins,
                   welcome_message, rate_limit_per_minute, primary_color, page_title, header_title_mode,
                   show_suggested_questions, widget_position, allow_web_search, allow_file_upload, default_locale,
                   knowledge_base_ids::text AS knowledge_base_ids, publish_token, created_at, updated_at
            FROM embed_channels
            """;

    private Channel channel(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Channel(
                rs.getObject("id", UUID.class),
                rs.getLong("tenant_id"),
                rs.getObject("creator_id", UUID.class),
                rs.getString("agent_id"),
                rs.getString("name"),
                rs.getBoolean("enabled"),
                readList(rs.getString("allowed_origins")),
                rs.getString("welcome_message"),
                rs.getInt("rate_limit_per_minute"),
                rs.getString("primary_color"),
                rs.getString("page_title"),
                rs.getString("header_title_mode"),
                rs.getBoolean("show_suggested_questions"),
                rs.getString("widget_position"),
                rs.getBoolean("allow_web_search"),
                rs.getBoolean("allow_file_upload"),
                rs.getString("default_locale"),
                readList(rs.getString("knowledge_base_ids")),
                rs.getString("publish_token"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private ChannelView map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return mapChannel(channel(rs));
    }

    private static ChannelView mapChannel(Channel channel) {
        return new ChannelView(
                channel.id().toString(),
                channel.tenantId(),
                channel.agentId(),
                channel.name(),
                channel.enabled(),
                channel.allowedOrigins(),
                channel.welcomeMessage() == null ? "" : channel.welcomeMessage(),
                channel.rateLimitPerMinute(),
                channel.primaryColor(),
                channel.pageTitle(),
                channel.headerTitleMode(),
                channel.showSuggestedQuestions(),
                channel.widgetPosition(),
                channel.allowWebSearch(),
                channel.allowFileUpload(),
                channel.defaultLocale(),
                channel.knowledgeBaseIds(),
                channel.publishToken(),
                channel.createdAt(),
                channel.updatedAt());
    }

    private List<String> readList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> values = new ArrayList<>();
            node.forEach(item -> {
                if (item.isTextual() && !item.asText().isBlank()) {
                    values.add(item.asText());
                }
            });
            return values;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String json(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values);
        } catch (Exception ex) {
            throw ApiException.badRequest("嵌入配置无法保存");
        }
    }

    private static List<String> origins(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of("http://localhost:5173", "http://127.0.0.1:5173");
        }
        return clean(values);
    }

    private static List<String> cleanIds(List<String> values) {
        return values == null ? List.of() : clean(values);
    }

    private static List<String> clean(List<String> values) {
        List<String> unique = new ArrayList<>();
        for (String value : values) {
            if (value == null || value.isBlank() || unique.contains(value.strip())) {
                continue;
            }
            unique.add(value.strip());
        }
        return unique;
    }

    private static String nameOf(ChannelWrite request, String fallback) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            return fallback;
        }
        String name = request.name().strip();
        if (name.length() > 255) {
            throw ApiException.badRequest("名称不能超过 255 个字符");
        }
        return name;
    }

    private static int limit(Integer value) {
        if (value == null || value < 1) {
            return 30;
        }
        return Math.min(value, 600);
    }

    private static String mode(String value) {
        return "session".equals(value) ? "session" : "channel";
    }

    private static String position(String value) {
        return switch (value == null ? "" : value) {
            case "bottom-left", "top-right", "top-left" -> value;
            default -> "bottom-right";
        };
    }

    private static String locale(String value) {
        return value == null || value.isBlank() ? "zh-CN" : value.strip();
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String token(String prefix) {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return prefix + HexFormat.of().formatHex(bytes);
    }

    private static UUID parse(String value, String message) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound(message);
        }
    }

    public record ChannelWrite(
            String name,
            @JsonProperty("welcome_message") String welcomeMessage,
            @JsonProperty("allowed_origins") List<String> allowedOrigins,
            @JsonProperty("rate_limit_per_minute") Integer rateLimitPerMinute,
            @JsonProperty("primary_color") String primaryColor,
            @JsonProperty("page_title") String pageTitle,
            @JsonProperty("header_title_mode") String headerTitleMode,
            @JsonProperty("show_suggested_questions") Boolean showSuggestedQuestions,
            @JsonProperty("widget_position") String widgetPosition,
            @JsonProperty("allow_web_search") Boolean allowWebSearch,
            @JsonProperty("allow_file_upload") Boolean allowFileUpload,
            @JsonProperty("default_locale") String defaultLocale,
            @JsonProperty("knowledge_base_ids") List<String> knowledgeBaseIds,
            Boolean enabled) {
    }

    public record ChannelView(
            String id,
            @JsonProperty("tenant_id") long tenantId,
            @JsonProperty("agent_id") String agentId,
            String name,
            boolean enabled,
            @JsonProperty("allowed_origins") List<String> allowedOrigins,
            @JsonProperty("welcome_message") String welcomeMessage,
            @JsonProperty("rate_limit_per_minute") int rateLimitPerMinute,
            @JsonProperty("primary_color") String primaryColor,
            @JsonProperty("page_title") String pageTitle,
            @JsonProperty("header_title_mode") String headerTitleMode,
            @JsonProperty("show_suggested_questions") boolean showSuggestedQuestions,
            @JsonProperty("widget_position") String widgetPosition,
            @JsonProperty("allow_web_search") boolean allowWebSearch,
            @JsonProperty("allow_file_upload") boolean allowFileUpload,
            @JsonProperty("default_locale") String defaultLocale,
            @JsonProperty("knowledge_base_ids") List<String> knowledgeBaseIds,
            @JsonProperty("publish_token") String publishToken,
            @JsonProperty("created_at") OffsetDateTime createdAt,
            @JsonProperty("updated_at") OffsetDateTime updatedAt) {
    }

    public record PublicConfig(
            @JsonProperty("channel_id") String channelId,
            String name,
            @JsonProperty("display_title") String displayTitle,
            @JsonProperty("knowledge_base_ids") List<String> knowledgeBaseIds,
            @JsonProperty("agent_id") String agentId,
            @JsonProperty("agent_name") String agentName,
            @JsonProperty("welcome_message") String welcomeMessage,
            @JsonProperty("primary_color") String primaryColor,
            @JsonProperty("page_title") String pageTitle,
            @JsonProperty("header_title_mode") String headerTitleMode,
            @JsonProperty("show_suggested_questions") boolean showSuggestedQuestions,
            @JsonProperty("widget_position") String widgetPosition,
            @JsonProperty("allow_web_search") boolean allowWebSearch,
            @JsonProperty("allow_file_upload") boolean allowFileUpload,
            @JsonProperty("agent_web_search_enabled") boolean agentWebSearchEnabled,
            @JsonProperty("agent_image_upload_enabled") boolean agentImageUploadEnabled,
            @JsonProperty("default_locale") String defaultLocale) {
    }

    private record Channel(
            UUID id,
            long tenantId,
            UUID creatorId,
            String agentId,
            String name,
            boolean enabled,
            List<String> allowedOrigins,
            String welcomeMessage,
            int rateLimitPerMinute,
            String primaryColor,
            String pageTitle,
            String headerTitleMode,
            boolean showSuggestedQuestions,
            String widgetPosition,
            boolean allowWebSearch,
            boolean allowFileUpload,
            String defaultLocale,
            List<String> knowledgeBaseIds,
            String publishToken,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }
}
