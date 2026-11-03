package com.funkb.platform.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.funkb.platform.storage.LocalFileStore;
import com.funkb.platform.web.ApiException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class GalleryService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final LocalFileStore fileStore;

    public GalleryService(JdbcTemplate jdbc, ObjectMapper objectMapper, LocalFileStore fileStore) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.fileStore = fileStore;
    }

    public Map<String, Object> config(long tenantId, UUID kbId) {
        requireKnowledgeBase(tenantId, kbId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("attribute_sources", List.of("builtin"));
        data.put("attributes", List.of(
                attribute("builtin:caption", "caption", "text", "描述", true, true),
                attribute("builtin:ocr_text", "ocr_text", "text", "OCR 文本", true, false),
                attribute("builtin:created_at", "created_at", "date", "创建时间", false, true)));
        data.put("mode", "all");
        data.put("status", Map.of());
        return data;
    }

    public Map<String, Object> list(long tenantId, UUID kbId, JsonNode body, Map<String, String> query) {
        requireKnowledgeBase(tenantId, kbId);
        String keyword = text(body, query, "keyword");
        Boolean enabled = bool(body, query, "is_enabled");
        List<String> knowledgeIds = texts(body, query, "knowledge_ids");
        String sortBy = text(body, query, "sort_by");
        boolean ascending = "asc".equalsIgnoreCase(text(body, query, "sort_order"));
        int page = positive(number(body, query, "page"), 1);
        int pageSize = Math.min(positive(number(body, query, "page_size"), 20), 1000);

        List<Map<String, Object>> images = new ArrayList<>();
        jdbc.query(
                """
                SELECT c.id::text AS chunk_id, c.chunk_type, c.is_enabled, c.created_at, c.updated_at,
                       c.image_info::text AS image_info, k.id::text AS knowledge_id,
                       COALESCE(NULLIF(k.title, ''), k.file_name, '') AS source_name
                FROM chunks c
                JOIN knowledges k ON k.id = c.knowledge_id
                WHERE c.tenant_id = ? AND c.knowledge_base_id = ? AND k.deleted_at IS NULL
                  AND c.image_info IS NOT NULL
                """,
                rs -> {
                    if (enabled != null && enabled != rs.getBoolean("is_enabled")) {
                        return;
                    }
                    String knowledgeId = rs.getString("knowledge_id");
                    if (!knowledgeIds.isEmpty() && !knowledgeIds.contains(knowledgeId)) {
                        return;
                    }
                    JsonNode stored;
                    try {
                        stored = objectMapper.readTree(rs.getString("image_info"));
                    } catch (Exception ex) {
                        return;
                    }
                    if (stored == null || !stored.isArray()) {
                        return;
                    }
                    int index = 0;
                    for (JsonNode item : stored) {
                        String caption = item.path("caption").asText("");
                        String ocr = item.path("ocr_text").asText("");
                        if (keyword != null && !contains(caption, keyword) && !contains(ocr, keyword)) {
                            index++;
                            continue;
                        }
                        Map<String, Object> image = new LinkedHashMap<>();
                        image.put("id", rs.getString("chunk_id") + "#" + index);
                        image.put("chunk_id", rs.getString("chunk_id"));
                        image.put("knowledge_id", knowledgeId);
                        image.put("source_name", rs.getString("source_name"));
                        image.put("chunk_type", rs.getString("chunk_type"));
                        image.put("url", item.path("url").asText(""));
                        image.put("original_url", item.path("original_url").asText(""));
                        image.put("caption", caption);
                        image.put("ocr_text", ocr);
                        image.put("attrs", Map.of());
                        image.put("is_enabled", rs.getBoolean("is_enabled"));
                        image.put("status", 2);
                        image.put("created_at", rs.getObject("created_at", OffsetDateTime.class));
                        image.put("updated_at", rs.getObject("updated_at", OffsetDateTime.class));
                        images.add(image);
                        index++;
                    }
                },
                tenantId,
                kbId);

        Comparator<Map<String, Object>> order = "builtin:caption".equals(sortBy)
                ? Comparator.comparing(item -> String.valueOf(item.get("caption")), String.CASE_INSENSITIVE_ORDER)
                : Comparator.comparing(item -> String.valueOf(item.get("created_at")));
        images.sort(ascending ? order : order.reversed());
        int from = Math.min((page - 1) * pageSize, images.size());
        int to = Math.min(from + pageSize, images.size());
        Map<String, Object> bodyOut = new LinkedHashMap<>();
        bodyOut.put("success", true);
        bodyOut.put("data", images.subList(from, to));
        bodyOut.put("total", images.size());
        bodyOut.put("page", page);
        bodyOut.put("page_size", pageSize);
        return bodyOut;
    }

    public StoredFile read(long tenantId, UUID kbId, String storedPath) {
        requireKnowledgeBase(tenantId, kbId);
        if (storedPath == null || storedPath.isBlank()) {
            throw ApiException.badRequest("缺少文件路径");
        }
        Long found = jdbc.queryForObject(
                """
                SELECT count(*)
                FROM knowledges
                WHERE tenant_id = ? AND knowledge_base_id = ? AND file_path = ? AND deleted_at IS NULL
                """,
                Long.class,
                tenantId,
                kbId,
                storedPath);
        if (found == null || found == 0) {
            throw ApiException.notFound("文件不存在");
        }
        try {
            return new StoredFile(fileStore.read(storedPath), mediaType(storedPath));
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound("文件不存在");
        }
    }

    private void requireKnowledgeBase(long tenantId, UUID kbId) {
        Long found = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_bases WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                Long.class,
                kbId,
                tenantId);
        if (found == null || found == 0) {
            throw ApiException.notFound("知识库不存在");
        }
    }

    private static Map<String, Object> attribute(
            String id, String name, String type, String label, boolean searchable, boolean sortable) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("in_filter", false);
        usage.put("in_searchfield", searchable);
        usage.put("in_sortfield", sortable);
        Map<String, Object> attribute = new LinkedHashMap<>();
        attribute.put("id", id);
        attribute.put("source", "builtin");
        attribute.put("name", name);
        attribute.put("type", type);
        attribute.put("label", label);
        attribute.put("usage", usage);
        attribute.put("usage_from", "source");
        return attribute;
    }

    private static boolean contains(String value, String keyword) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT));
    }

    private static String text(JsonNode body, Map<String, String> query, String name) {
        if (body != null && body.hasNonNull(name)) {
            String value = body.path(name).asText("").trim();
            return value.isEmpty() ? null : value;
        }
        String value = query.get(name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static List<String> texts(JsonNode body, Map<String, String> query, String name) {
        List<String> values = new ArrayList<>();
        if (body != null && body.path(name).isArray()) {
            body.path(name).forEach(item -> {
                String value = item.asText("").trim();
                if (!value.isEmpty()) {
                    values.add(value);
                }
            });
            return values;
        }
        String raw = query.get(name);
        if (raw == null || raw.isBlank()) {
            return values;
        }
        for (String part : raw.split(",")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }

    private static Boolean bool(JsonNode body, Map<String, String> query, String name) {
        if (body != null && body.has(name) && !body.get(name).isNull()) {
            return body.get(name).asBoolean();
        }
        String value = query.get(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        return Boolean.parseBoolean(value);
    }

    private static int number(JsonNode body, Map<String, String> query, String name) {
        if (body != null && body.has(name) && body.get(name).canConvertToInt()) {
            return body.get(name).asInt();
        }
        try {
            return Integer.parseInt(query.getOrDefault(name, ""));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static int positive(int value, int fallback) {
        return value < 1 ? fallback : value;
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
        return "application/octet-stream";
    }

    public record StoredFile(byte[] bytes, String mediaType) {
    }
}
