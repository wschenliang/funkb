package com.funkb.platform.knowledge;

import com.funkb.platform.knowledge.KnowledgeService.KnowledgeView;
import com.funkb.platform.knowledge.KnowledgeService.TagChip;
import com.funkb.platform.web.ApiException;
import com.funkb.platform.web.PageQuery;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class KnowledgeCatalogService {

    private final JdbcTemplate jdbc;

    public KnowledgeCatalogService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<KnowledgeView> withTags(long tenantId, List<KnowledgeView> rows) {
        if (rows.isEmpty()) {
            return rows;
        }
        Map<UUID, List<TagChip>> grouped = tagsByKnowledge(tenantId, rows.stream().map(KnowledgeView::id).toList());
        List<KnowledgeView> tagged = new ArrayList<>(rows.size());
        for (KnowledgeView row : rows) {
            tagged.add(row.withTags(grouped.getOrDefault(row.id(), List.of())));
        }
        return tagged;
    }

    public Map<String, Object> listTags(long tenantId, UUID knowledgeBaseId, Integer page, Integer pageSize, String keyword) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        PageQuery query = PageQuery.of(page, pageSize, 50, 200);
        StringBuilder where = new StringBuilder(" WHERE t.tenant_id = ? AND t.knowledge_base_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        args.add(knowledgeBaseId);
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND t.name ILIKE ?");
            args.add("%" + keyword.trim() + "%");
        }
        Integer total = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_tags t" + where, Integer.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(query.pageSize());
        pageArgs.add(query.offset());
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT t.id, t.seq_id, t.name, t.color, t.sort_order,
                       (SELECT count(*) FROM knowledge_tag_links l WHERE l.tag_id = t.id) AS knowledge_count
                FROM knowledge_tags t
                """
                        + where
                        + " ORDER BY t.sort_order, t.seq_id LIMIT ? OFFSET ?",
                (rs, rowNum) -> tagRow(rs),
                pageArgs.toArray());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("data", rows);
        data.put("total", total == null ? 0 : total);
        data.put("page", query.page());
        data.put("page_size", query.pageSize());
        return data;
    }

    @Transactional
    public Map<String, Object> createTag(long tenantId, UUID knowledgeBaseId, String name, String color, Integer sortOrder) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        String cleanName = cleanName(name);
        Integer seq = jdbc.queryForObject(
                "SELECT COALESCE(MAX(seq_id), 0) + 1 FROM knowledge_tags WHERE knowledge_base_id = ?",
                Integer.class,
                knowledgeBaseId);
        UUID id = jdbc.queryForObject(
                """
                INSERT INTO knowledge_tags (tenant_id, knowledge_base_id, seq_id, name, color, sort_order)
                VALUES (?, ?, ?, ?, ?, ?)
                RETURNING id
                """,
                UUID.class,
                tenantId,
                knowledgeBaseId,
                seq,
                cleanName,
                cleanColor(color),
                sortOrder == null ? 0 : sortOrder);
        return tagById(tenantId, knowledgeBaseId, id);
    }

    @Transactional
    public Map<String, Object> updateTag(
            long tenantId, UUID knowledgeBaseId, UUID tagId, String name, String color, Integer sortOrder) {
        Map<String, Object> current = tagById(tenantId, knowledgeBaseId, tagId);
        jdbc.update(
                """
                UPDATE knowledge_tags
                SET name = ?, color = ?, sort_order = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND knowledge_base_id = ?
                """,
                name == null || name.isBlank() ? current.get("name") : cleanName(name),
                color == null || color.isBlank() ? current.get("color") : cleanColor(color),
                sortOrder == null ? current.get("sort_order") : sortOrder,
                tagId,
                tenantId,
                knowledgeBaseId);
        return tagById(tenantId, knowledgeBaseId, tagId);
    }

    @Transactional
    public void deleteTag(long tenantId, UUID knowledgeBaseId, int seqId, boolean force) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        List<UUID> ids = jdbc.query(
                "SELECT id FROM knowledge_tags WHERE tenant_id = ? AND knowledge_base_id = ? AND seq_id = ?",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                tenantId,
                knowledgeBaseId,
                seqId);
        if (ids.isEmpty()) {
            throw ApiException.notFound("标签不存在");
        }
        UUID tagId = ids.get(0);
        Integer used = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_tag_links WHERE tag_id = ?", Integer.class, tagId);
        if (used != null && used > 0 && !force) {
            throw ApiException.conflict("标签仍被文档使用");
        }
        jdbc.update("DELETE FROM knowledge_tag_links WHERE tag_id = ?", tagId);
        jdbc.update("DELETE FROM knowledge_tags WHERE id = ?", tagId);
    }

    @Transactional
    public void replaceKnowledgeTags(long tenantId, Map<String, List<String>> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : updates.entrySet()) {
            UUID knowledgeId = UUID.fromString(entry.getKey());
            UUID knowledgeBaseId = jdbc.query(
                            """
                            SELECT knowledge_base_id FROM knowledges
                            WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                            """,
                            (rs, rowNum) -> rs.getObject("knowledge_base_id", UUID.class),
                            knowledgeId,
                            tenantId)
                    .stream()
                    .findFirst()
                    .orElseThrow(() -> ApiException.notFound("文档不存在"));
            jdbc.update("DELETE FROM knowledge_tag_links WHERE knowledge_id = ?", knowledgeId);
            List<String> tagIds = entry.getValue() == null ? List.of() : entry.getValue();
            for (String raw : tagIds) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                UUID tagId = UUID.fromString(raw.trim());
                Integer owned = jdbc.queryForObject(
                        """
                        SELECT count(*) FROM knowledge_tags
                        WHERE id = ? AND tenant_id = ? AND knowledge_base_id = ?
                        """,
                        Integer.class,
                        tagId,
                        tenantId,
                        knowledgeBaseId);
                if (owned == null || owned == 0) {
                    throw ApiException.badRequest("标签不属于当前知识库");
                }
                jdbc.update(
                        "INSERT INTO knowledge_tag_links (knowledge_id, tag_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                        knowledgeId,
                        tagId);
            }
        }
    }

    public Map<String, Object> folderTree(long tenantId, UUID knowledgeBaseId) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        List<PathCount> counts = jdbc.query(
                """
                SELECT folder_path, count(*) AS document_count
                FROM knowledges
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL
                GROUP BY folder_path
                """,
                (rs, rowNum) -> new PathCount(rs.getString("folder_path"), rs.getInt("document_count")),
                tenantId,
                knowledgeBaseId);
        int total = 0;
        int root = 0;
        Map<String, FolderNode> nodes = new LinkedHashMap<>();
        for (PathCount count : counts) {
            total += count.documentCount;
            String path = count.path == null ? "" : count.path;
            if (path.isBlank()) {
                root += count.documentCount;
                continue;
            }
            String[] segments = path.split("/");
            StringBuilder current = new StringBuilder();
            for (int i = 0; i < segments.length; i++) {
                if (i > 0) {
                    current.append('/');
                }
                current.append(segments[i]);
                String key = current.toString();
                FolderNode node = nodes.computeIfAbsent(key, FolderNode::new);
                node.totalCount += count.documentCount;
                if (i == segments.length - 1) {
                    node.documentCount += count.documentCount;
                }
            }
        }
        List<FolderNode> roots = new ArrayList<>();
        for (FolderNode node : nodes.values()) {
            int slash = node.path.lastIndexOf('/');
            if (slash < 0) {
                roots.add(node);
            } else {
                FolderNode parent = nodes.get(node.path.substring(0, slash));
                if (parent != null) {
                    parent.children.add(node);
                }
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("root_document_count", root);
        data.put("total_document_count", total);
        data.put("folders", roots);
        return data;
    }

    @Transactional
    public int moveToFolder(long tenantId, UUID knowledgeBaseId, List<UUID> knowledgeIds, String folderPath) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        if (knowledgeIds == null || knowledgeIds.isEmpty()) {
            throw ApiException.badRequest("请选择文档");
        }
        String path = normalizeFolder(folderPath);
        String placeholders = String.join(",", java.util.Collections.nCopies(knowledgeIds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(path);
        args.add(tenantId);
        args.add(knowledgeBaseId);
        args.addAll(knowledgeIds);
        return jdbc.update(
                "UPDATE knowledges SET folder_path = ?, updated_at = CURRENT_TIMESTAMP "
                        + "WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND id IN ("
                        + placeholders
                        + ")",
                args.toArray());
    }

    @Transactional
    public int renameFolder(long tenantId, UUID knowledgeBaseId, String from, String to) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        String source = normalizeFolder(from);
        String target = normalizeFolder(to);
        if (source.isBlank()) {
            throw ApiException.badRequest("不能重命名根目录");
        }
        if (source.equals(target) || target.startsWith(source + "/")) {
            throw ApiException.badRequest("目标文件夹无效");
        }
        int exact = jdbc.update(
                """
                UPDATE knowledges
                SET folder_path = ?, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND folder_path = ?
                """,
                target,
                tenantId,
                knowledgeBaseId,
                source);
        List<String> children = jdbc.query(
                """
                SELECT DISTINCT folder_path FROM knowledges
                WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND folder_path LIKE ?
                """,
                (rs, rowNum) -> rs.getString("folder_path"),
                tenantId,
                knowledgeBaseId,
                source + "/%");
        int nested = 0;
        for (String child : children) {
            String next = target + child.substring(source.length());
            nested += jdbc.update(
                    """
                    UPDATE knowledges
                    SET folder_path = ?, updated_at = CURRENT_TIMESTAMP
                    WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL AND folder_path = ?
                    """,
                    next,
                    tenantId,
                    knowledgeBaseId,
                    child);
        }
        return exact + nested;
    }

    public static String normalizeFolder(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String path = raw.trim().replace('\\', '/');
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.contains("//") || path.contains("..")) {
            throw ApiException.badRequest("文件夹路径无效");
        }
        if (path.length() > 255) {
            throw ApiException.badRequest("文件夹路径过长");
        }
        return path;
    }

    private Map<UUID, List<TagChip>> tagsByKnowledge(long tenantId, List<UUID> knowledgeIds) {
        String placeholders = String.join(",", java.util.Collections.nCopies(knowledgeIds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        args.addAll(knowledgeIds);
        Map<UUID, List<TagChip>> grouped = new LinkedHashMap<>();
        jdbc.query(
                """
                SELECT l.knowledge_id, t.id, t.seq_id, t.name, t.color
                FROM knowledge_tag_links l
                JOIN knowledge_tags t ON t.id = l.tag_id
                WHERE t.tenant_id = ? AND l.knowledge_id IN (
                """
                        + placeholders
                        + ") ORDER BY t.sort_order, t.seq_id",
                rs -> {
                    UUID knowledgeId = rs.getObject("knowledge_id", UUID.class);
                    grouped.computeIfAbsent(knowledgeId, ignored -> new ArrayList<>())
                            .add(new TagChip(
                                    rs.getObject("id", UUID.class),
                                    rs.getInt("seq_id"),
                                    rs.getString("name"),
                                    rs.getString("color")));
                },
                args.toArray());
        return grouped;
    }

    private Map<String, Object> tagById(long tenantId, UUID knowledgeBaseId, UUID tagId) {
        List<Map<String, Object>> rows = jdbc.query(
                """
                SELECT t.id, t.seq_id, t.name, t.color, t.sort_order,
                       (SELECT count(*) FROM knowledge_tag_links l WHERE l.tag_id = t.id) AS knowledge_count
                FROM knowledge_tags t
                WHERE t.id = ? AND t.tenant_id = ? AND t.knowledge_base_id = ?
                """,
                (rs, rowNum) -> tagRow(rs),
                tagId,
                tenantId,
                knowledgeBaseId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("标签不存在");
        }
        return rows.get(0);
    }

    private static Map<String, Object> tagRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getObject("id", UUID.class));
        row.put("seq_id", rs.getInt("seq_id"));
        row.put("name", rs.getString("name"));
        row.put("color", rs.getString("color"));
        row.put("sort_order", rs.getInt("sort_order"));
        row.put("knowledge_count", rs.getInt("knowledge_count"));
        return row;
    }

    private void requireKnowledgeBase(long tenantId, UUID knowledgeBaseId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_bases WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                Integer.class,
                knowledgeBaseId,
                tenantId);
        if (count == null || count == 0) {
            throw ApiException.notFound("知识库不存在");
        }
    }

    private static String cleanName(String name) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("标签名不能为空");
        }
        String clean = name.trim();
        if (clean.length() > 64) {
            throw ApiException.badRequest("标签名不能超过 64 个字符");
        }
        return clean;
    }

    private static String cleanColor(String color) {
        if (color == null || color.isBlank()) {
            return "#07c160";
        }
        String clean = color.trim();
        if (!clean.matches("#[0-9a-fA-F]{3,8}")) {
            throw ApiException.badRequest("标签颜色无效");
        }
        return clean;
    }

    private record PathCount(String path, int documentCount) {
    }

    public static final class FolderNode {
        private final String path;
        private final String name;
        private int documentCount;
        private int totalCount;
        private final List<FolderNode> children = new ArrayList<>();

        private FolderNode(String path) {
            this.path = path;
            int slash = path.lastIndexOf('/');
            this.name = slash < 0 ? path : path.substring(slash + 1);
        }

        public String getPath() {
            return path;
        }

        public String getName() {
            return name;
        }

        public int getDocumentCount() {
            return documentCount;
        }

        public int getTotalCount() {
            return totalCount;
        }

        public List<FolderNode> getChildren() {
            return children;
        }
    }
}
