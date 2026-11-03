package com.funkb.platform.wiki;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.auth.AiProperties;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class WikiPageService {

    private static final String INDEX_SLUG = "index";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String aiBaseUrl;
    private final ExecutorService workers = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "wiki-generate");
        thread.setDaemon(true);
        return thread;
    });
    private final ConcurrentHashMap<String, Integer> pending = new ConcurrentHashMap<>();

    public WikiPageService(JdbcTemplate jdbc, ObjectMapper objectMapper, AiProperties aiProperties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        String configured = aiProperties.baseUrl() == null ? "http://localhost:8090" : aiProperties.baseUrl().trim();
        this.aiBaseUrl = configured.replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public Map<String, Object> start(long tenantId, UUID knowledgeBaseId) {
        requireBase(tenantId, knowledgeBaseId);
        jdbc.update(
                """
                UPDATE knowledge_bases
                SET indexing_strategy = jsonb_set(COALESCE(indexing_strategy, '{}'::jsonb), '{wiki_enabled}', 'true'::jsonb),
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                knowledgeBaseId,
                tenantId);
        String key = key(tenantId, knowledgeBaseId);
        if (pending.putIfAbsent(key, 0) != null) {
            return Map.of("started", false, "pending_tasks", pending.getOrDefault(key, 0));
        }
        workers.submit(() -> generate(tenantId, knowledgeBaseId, key));
        return Map.of("started", true);
    }

    public Map<String, Object> stats(long tenantId, UUID knowledgeBaseId) {
        requireBase(tenantId, knowledgeBaseId);
        List<Map<String, Object>> counts = jdbc.query(
                """
                SELECT page_type, count(*) AS n
                FROM wiki_pages
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND page_type <> 'index'
                GROUP BY page_type
                """,
                (rs, row) -> Map.of("type", rs.getString("page_type"), "n", rs.getLong("n")),
                tenantId,
                knowledgeBaseId);
        Map<String, Long> byType = new LinkedHashMap<>();
        long total = 0;
        for (Map<String, Object> row : counts) {
            long n = (Long) row.get("n");
            byType.put((String) row.get("type"), n);
            total += n;
        }
        String key = key(tenantId, knowledgeBaseId);
        boolean active = pending.containsKey(key);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total_pages", total);
        data.put("pages_by_type", byType);
        data.put("total_links", linkCount(tenantId, knowledgeBaseId));
        data.put("orphan_count", 0);
        data.put("recent_updates", List.of());
        data.put("pending_tasks", pending.getOrDefault(key, 0));
        data.put("pending_issues", 0);
        data.put("is_active", active);
        return data;
    }

    public Map<String, Object> list(
            long tenantId, UUID knowledgeBaseId, String pageType, int page, int pageSize) {
        requireBase(tenantId, knowledgeBaseId);
        int size = Math.min(Math.max(pageSize, 1), 100);
        int index = Math.max(page, 1);
        List<String> types = splitTypes(pageType);
        String typeSql = types.isEmpty() ? " AND page_type <> 'index'" : " AND page_type IN (" + placeholders(types.size()) + ")";
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        args.add(knowledgeBaseId);
        args.addAll(types);
        Long total = jdbc.queryForObject(
                "SELECT count(*) FROM wiki_pages WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL" + typeSql,
                Long.class,
                args.toArray());
        args.add(size);
        args.add((index - 1) * size);
        List<Map<String, Object>> pages = jdbc.query(
                """
                SELECT id, slug, title, page_type, status, summary, content, source_refs::text, out_links::text, version, updated_at
                FROM wiki_pages
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                """ + typeSql + " ORDER BY title ASC LIMIT ? OFFSET ?",
                (rs, row) -> pageView(rs, false),
                args.toArray());
        long count = total == null ? 0 : total;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pages", pages);
        data.put("total", count);
        data.put("page", index);
        data.put("page_size", size);
        data.put("total_pages", Math.max(1, (count + size - 1) / size));
        return data;
    }

    public Map<String, Object> get(long tenantId, UUID knowledgeBaseId, String slug) {
        requireBase(tenantId, knowledgeBaseId);
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT id, slug, title, page_type, status, summary, content, source_refs::text, out_links::text, version, updated_at
                FROM wiki_pages
                WHERE tenant_id = ? AND knowledge_base_id = ? AND slug = ? AND deleted_at IS NULL
                """,
                (rs, row) -> pageView(rs, true),
                tenantId,
                knowledgeBaseId,
                slug);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Wiki 页面不存在");
        }
        Map<String, Object> page = rows.get(0);
        page.put("in_links", inLinks(tenantId, knowledgeBaseId, slug));
        return page;
    }

    public Map<String, Object> index(long tenantId, UUID knowledgeBaseId, String types) {
        requireBase(tenantId, knowledgeBaseId);
        String intro = jdbc.query(
                """
                SELECT content FROM wiki_pages
                WHERE tenant_id = ? AND knowledge_base_id = ? AND slug = ? AND deleted_at IS NULL
                """,
                rs -> rs.next() ? rs.getString("content") : "",
                tenantId,
                knowledgeBaseId,
                INDEX_SLUG);
        List<Map<String, Object>> groups = new ArrayList<>();
        for (String type : splitTypes(types)) {
            if ("__intro_only__".equals(type) || "index".equals(type)) {
                continue;
            }
            List<Map<String, Object>> items = jdbc.query(
                    """
                    SELECT slug, title, summary FROM wiki_pages
                    WHERE tenant_id = ? AND knowledge_base_id = ? AND page_type = ? AND deleted_at IS NULL
                    ORDER BY title ASC LIMIT 50
                    """,
                    (rs, row) -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("slug", rs.getString("slug"));
                        item.put("title", rs.getString("title"));
                        item.put("summary", rs.getString("summary"));
                        return item;
                    },
                    tenantId,
                    knowledgeBaseId,
                    type);
            Map<String, Object> group = new LinkedHashMap<>();
            group.put("type", type);
            group.put("total", items.size());
            group.put("items", items);
            group.put("next_cursor", "");
            groups.add(group);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("intro", intro == null ? "" : intro);
        data.put("version", 1);
        data.put("groups", groups);
        return data;
    }

    public Map<String, Object> graph(long tenantId, UUID knowledgeBaseId) {
        requireBase(tenantId, knowledgeBaseId);
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT slug, title, page_type, out_links::text AS out_links
                FROM wiki_pages
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND page_type <> 'index'
                ORDER BY title ASC
                """,
                (rs, row) -> {
                    Map<String, Object> node = new LinkedHashMap<>();
                    node.put("slug", rs.getString("slug"));
                    node.put("title", rs.getString("title"));
                    node.put("page_type", rs.getString("page_type"));
                    node.put("links", readList(rs.getString("out_links")));
                    return node;
                },
                tenantId,
                knowledgeBaseId);
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            @SuppressWarnings("unchecked")
            List<String> links = (List<String>) row.get("links");
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("slug", row.get("slug"));
            node.put("title", row.get("title"));
            node.put("page_type", row.get("page_type"));
            node.put("link_count", links.size());
            nodes.add(node);
            for (String target : links) {
                edges.add(Map.of("source", row.get("slug"), "target", target));
            }
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("mode", "overview");
        meta.put("total", nodes.size());
        meta.put("returned", nodes.size());
        meta.put("truncated", false);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("nodes", nodes);
        data.put("edges", edges);
        data.put("meta", meta);
        return data;
    }

    public Map<String, Object> search(long tenantId, UUID knowledgeBaseId, String query, int limit) {
        requireBase(tenantId, knowledgeBaseId);
        String pattern = "%" + (query == null ? "" : query.trim()) + "%";
        int size = Math.min(Math.max(limit, 1), 50);
        List<Map<String, Object>> pages = jdbc.query(
                """
                SELECT id, slug, title, page_type, status, summary, content, source_refs::text, out_links::text, version, updated_at
                FROM wiki_pages
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND page_type <> 'index'
                  AND (title ILIKE ? OR summary ILIKE ? OR content ILIKE ?)
                ORDER BY title ASC LIMIT ?
                """,
                (rs, row) -> pageView(rs, false),
                tenantId,
                knowledgeBaseId,
                pattern,
                pattern,
                pattern,
                size);
        return Map.of("pages", pages);
    }

    public Map<String, Object> folders(String parentId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("parent_id", parentId == null ? "" : parentId);
        data.put("folders", List.of());
        return data;
    }

    private void generate(long tenantId, UUID knowledgeBaseId, String key) {
        try {
            List<Doc> docs = jdbc.query(
                    """
                    SELECT id::text AS id, COALESCE(NULLIF(title, ''), file_name, '未命名文档') AS title
                    FROM knowledges
                    WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND parse_status = 'completed'
                    ORDER BY created_at ASC
                    """,
                    (rs, row) -> new Doc(rs.getString("id"), rs.getString("title")),
                    tenantId,
                    knowledgeBaseId);
            pending.put(key, docs.size());
            String modelId = jdbc.query(
                    "SELECT summary_model_id FROM knowledge_bases WHERE id = ? AND tenant_id = ?",
                    rs -> rs.next() ? rs.getString(1) : null,
                    knowledgeBaseId,
                    tenantId);
            List<Draft> written = new ArrayList<>();
            for (Doc doc : docs) {
                String text = documentText(doc.id());
                Draft draft = askModel(tenantId, modelId, doc.title(), text);
                String slug = "d" + doc.id().replace("-", "").substring(0, 12);
                String content = draft.content() + "\n\n相关页面：[[overview|知识库概览]]";
                save(tenantId, knowledgeBaseId, slug, doc.title(), "summary", draft.summary(), content, List.of(doc.id()), List.of("overview"));
                written.add(new Draft(slug, doc.title(), draft.summary(), content));
                pending.put(key, Math.max(0, pending.getOrDefault(key, 1) - 1));
            }
            saveOverview(tenantId, knowledgeBaseId, written);
            saveIntro(tenantId, knowledgeBaseId, written);
        } catch (Exception ex) {
            pending.put(key, 0);
        } finally {
            pending.remove(key);
        }
    }

    private void saveOverview(long tenantId, UUID knowledgeBaseId, List<Draft> pages) {
        StringBuilder body = new StringBuilder("# 知识库里有什么\n\n这库目前收了 " + pages.size() + " 篇文档。\n\n");
        List<String> links = new ArrayList<>();
        for (Draft page : pages) {
            body.append("- [[").append(page.slug()).append('|').append(page.title()).append("]]");
            if (!page.summary().isBlank()) {
                body.append(" — ").append(page.summary());
            }
            body.append('\n');
            links.add(page.slug());
        }
        save(tenantId, knowledgeBaseId, "overview", "知识库概览", "concept", "由已入库文档整理出的目录。", body.toString(), List.of(), links);
    }

    private void saveIntro(long tenantId, UUID knowledgeBaseId, List<Draft> pages) {
        StringBuilder intro = new StringBuilder("这个知识库的 Wiki 由已解析文档整理而来。");
        for (Draft page : pages) {
            intro.append(page.title());
            if (!page.summary().isBlank()) {
                intro.append("：").append(page.summary());
            }
            intro.append(' ');
        }
        save(tenantId, knowledgeBaseId, INDEX_SLUG, "索引", "index", "", intro.toString().trim(), List.of(), List.of());
    }

    private String documentText(String knowledgeId) {
        List<String> parts = jdbc.query(
                """
                SELECT content FROM chunks
                WHERE knowledge_id = ?::uuid AND is_enabled AND chunk_type <> 'parent'
                ORDER BY chunk_index ASC LIMIT 8
                """,
                (rs, row) -> rs.getString("content"),
                knowledgeId);
        StringBuilder text = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (text.length() > 0) {
                text.append("\n\n");
            }
            text.append(part.trim());
            if (text.length() >= 2500) {
                break;
            }
        }
        return text.length() > 2500 ? text.substring(0, 2500) : text.toString();
    }

    private Draft askModel(long tenantId, String modelId, String title, String text) {
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("tenant_id", tenantId);
            if (modelId != null && !modelId.isBlank()) {
                body.put("chat_model_id", modelId);
            }
            body.put("title", title);
            body.put("text", text);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(aiBaseUrl + "/internal/v1/wiki/page"))
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                return extractive(title, text);
            }
            JsonNode payload = objectMapper.readTree(response.body());
            String summary = payload.path("summary").asText("");
            String content = payload.path("content").asText("");
            if (content.isBlank()) {
                return extractive(title, text);
            }
            return new Draft("", title, summary.isBlank() ? title : summary, content);
        } catch (Exception ex) {
            return extractive(title, text);
        }
    }

    private Draft extractive(String title, String text) {
        String compact = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        String summary = compact.length() > 80 ? compact.substring(0, 80) : (compact.isBlank() ? title : compact);
        String content = "# " + title + "\n\n" + (text == null ? "" : text);
        return new Draft("", title, summary, content);
    }

    private void save(
            long tenantId,
            UUID knowledgeBaseId,
            String slug,
            String title,
            String pageType,
            String summary,
            String content,
            List<String> sourceRefs,
            List<String> outLinks) {
        String refs = writeJson(sourceRefs);
        String links = writeJson(outLinks);
        int updated = jdbc.update(
                """
                UPDATE wiki_pages
                SET title = ?, page_type = ?, summary = ?, content = ?,
                    source_refs = CAST(? AS jsonb), out_links = CAST(? AS jsonb),
                    version = version + 1, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND knowledge_base_id = ? AND slug = ? AND deleted_at IS NULL
                """,
                title,
                pageType,
                summary,
                content,
                refs,
                links,
                tenantId,
                knowledgeBaseId,
                slug);
        if (updated > 0) {
            return;
        }
        jdbc.update(
                """
                INSERT INTO wiki_pages (
                    tenant_id, knowledge_base_id, slug, title, page_type, summary, content, source_refs, out_links
                ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb))
                """,
                tenantId,
                knowledgeBaseId,
                slug,
                title,
                pageType,
                summary,
                content,
                refs,
                links);
    }

    private Map<String, Object> pageView(java.sql.ResultSet rs, boolean withContent) throws java.sql.SQLException {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("id", rs.getObject("id").toString());
        page.put("slug", rs.getString("slug"));
        page.put("title", rs.getString("title"));
        page.put("page_type", rs.getString("page_type"));
        page.put("status", rs.getString("status"));
        page.put("summary", rs.getString("summary"));
        page.put("content", withContent ? rs.getString("content") : "");
        page.put("aliases", List.of());
        page.put("source_refs", readList(rs.getString("source_refs")));
        page.put("in_links", List.of());
        page.put("out_links", readList(rs.getString("out_links")));
        page.put("version", rs.getInt("version"));
        page.put("last_edit_source", "pipeline");
        OffsetDateTime updated = rs.getObject("updated_at", OffsetDateTime.class);
        page.put("updated_at", updated == null ? "" : updated.toString());
        return page;
    }

    private List<String> inLinks(long tenantId, UUID knowledgeBaseId, String slug) {
        return jdbc.query(
                """
                SELECT slug FROM wiki_pages
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                  AND out_links ?? ?
                """,
                (rs, row) -> rs.getString("slug"),
                tenantId,
                knowledgeBaseId,
                slug);
    }

    private long linkCount(long tenantId, UUID knowledgeBaseId) {
        Long count = jdbc.queryForObject(
                """
                SELECT COALESCE(sum(jsonb_array_length(out_links)), 0)
                FROM wiki_pages
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND page_type <> 'index'
                """,
                Long.class,
                tenantId,
                knowledgeBaseId);
        return count == null ? 0 : count;
    }

    private void requireBase(long tenantId, UUID knowledgeBaseId) {
        Integer found = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_bases WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                Integer.class,
                knowledgeBaseId,
                tenantId);
        if (found == null || found == 0) {
            throw ApiException.notFound("知识库不存在");
        }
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
            node.forEach(item -> values.add(item.asText("")));
            return values;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String writeJson(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private static List<String> splitTypes(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> types = new ArrayList<>();
        for (String part : raw.split(",")) {
            String type = part.trim();
            if (!type.isEmpty()) {
                types.add(type);
            }
        }
        return types;
    }

    private static String placeholders(int count) {
        return String.join(",", java.util.Collections.nCopies(count, "?"));
    }

    private static String key(long tenantId, UUID knowledgeBaseId) {
        return tenantId + ":" + knowledgeBaseId;
    }

    private record Doc(String id, String title) {
    }

    private record Draft(String slug, String title, String summary, String content) {
    }
}
