package com.funkb.platform.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.agent.AgentService;
import com.funkb.platform.agent.AgentService.Resolved;
import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.mcp.McpService;
import com.funkb.platform.memory.MemoryService;
import com.funkb.platform.session.SessionService.HistoryTurn;
import com.funkb.platform.web.ApiException;
import com.funkb.platform.websearch.WebSearchService;
import com.funkb.platform.web.Ids;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    private static final long SSE_TIMEOUT_MS = 10 * 60 * 1000L;
    private static final Duration STREAM_TTL = Duration.ofHours(2);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final SessionService sessions;
    private final AgentService agents;
    private final WebSearchService webSearch;
    private final McpService mcp;
    private final MemoryService memories;
    private final StringRedisTemplate redis;
    private final String aiBaseUrl;
    private final HttpClient httpClient;
    private final ExecutorService relayExecutor;
    private final ConcurrentHashMap<UUID, StreamHandle> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, StreamLog> streamLogs = new ConcurrentHashMap<>();
    private final ThreadLocal<StreamLog> recording = new ThreadLocal<>();

    public ChatService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            SessionService sessions,
            AgentService agents,
            WebSearchService webSearch,
            McpService mcp,
            MemoryService memories,
            StringRedisTemplate redis,
            AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.sessions = sessions;
        this.agents = agents;
        this.webSearch = webSearch;
        this.mcp = mcp;
        this.memories = memories;
        this.redis = redis;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.relayExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "chat-relay");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Transactional
    public SseEmitter stream(CurrentUser user, UUID sessionId, ChatRequest request, HttpServletResponse response) {
        if (request == null || request.query() == null || request.query().isBlank()) {
            throw ApiException.badRequest("问题不能为空");
        }
        sessions.get(user, sessionId);
        String sessionTitle = sessions.touchTitle(user, sessionId, request.query());
        Prepared prepared = insertMessages(user, sessionId, request, sessionTitle, null, false, null, null, null);
        return open(response, prepared);
    }

    private SseEmitter open(HttpServletResponse response, Prepared prepared) {
        StreamHandle handle = new StreamHandle(prepared.sessionId());
        active.put(prepared.assistantId(), handle);
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emitter.onCompletion(() -> active.remove(prepared.assistantId(), handle));
        emitter.onTimeout(() -> handle.cancel.set(true));
        emitter.onError(ex -> handle.cancel.set(true));
        relayExecutor.execute(() -> relay(emitter, prepared, handle));
        return emitter;
    }

    public SseEmitter agentStream(CurrentUser user, UUID sessionId, ChatRequest request, HttpServletResponse response) {
        if (request == null || request.query() == null || request.query().isBlank()) {
            throw ApiException.badRequest("问题不能为空");
        }
        Resolved resolved = agents.resolve(user.tenantId(), request.agentId(), request.knowledgeBaseIds());
        ChatRequest filled = new ChatRequest(
                request.query(),
                resolved.knowledgeBaseIds(),
                request.knowledgeIds(),
                request.agentEnabled(),
                request.channel(),
                resolved.modelId() != null ? resolved.modelId() : request.summaryModelId(),
                request.agentId(),
                request.webSearchEnabled(),
                request.mcpServiceIds());
        if (!resolved.smartReasoning() || Boolean.FALSE.equals(request.agentEnabled())) {
            return stream(user, sessionId, filled, response);
        }
        boolean web = Boolean.TRUE.equals(request.webSearchEnabled())
                && resolved.webSearchEnabled()
                && resolved.webSearchProviderId() != null;
        sessions.get(user, sessionId);
        String sessionTitle = sessions.touchTitle(user, sessionId, filled.query());
        Prepared prepared = insertMessages(
                user,
                sessionId,
                filled,
                sessionTitle,
                resolved,
                web,
                web ? webSearch.providerName(user.tenantId(), resolved.webSearchProviderId()) : null,
                web ? webSearch.parameters(user.tenantId(), resolved.webSearchProviderId()) : null,
                objectMapper.valueToTree(mcp.toolsForChat(user.tenantId(), request.mcpServiceIds(), sessionId)));
        return open(response, prepared);
    }

    public boolean isGenerating(UUID sessionId) {
        return active.values().stream().anyMatch(handle -> sessionId.equals(handle.sessionId));
    }

    public String generateTitle(CurrentUser user, UUID sessionId, String query, String chatModelId) {
        sessions.get(user, sessionId);
        String generated = requestTitle(user.tenantId(), query, chatModelId, List.of());
        if (generated == null || generated.isBlank()) {
            throw ApiException.unavailable("标题生成失败");
        }
        return sessions.forceTitle(user, sessionId, generated);
    }

    public void stop(CurrentUser user, UUID sessionId, UUID messageId) {
        sessions.get(user, sessionId);
        StreamHandle handle = active.get(messageId);
        if (handle == null) {
            return;
        }
        handle.cancel.set(true);
        InputStream upstream = handle.upstream;
        if (upstream != null) {
            try {
                upstream.close();
            } catch (IOException ignored) {
                // 关闭上游即可让转发循环退出。
            }
        }
    }

    private Prepared insertMessages(
            CurrentUser user,
            UUID sessionId,
            ChatRequest request,
            String sessionTitle,
            Resolved agent,
            boolean webSearchEnabled,
            String webProvider,
            JsonNode webParameters,
            JsonNode mcpTools) {
        OffsetDateTime now = OffsetDateTime.now();
        String requestId = UUID.randomUUID().toString();
        UUID userMessageId = UUID.randomUUID();
        UUID assistantId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO messages (
                    id, tenant_id, session_id, request_id, role, content, knowledge_references, is_completed, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'user', ?, '[]'::jsonb, TRUE, ?, ?)
                """,
                userMessageId,
                user.tenantId(),
                sessionId,
                requestId,
                request.query().strip(),
                now,
                now);
        jdbc.update(
                """
                INSERT INTO messages (
                    id, tenant_id, session_id, request_id, role, content, knowledge_references, is_completed, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'assistant', '', '[]'::jsonb, FALSE, ?, ?)
                """,
                assistantId,
                user.tenantId(),
                sessionId,
                requestId,
                now.plusNanos(1_000_000),
                now.plusNanos(1_000_000));
        jdbc.update(
                "UPDATE sessions SET updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ?",
                sessionId,
                user.tenantId());
        List<HistoryTurn> history = sessions.recentHistory(user.tenantId(), sessionId, now, 10);
        memories.capture(user.tenantId(), user.id(), request.query());
        String memory = memories.prompt(user.tenantId(), user.id(), request.query());
        return new Prepared(
                user.tenantId(),
                sessionId,
                requestId,
                assistantId,
                request.query().strip(),
                parseIds(request.knowledgeBaseIds()),
                parseIds(request.knowledgeIds()),
                blankToNull(request.summaryModelId()),
                history,
                sessionTitle,
                agent != null && agent.smartReasoning(),
                agent == null ? 0 : agent.maxIterations(),
                agent == null ? null : agent.systemPrompt(),
                webSearchEnabled,
                webProvider,
                webParameters,
                mcpTools,
                null,
                user.id(),
                memory);
    }

    public Map<String, Object> decideApproval(
            CurrentUser user, String pendingId, String decision, JsonNode modifiedArgs, String reason, Boolean allowInSession) {
        if (pendingId == null || pendingId.isBlank()) {
            throw ApiException.badRequest("缺少待确认的调用");
        }
        if (!"approve".equals(decision) && !"reject".equals(decision)) {
            throw ApiException.badRequest("只能同意或拒绝");
        }
        String key = approvalKey(pendingId);
        String raw = redis.opsForValue().get(key);
        if (raw == null || raw.isBlank()) {
            throw ApiException.notFound("这次确认已经过期");
        }
        try {
            JsonNode parsed = objectMapper.readTree(raw);
            if (!(parsed instanceof ObjectNode node) || node.path("tenant_id").asLong() != user.tenantId()) {
                throw ApiException.notFound("这次确认已经过期");
            }
            node.put("decision", decision);
            if (modifiedArgs != null && !modifiedArgs.isNull()) {
                node.set("modified_args", modifiedArgs);
            }
            if (reason != null && !reason.isBlank()) {
                node.put("reason", reason);
            }
            redis.opsForValue().set(key, objectMapper.writeValueAsString(node), Duration.ofMinutes(30));
            if ("approve".equals(decision) && Boolean.TRUE.equals(allowInSession)) {
                String session = node.path("session_id").asText("");
                if (!session.isBlank()) {
                    mcp.rememberGrant(
                            user.tenantId(),
                            UUID.fromString(session),
                            node.path("service_id").asText(""),
                            node.path("tool_name").asText(""));
                }
            }
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("无法保存确认结果");
        }
        return Map.of("success", true, "resumed", true);
    }

    private SseEmitter resumeStream(
            CurrentUser user, UUID sessionId, UUID messageId, String resumePendingId, HttpServletResponse response) {
        sessions.get(user, sessionId);
        String raw = redis.opsForValue().get(approvalKey(resumePendingId));
        if (raw == null || raw.isBlank()) {
            throw ApiException.notFound("这次确认已经过期");
        }
        JsonNode state;
        try {
            state = objectMapper.readTree(raw);
        } catch (Exception ex) {
            throw ApiException.unavailable("无法继续这次调用");
        }
        if (state.path("tenant_id").asLong() != user.tenantId()
                || !sessionId.toString().equals(state.path("session_id").asText(""))
                || !messageId.toString().equals(state.path("assistant_message_id").asText(""))) {
            throw ApiException.notFound("这次确认已经过期");
        }
        if (state.path("decision").asText("").isBlank()) {
            throw ApiException.badRequest("还没有确认这个工具");
        }
        ObjectNode body = objectMapper.createObjectNode();
        body.put("tenant_id", user.tenantId());
        body.put("query", state.path("query").asText(""));
        body.set("history", state.path("history").isArray() ? state.get("history") : objectMapper.createArrayNode());
        String modelId = state.path("chat_model_id").asText("");
        if (!modelId.isBlank()) {
            body.put("chat_model_id", modelId);
        }
        String systemPrompt = state.path("system_prompt").asText("");
        if (!systemPrompt.isBlank()) {
            body.put("system_prompt", systemPrompt);
        }
        body.set("notes", state.path("notes").isArray() ? state.get("notes") : objectMapper.createArrayNode());
        body.put("pending_id", resumePendingId);
        body.put("approved", "approve".equals(state.path("decision").asText("")));
        String reason = state.path("reason").asText("");
        if (!reason.isBlank()) {
            body.put("reason", reason);
        }
        body.put("service_url", state.path("service_url").asText(""));
        body.put("service_name", state.path("service_name").asText(""));
        body.put("tool_name", state.path("tool_name").asText(""));
        JsonNode arguments = state.has("modified_args") ? state.get("modified_args") : state.get("arguments");
        body.set("arguments", arguments == null || arguments.isNull() ? objectMapper.createObjectNode() : arguments);
        body.put("call_id", state.path("call_id").asText("mcp-tool"));
        Prepared prepared = new Prepared(
                user.tenantId(),
                sessionId,
                UUID.randomUUID().toString(),
                messageId,
                state.path("query").asText(""),
                List.of(),
                List.of(),
                modelId.isBlank() ? null : modelId,
                List.of(),
                null,
                true,
                1,
                systemPrompt.isBlank() ? null : systemPrompt,
                false,
                null,
                null,
                null,
                body,
                user.id(),
                memories.prompt(user.tenantId(), user.id(), state.path("query").asText("")));
        return open(response, prepared);
    }

    private void saveApproval(Prepared prepared, JsonNode data) {
        if (!(data instanceof ObjectNode object)) {
            return;
        }
        String pendingId = object.path("pending_id").asText("");
        if (pendingId.isBlank()) {
            return;
        }
        try {
            object.put("tenant_id", prepared.tenantId());
            object.put("session_id", prepared.sessionId().toString());
            object.put("assistant_message_id", prepared.assistantId().toString());
            redis.opsForValue().set(approvalKey(pendingId), objectMapper.writeValueAsString(object), Duration.ofMinutes(30));
        } catch (Exception ex) {
            log.warn("failed to store tool approval {}", pendingId, ex);
        }
    }

    private static String approvalKey(String pendingId) {
        return "funkb:approval:" + pendingId;
    }

    public SseEmitter continueStream(
            CurrentUser user, UUID sessionId, UUID messageId, String resumePendingId, HttpServletResponse response) {
        if (resumePendingId != null && !resumePendingId.isBlank()) {
            return resumeStream(user, sessionId, messageId, resumePendingId, response);
        }
        sessions.get(user, sessionId);
        Integer owned = jdbc.queryForObject(
                """
                SELECT count(*) FROM messages
                WHERE id = ? AND session_id = ? AND tenant_id = ? AND role = 'assistant' AND deleted_at IS NULL
                """,
                Integer.class,
                messageId,
                sessionId,
                user.tenantId());
        if (owned == null || owned == 0) {
            throw ApiException.notFound("消息不存在");
        }
        prepareSse(response);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        StreamLog streamLog = streamLogs.get(messageId);
        relayExecutor.execute(() -> {
            try {
                if (streamLog != null) {
                    tail(emitter, streamLog);
                } else if (!tailRedis(emitter, messageId)) {
                    replayStored(emitter, sessionId, messageId);
                }
            } catch (RelayClosed ignored) {
                // 客户端已断开。
            } catch (Exception ex) {
                ChatService.log.warn("continue stream failed message={}", messageId, ex);
            } finally {
                completeQuietly(emitter);
            }
        });
        return emitter;
    }

    public List<JsonNode> search(long tenantId, String query, List<String> knowledgeBaseIds, Integer matchCount) {
        int topK = matchCount == null || matchCount < 1 ? 8 : Math.min(matchCount, 30);
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("tenant_id", tenantId);
            body.put("query", query);
            body.set("knowledge_base_ids", objectMapper.valueToTree(knowledgeBaseIds == null ? List.of() : knowledgeBaseIds));
            body.put("top_k", topK);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/rag/search"))
                    .timeout(Duration.ofMinutes(2))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.unavailable("检索服务不可用");
            }
            JsonNode results = objectMapper.readTree(response.body()).path("results");
            List<JsonNode> rows = new ArrayList<>();
            if (results.isArray()) {
                results.forEach(rows::add);
            }
            return rows;
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("检索服务不可用");
        }
    }

    private void relay(SseEmitter emitter, Prepared prepared, StreamHandle handle) {
        StringBuilder answer = new StringBuilder();
        ReferenceBox references = new ReferenceBox(objectMapper.createArrayNode());
        StreamLog streamLog = new StreamLog(prepared.assistantId());
        streamLogs.put(prepared.assistantId(), streamLog);
        recording.set(streamLog);
        CompletableFuture<String> titleFuture = prepared.sessionTitle() == null
                ? null
                : CompletableFuture.supplyAsync(() -> fetchRefinedTitle(prepared), relayExecutor);
        AtomicReference<String> refinedTitle = new AtomicReference<>();
        boolean persisted = false;
        AgentSteps steps = new AgentSteps(objectMapper);
        try {
            if (handle.cancel.get()) {
                sendStop(emitter, prepared);
                persist(prepared.assistantId(), answer.toString(), references.value, steps);
                persisted = true;
                return;
            }
            sendSessionTitle(emitter, prepared, prepared.sessionTitle());
            String path = prepared.resumeBody() != null
                    ? "/internal/v1/agent/resume"
                    : (prepared.smartReasoning() ? "/internal/v1/agent/stream" : "/internal/v1/rag/chat/stream");
            String payload = prepared.resumeBody() != null
                    ? objectMapper.writeValueAsString(prepared.resumeBody())
                    : upstreamBody(prepared);
            HttpRequest upstreamRequest = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + path))
                    .timeout(Duration.ofMinutes(10))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<InputStream> upstream = httpClient.send(upstreamRequest, HttpResponse.BodyHandlers.ofInputStream());
            handle.upstream = upstream.body();
            boolean failed;
            if (upstream.statusCode() < 200 || upstream.statusCode() >= 300) {
                String detail = readLimited(upstream.body());
                sendError(emitter, prepared, "上游问答服务返回 " + upstream.statusCode() + (detail.isBlank() ? "" : ": " + detail));
                failed = true;
            } else {
                failed = readUpstream(emitter, prepared, handle, upstream.body(), answer, references, steps, titleFuture, refinedTitle);
            }
            publishRefinedTitle(emitter, prepared, titleFuture, refinedTitle);
            if (handle.cancel.get()) {
                sendStop(emitter, prepared);
            } else if (!failed) {
                sendComplete(emitter, prepared);
            }
            persist(prepared.assistantId(), answer.toString(), references.value, steps);
            persisted = true;
            if (!failed && prepared.userId() != null) {
                memories.scheduleDistill(prepared.tenantId(), prepared.userId(), prepared.query(), answer.toString());
            }
        } catch (RelayClosed ex) {
            if (!persisted) {
                persist(prepared.assistantId(), answer.toString(), references.value, steps);
            }
        } catch (Exception ex) {
            log.warn("knowledge chat relay failed session={}", prepared.sessionId(), ex);
            if (!persisted) {
                if (handle.cancel.get()) {
                    sendStop(emitter, prepared);
                } else {
                    sendError(emitter, prepared, "问答服务不可用");
                }
                persist(prepared.assistantId(), answer.toString(), references.value, steps);
            }
        } finally {
            synchronized (streamLog) {
                streamLog.done = true;
                streamLog.notifyAll();
            }
            markRedisDone(prepared.assistantId());
            recording.remove();
            completeQuietly(emitter);
            active.remove(prepared.assistantId(), handle);
        }
    }

    private boolean readUpstream(
            SseEmitter emitter,
            Prepared prepared,
            StreamHandle handle,
            InputStream body,
            StringBuilder answer,
            ReferenceBox references,
            AgentSteps steps,
            CompletableFuture<String> titleFuture,
            AtomicReference<String> refinedTitle) throws IOException {
        boolean failed = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (handle.cancel.get()) {
                    break;
                }
                if (line.isBlank() || line.startsWith(":")) {
                    continue;
                }
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) {
                    continue;
                }
                JsonNode event;
                try {
                    event = objectMapper.readTree(data);
                } catch (Exception ex) {
                    continue;
                }
                if (!(event instanceof ObjectNode object)) {
                    continue;
                }
                String type = object.path("response_type").asText("");
                steps.observe(object);
                if ("answer".equals(type)) {
                    answer.append(object.path("content").asText(""));
                } else if ("references".equals(type) && object.has("knowledge_references")) {
                    references.value = object.get("knowledge_references").deepCopy();
                    memories.rememberReferences(prepared.tenantId(), prepared.userId(), references.value);
                } else if ("error".equals(type)) {
                    failed = true;
                } else if ("complete".equals(type)) {
                    continue;
                } else if ("agent_suspend".equals(type)) {
                    saveApproval(prepared, object.get("data"));
                    continue;
                }
                object.put("id", prepared.assistantId().toString());
                object.put("session_id", prepared.sessionId().toString());
                object.put("assistant_message_id", prepared.assistantId().toString());
                send(emitter, object);
                publishRefinedTitle(emitter, prepared, titleFuture, refinedTitle);
                if (failed) {
                    break;
                }
            }
        } catch (IOException ex) {
            if (!handle.cancel.get()) {
                throw ex;
            }
        }
        return failed;
    }

    private void sendStop(SseEmitter emitter, Prepared prepared) {
        ObjectNode event = baseEvent(prepared, "stop");
        event.put("done", true);
        send(emitter, event);
    }

    private void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // 客户端已断开或已经结束。
        }
    }

    private void publishRefinedTitle(
            SseEmitter emitter,
            Prepared prepared,
            CompletableFuture<String> titleFuture,
            AtomicReference<String> refinedTitle) {
        if (titleFuture == null || !titleFuture.isDone() || refinedTitle.get() != null) {
            return;
        }
        String title;
        try {
            title = titleFuture.getNow(null);
        } catch (Exception ex) {
            title = null;
        }
        if (title == null || title.isBlank() || title.equals(prepared.sessionTitle())) {
            refinedTitle.set("");
            return;
        }
        refinedTitle.set(title);
        sendSessionTitle(emitter, prepared, title);
    }

    private String fetchRefinedTitle(Prepared prepared) {
        String generated = requestTitle(
                prepared.tenantId(), prepared.query(), prepared.chatModelId(), prepared.knowledgeBaseIds());
        if (generated == null) {
            return null;
        }
        return sessions.replaceProvisionalTitle(
                prepared.tenantId(), prepared.sessionId(), prepared.sessionTitle(), generated);
    }

    private String requestTitle(long tenantId, String query, String chatModelId, List<String> knowledgeBaseIds) {
        if (query == null || query.isBlank()) {
            return null;
        }
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("tenant_id", tenantId);
            body.put("query", query.strip());
            if (chatModelId != null && !chatModelId.isBlank()) {
                body.put("chat_model_id", chatModelId);
            }
            body.set("knowledge_base_ids", objectMapper.valueToTree(knowledgeBaseIds == null ? List.of() : knowledgeBaseIds));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/rag/title"))
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return null;
            }
            String title = objectMapper.readTree(response.body()).path("title").asText("").trim();
            return title.isBlank() ? null : title;
        } catch (Exception ex) {
            log.info("session title generation skipped: {}", ex.toString());
            return null;
        }
    }

    private void sendSessionTitle(SseEmitter emitter, Prepared prepared, String title) {
        if (title == null || title.isBlank()) {
            return;
        }
        ObjectNode event = baseEvent(prepared, "session_title");
        event.put("content", title);
        ObjectNode data = objectMapper.createObjectNode();
        data.put("session_id", prepared.sessionId().toString());
        data.put("title", title);
        event.set("data", data);
        send(emitter, event);
    }

    private void sendComplete(SseEmitter emitter, Prepared prepared) {
        ObjectNode event = baseEvent(prepared, "complete");
        event.put("done", true);
        event.set("data", objectMapper.createObjectNode());
        send(emitter, event);
    }

    private void sendError(SseEmitter emitter, Prepared prepared, String message) {
        ObjectNode event = baseEvent(prepared, "error");
        event.put("content", message);
        event.put("done", true);
        send(emitter, event);
    }

    private ObjectNode baseEvent(Prepared prepared, String type) {
        ObjectNode event = objectMapper.createObjectNode();
        event.put("id", prepared.assistantId().toString());
        event.put("response_type", type);
        event.put("session_id", prepared.sessionId().toString());
        event.put("assistant_message_id", prepared.assistantId().toString());
        return event;
    }

    private void send(SseEmitter emitter, ObjectNode event) {
        try {
            sendRaw(emitter, objectMapper.writeValueAsString(event));
        } catch (RelayClosed ex) {
            throw ex;
        } catch (Exception ex) {
            throw new RelayClosed(ex);
        }
    }

    private void sendRaw(SseEmitter emitter, String payload) {
        StreamLog streamLog = recording.get();
        if (streamLog != null) {
            synchronized (streamLog) {
                streamLog.events.add(payload);
                streamLog.notifyAll();
            }
            appendRedis(streamLog.messageId, payload);
        }
        try {
            emitter.send(SseEmitter.event().data(payload, MediaType.TEXT_PLAIN));
        } catch (Exception ex) {
            throw new RelayClosed(ex);
        }
    }

    private boolean tailRedis(SseEmitter emitter, UUID messageId) throws InterruptedException, IOException {
        String key = streamKey(messageId);
        String doneKey = key + ":done";
        int index = 0;
        boolean sent = false;
        long idleDeadline = System.currentTimeMillis() + 3_000L;
        while (true) {
            List<String> batch;
            try {
                Long size = redis.opsForList().size(key);
                long available = size == null ? 0 : size;
                batch = available > index ? redis.opsForList().range(key, index, available - 1) : List.of();
            } catch (Exception ex) {
                log.warn("sse log redis read failed {}", messageId, ex);
                return sent;
            }
            if (batch != null && !batch.isEmpty()) {
                for (String payload : batch) {
                    sendRaw(emitter, payload);
                    sent = true;
                    index++;
                }
                idleDeadline = System.currentTimeMillis() + 120_000L;
            }
            boolean done;
            try {
                done = "1".equals(redis.opsForValue().get(doneKey));
            } catch (Exception ex) {
                return sent;
            }
            if (done && (batch == null || batch.isEmpty())) {
                return sent;
            }
            if (!sent && System.currentTimeMillis() > idleDeadline) {
                return false;
            }
            if (sent && System.currentTimeMillis() > idleDeadline) {
                return true;
            }
            Thread.sleep(200);
        }
    }

    private void appendRedis(UUID messageId, String payload) {
        try {
            String key = streamKey(messageId);
            redis.opsForList().rightPush(key, payload);
            redis.expire(key, STREAM_TTL);
        } catch (Exception ex) {
            log.warn("sse log redis append failed {}", messageId, ex);
        }
    }

    private void markRedisDone(UUID messageId) {
        try {
            redis.opsForValue().set(streamKey(messageId) + ":done", "1", STREAM_TTL);
        } catch (Exception ex) {
            log.warn("sse log redis done failed {}", messageId, ex);
        }
    }

    private static String streamKey(UUID messageId) {
        return "funkb:sse:" + messageId;
    }

    private void tail(SseEmitter emitter, StreamLog streamLog) throws InterruptedException {
        int index = 0;
        while (true) {
            String payload;
            synchronized (streamLog) {
                while (index >= streamLog.events.size() && !streamLog.done) {
                    streamLog.wait(1000);
                }
                if (index >= streamLog.events.size()) {
                    return;
                }
                payload = streamLog.events.get(index++);
            }
            sendRaw(emitter, payload);
        }
    }

    private void replayStored(SseEmitter emitter, UUID sessionId, UUID messageId) throws IOException {
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT content, knowledge_references::text AS refs, is_completed
                FROM messages
                WHERE id = ? AND session_id = ?
                """,
                (rs, rowNum) -> {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("content", rs.getString("content"));
                    row.put("refs", rs.getString("refs"));
                    row.put("completed", rs.getBoolean("is_completed"));
                    return row;
                },
                messageId,
                sessionId);
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> row = rows.get(0);
        ObjectNode answer = objectMapper.createObjectNode();
        answer.put("id", messageId.toString());
        answer.put("response_type", "answer");
        answer.put("content", row.get("content") == null ? "" : row.get("content").toString());
        answer.put("done", true);
        answer.put("session_id", sessionId.toString());
        answer.put("assistant_message_id", messageId.toString());
        if (row.get("refs") != null) {
            answer.set("knowledge_references", objectMapper.readTree(row.get("refs").toString()));
        }
        sendRaw(emitter, objectMapper.writeValueAsString(answer));
        ObjectNode complete = objectMapper.createObjectNode();
        complete.put("id", messageId.toString());
        complete.put("response_type", "complete");
        complete.put("done", true);
        complete.put("session_id", sessionId.toString());
        complete.set("data", objectMapper.createObjectNode());
        sendRaw(emitter, objectMapper.writeValueAsString(complete));
        if (!Boolean.TRUE.equals(row.get("completed"))) {
            jdbc.update(
                    "UPDATE messages SET is_completed = TRUE, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                    messageId);
        }
    }

    private void prepareSse(HttpServletResponse response) {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
    }

    private void persist(UUID assistantId, String content, JsonNode references, AgentSteps steps) {
        try {
            String refs = objectMapper.writeValueAsString(references == null ? objectMapper.createArrayNode() : references);
            jdbc.update(
                    """
                    UPDATE messages
                    SET content = ?, knowledge_references = CAST(? AS jsonb), agent_steps = CAST(? AS jsonb),
                        is_completed = TRUE, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """,
                    content,
                    refs,
                    objectMapper.writeValueAsString(steps.toJson()),
                    assistantId);
        } catch (Exception ex) {
            log.warn("failed to persist assistant message {}", assistantId, ex);
        }
    }

    private String upstreamBody(Prepared prepared) throws IOException {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("tenant_id", prepared.tenantId());
        body.put("session_id", prepared.sessionId().toString());
        body.put("request_id", prepared.requestId());
        body.put("query", prepared.query());
        body.set("knowledge_base_ids", objectMapper.valueToTree(prepared.knowledgeBaseIds()));
        if (!prepared.knowledgeIds().isEmpty()) {
            body.set("knowledge_ids", objectMapper.valueToTree(prepared.knowledgeIds()));
        }
        List<Map<String, String>> preferred = memories.preferredDocuments(prepared.tenantId(), prepared.userId());
        if (!preferred.isEmpty()) {
            body.set(
                    "preferred_knowledge_ids",
                    objectMapper.valueToTree(preferred.stream().map(item -> item.get("knowledge_id")).toList()));
            body.set(
                    "preferred_titles",
                    objectMapper.valueToTree(
                            preferred.stream().map(item -> item.get("title")).filter(title -> title != null && !title.isBlank()).toList()));
        }
        if (prepared.chatModelId() != null) {
            body.put("chat_model_id", prepared.chatModelId());
        }
        if (prepared.smartReasoning()) {
            body.put("max_iterations", prepared.maxIterations());
            String prompt = prepared.systemPrompt() == null ? "" : prepared.systemPrompt();
            if (prepared.memory() != null && !prepared.memory().isBlank()) {
                prompt = (prompt + "\n\n关于这位用户的长期记忆，回答时要遵守：\n" + prepared.memory()).strip();
            }
            if (!prompt.isBlank()) {
                body.put("system_prompt", prompt);
            }
            body.put("web_search_enabled", prepared.webSearchEnabled());
            if (prepared.webSearchEnabled()) {
                body.put("web_search_provider", prepared.webProvider());
                if (prepared.webParameters() != null) {
                    body.set("web_search_parameters", prepared.webParameters());
                }
            }
            if (prepared.mcpTools() != null && prepared.mcpTools().isArray() && !prepared.mcpTools().isEmpty()) {
                body.set("mcp_tools", prepared.mcpTools());
            }
        }
        if (!prepared.smartReasoning() && prepared.memory() != null && !prepared.memory().isBlank()) {
            body.put("memory", prepared.memory());
        }
        body.set("history", objectMapper.valueToTree(prepared.history()));
        return objectMapper.writeValueAsString(body);
    }

    private static String readLimited(InputStream input) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String text = reader.readLine();
            if (text == null) {
                return "";
            }
            return text.length() > 300 ? text.substring(0, 300) : text;
        } catch (IOException ex) {
            return "";
        }
    }

    private static List<String> parseIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (String value : raw) {
            if (value == null || value.isBlank()) {
                continue;
            }
            ids.add(Ids.parse(value).toString());
        }
        return ids;
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static final class AgentSteps {
        private final ObjectMapper mapper;
        private final ObjectNode step;
        private final Map<String, ObjectNode> calls = new java.util.LinkedHashMap<>();
        private final StringBuilder thought = new StringBuilder();

        private AgentSteps(ObjectMapper mapper) {
            this.mapper = mapper;
            this.step = mapper.createObjectNode();
            step.put("iteration", 0);
        }

        private void observe(JsonNode event) {
            String type = event.path("response_type").asText("");
            JsonNode data = event.path("data");
            if ("thinking".equals(type) && !event.path("done").asBoolean(false)) {
                thought.append(event.path("content").asText(""));
            } else if ("tool_call".equals(type)) {
                String id = data.path("tool_call_id").asText("");
                if (id.isBlank() || calls.containsKey(id)) {
                    return;
                }
                ObjectNode call = mapper.createObjectNode();
                call.put("id", id);
                call.put("name", data.path("tool_name").asText(""));
                call.set("args", data.path("arguments").isObject() ? data.get("arguments") : mapper.createObjectNode());
                calls.put(id, call);
            } else if ("tool_result".equals(type)) {
                ObjectNode call = calls.get(data.path("tool_call_id").asText(""));
                if (call == null) {
                    return;
                }
                String output = data.path("output").asText("");
                if (output.isBlank() && data.has("count")) {
                    output = "找到 " + data.path("count").asInt() + " 条";
                }
                if (output.isBlank()) {
                    output = data.path("query").asText("");
                }
                ObjectNode result = mapper.createObjectNode();
                result.put("success", !data.has("success") || data.path("success").asBoolean(true));
                result.put("output", output.length() > 2000 ? output.substring(0, 2000) : output);
                call.set("result", result);
            }
        }

        private JsonNode toJson() {
            if (thought.isEmpty() && calls.isEmpty()) {
                return mapper.createArrayNode();
            }
            step.put("reasoning_content", thought.toString());
            var tools = step.putArray("tool_calls");
            calls.values().forEach(tools::add);
            var steps = mapper.createArrayNode();
            steps.add(step);
            return steps;
        }
    }

    private record Prepared(
            long tenantId,
            UUID sessionId,
            String requestId,
            UUID assistantId,
            String query,
            List<String> knowledgeBaseIds,
            List<String> knowledgeIds,
            String chatModelId,
            List<HistoryTurn> history,
            String sessionTitle,
            boolean smartReasoning,
            int maxIterations,
            String systemPrompt,
            boolean webSearchEnabled,
            String webProvider,
            JsonNode webParameters,
            JsonNode mcpTools,
            JsonNode resumeBody,
            UUID userId,
            String memory) {
    }

    public record ChatRequest(
            String query,
            List<String> knowledgeBaseIds,
            List<String> knowledgeIds,
            Boolean agentEnabled,
            String channel,
            String summaryModelId,
            String agentId,
            Boolean webSearchEnabled,
            List<String> mcpServiceIds) {
    }

    private static final class StreamHandle {
        private final UUID sessionId;
        private final AtomicBoolean cancel = new AtomicBoolean();
        private volatile InputStream upstream;

        private StreamHandle(UUID sessionId) {
            this.sessionId = sessionId;
        }
    }

    private static final class StreamLog {
        private final UUID messageId;
        private final List<String> events = new ArrayList<>();
        private boolean done;

        private StreamLog(UUID messageId) {
            this.messageId = messageId;
        }
    }

    private static final class ReferenceBox {
        private JsonNode value;

        private ReferenceBox(JsonNode value) {
            this.value = value;
        }
    }

    private static final class RelayClosed extends RuntimeException {
        private RelayClosed(Throwable cause) {
            super(cause);
        }
    }
}
