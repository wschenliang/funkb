package com.funkb.platform.knowledge;

import com.funkb.platform.storage.LocalFileStore;
import com.funkb.platform.task.DocumentTaskQueue;
import com.funkb.platform.web.ApiException;
import com.funkb.platform.web.PageQuery;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class KnowledgeService {

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            "pdf", "txt", "docx", "doc", "epub", "html", "htm", "md", "markdown",
            "csv", "xlsx", "xls", "json", "png", "jpg", "jpeg", "gif");

    private static final String KNOWLEDGE_COLUMNS = """
            id, tenant_id, knowledge_base_id, type, title, parse_status, enable_status,
            file_name, file_type, file_size, file_hash, file_path, error_message,
            created_at, updated_at, folder_path, description, summary_status
            """;

    private static final RowMapper<KnowledgeView> KNOWLEDGE_ROW = (rs, rowNum) -> new KnowledgeView(
            rs.getObject("id", UUID.class),
            rs.getLong("tenant_id"),
            rs.getObject("knowledge_base_id", UUID.class),
            rs.getString("type"),
            rs.getString("title"),
            rs.getString("parse_status"),
            rs.getString("enable_status"),
            rs.getString("file_name"),
            rs.getString("file_type"),
            rs.getObject("file_size", Long.class),
            rs.getString("file_hash"),
            rs.getString("file_path"),
            rs.getString("error_message"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class),
            rs.getString("folder_path") == null ? "" : rs.getString("folder_path"),
            "file",
            "web",
            List.of(),
            rs.getString("description") == null ? "" : rs.getString("description"),
            rs.getString("summary_status") == null ? "" : rs.getString("summary_status"));

    private final JdbcTemplate jdbc;
    private final LocalFileStore fileStore;
    private final TransactionTemplate transactions;
    private final DocumentTaskQueue taskQueue;
    private final KnowledgeCatalogService catalog;

    public KnowledgeService(
            JdbcTemplate jdbc,
            LocalFileStore fileStore,
            TransactionTemplate transactions,
            DocumentTaskQueue taskQueue,
            KnowledgeCatalogService catalog) {
        this.jdbc = jdbc;
        this.fileStore = fileStore;
        this.transactions = transactions;
        this.taskQueue = taskQueue;
        this.catalog = catalog;
    }

    public UploadResult createFromFile(long tenantId, UUID knowledgeBaseId, String originalName, byte[] content) {
        UploadResult result = transactions.execute(status -> persistFile(tenantId, knowledgeBaseId, originalName, content));
        if (result == null || result.duplicate()) {
            return result;
        }
        try {
            taskQueue.enqueue(result.knowledge());
        } catch (RuntimeException ex) {
            jdbc.update(
                    """
                    UPDATE knowledges
                    SET parse_status = 'failed', error_message = 'ENQUEUE_FAILED', updated_at = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """,
                    result.knowledge().id());
            throw ApiException.unavailable("任务入队失败");
        }
        return result;
    }

    public PageResult<KnowledgeView> list(
            long tenantId,
            UUID knowledgeBaseId,
            Integer page,
            Integer pageSize,
            String keyword,
            String parseStatus,
            String folderPath,
            boolean folderRecursive,
            String tagIds) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        PageQuery query = PageQuery.of(page, pageSize, 20, 500);
        StringBuilder where = new StringBuilder(
                " WHERE tenant_id = ? AND knowledge_base_id = ? AND deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        args.add(knowledgeBaseId);
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (title ILIKE ? OR file_name ILIKE ?)");
            String pattern = "%" + keyword.trim() + "%";
            args.add(pattern);
            args.add(pattern);
        }
        if (parseStatus != null && !parseStatus.isBlank()) {
            where.append(" AND parse_status = ?");
            args.add(parseStatus.trim());
        }
        if (folderPath != null) {
            String path = KnowledgeCatalogService.normalizeFolder(folderPath);
            if (path.isEmpty()) {
                where.append(" AND folder_path = ''");
            } else if (folderRecursive) {
                where.append(" AND (folder_path = ? OR folder_path LIKE ?)");
                args.add(path);
                args.add(path + "/%");
            } else {
                where.append(" AND folder_path = ?");
                args.add(path);
            }
        }
        List<UUID> tags = parseTagIds(tagIds);
        if (!tags.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(tags.size(), "?"));
            where.append(" AND id IN (SELECT knowledge_id FROM knowledge_tag_links WHERE tag_id IN (")
                    .append(placeholders)
                    .append("))");
            args.addAll(tags);
        }
        Integer total = jdbc.queryForObject(
                "SELECT count(*) FROM knowledges" + where,
                Integer.class,
                args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(query.pageSize());
        pageArgs.add(query.offset());
        List<KnowledgeView> rows = jdbc.query(
                "SELECT " + KNOWLEDGE_COLUMNS + " FROM knowledges" + where
                        + " ORDER BY created_at DESC LIMIT ? OFFSET ?",
                KNOWLEDGE_ROW,
                pageArgs.toArray());
        return new PageResult<>(catalog.withTags(tenantId, rows), total == null ? 0 : total, query.page(), query.pageSize());
    }

    public List<KnowledgeView> batch(long tenantId, List<UUID> ids, UUID knowledgeBaseId) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        StringBuilder sql = new StringBuilder("SELECT " + KNOWLEDGE_COLUMNS + " FROM knowledges WHERE tenant_id = ? AND deleted_at IS NULL AND id IN ("
                + placeholders + ")");
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        args.addAll(ids);
        if (knowledgeBaseId != null) {
            sql.append(" AND knowledge_base_id = ?");
            args.add(knowledgeBaseId);
        }
        return catalog.withTags(tenantId, jdbc.query(sql.toString(), KNOWLEDGE_ROW, args.toArray()));
    }

    public KnowledgeView getKnowledge(long tenantId, UUID knowledgeId) {
        return jdbc.query(
                        "SELECT " + KNOWLEDGE_COLUMNS + " FROM knowledges WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
                        KNOWLEDGE_ROW,
                        knowledgeId,
                        tenantId)
                .stream()
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("文档不存在"));
    }

    @Transactional
    public void delete(long tenantId, UUID knowledgeId) {
        KnowledgeView knowledge = getKnowledge(tenantId, knowledgeId);
        jdbc.update(
                """
                UPDATE knowledges
                SET deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                knowledgeId,
                tenantId);
        jdbc.update("DELETE FROM chunks WHERE knowledge_id = ? AND tenant_id = ?", knowledgeId, tenantId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                taskQueue.enqueueKnowledgeDelete(tenantId, List.of(knowledge.id()));
            }
        });
    }

    public KnowledgeView reparse(long tenantId, UUID knowledgeId) {
        KnowledgeView knowledge = getKnowledge(tenantId, knowledgeId);
        int updated = jdbc.update(
                """
                UPDATE knowledges
                SET parse_status = 'pending', error_message = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                  AND parse_status IN ('completed', 'failed', 'cancelled')
                """,
                knowledgeId,
                tenantId);
        if (updated == 0) {
            throw ApiException.conflict("文档正在处理，请稍后再试");
        }
        KnowledgeView pending = getKnowledge(tenantId, knowledgeId);
        taskQueue.enqueue(pending);
        return pending;
    }

    private static List<UUID> parseTagIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<UUID> ids = new ArrayList<>();
        for (String part : raw.split(",")) {
            if (part.isBlank()) {
                continue;
            }
            try {
                ids.add(UUID.fromString(part.trim()));
            } catch (IllegalArgumentException ex) {
                throw ApiException.badRequest("标签 ID 无效");
            }
        }
        return ids;
    }

    public PageResult<ChunkView> listChunks(long tenantId, UUID knowledgeId, Integer page, Integer pageSize) {
        getKnowledge(tenantId, knowledgeId);
        PageQuery query = PageQuery.of(page, pageSize, 25, 100);
        Integer total = jdbc.queryForObject(
                "SELECT count(*) FROM chunks WHERE knowledge_id = ? AND tenant_id = ? AND chunk_type <> 'parent'",
                Integer.class,
                knowledgeId,
                tenantId);
        List<ChunkView> rows = jdbc.query(
                """
                SELECT id, knowledge_id, knowledge_base_id, chunk_index, chunk_type, content, is_enabled,
                       content_revision, metadata::text AS metadata, created_at, updated_at
                FROM chunks
                WHERE knowledge_id = ? AND tenant_id = ? AND chunk_type <> 'parent'
                ORDER BY chunk_index ASC
                LIMIT ? OFFSET ?
                """,
                (rs, rowNum) -> new ChunkView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("knowledge_id", UUID.class),
                        rs.getObject("knowledge_base_id", UUID.class),
                        rs.getInt("chunk_index"),
                        rs.getString("chunk_type"),
                        rs.getString("content"),
                        rs.getBoolean("is_enabled"),
                        rs.getInt("content_revision"),
                        "indexed",
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class),
                        rs.getString("metadata") == null ? "{}" : rs.getString("metadata")),
                knowledgeId,
                tenantId,
                query.pageSize(),
                query.offset());
        return new PageResult<>(rows, total == null ? 0 : total, query.page(), query.pageSize());
    }

    public Map<String, Object> searchFiles(long tenantId, String keyword, Integer offset, Integer limit, boolean recent) {
        int size = limit == null || limit < 1 ? 20 : Math.min(limit, 50);
        int start = offset == null || offset < 0 ? 0 : offset;
        String pattern = keyword == null || keyword.isBlank() ? null : "%" + keyword.trim() + "%";
        String filter = pattern == null
                ? ""
                : " AND (k.title ILIKE ? OR k.file_name ILIKE ? OR COALESCE(k.description, '') ILIKE ?)";
        String countSql = """
                SELECT count(*)
                FROM knowledges k
                JOIN knowledge_bases kb ON kb.id = k.knowledge_base_id
                WHERE k.tenant_id = ? AND k.deleted_at IS NULL AND kb.deleted_at IS NULL
                """ + filter;
        Object[] countArgs = pattern == null
                ? new Object[] {tenantId}
                : new Object[] {tenantId, pattern, pattern, pattern};
        Integer total = jdbc.queryForObject(countSql, Integer.class, countArgs);
        String sql = """
                SELECT k.id, k.knowledge_base_id, k.title, k.file_name, k.file_type, kb.name AS knowledge_base_name
                FROM knowledges k
                JOIN knowledge_bases kb ON kb.id = k.knowledge_base_id
                WHERE k.tenant_id = ? AND k.deleted_at IS NULL AND kb.deleted_at IS NULL
                """ + filter + """
                 ORDER BY k.updated_at DESC
                 LIMIT ? OFFSET ?
                """;
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        if (pattern != null) {
            args.add(pattern);
            args.add(pattern);
            args.add(pattern);
        }
        args.add(size);
        args.add(start);
        List<Map<String, Object>> rows = jdbc.query(sql, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getObject("id", UUID.class));
            row.put("knowledge_base_id", rs.getObject("knowledge_base_id", UUID.class));
            row.put("title", rs.getString("title"));
            row.put("file_name", rs.getString("file_name"));
            row.put("file_type", rs.getString("file_type"));
            row.put("knowledge_base_name", rs.getString("knowledge_base_name"));
            return row;
        }, args.toArray());
        int count = total == null ? 0 : total;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", rows);
        body.put("total", count);
        body.put("has_more", start + rows.size() < count);
        if (recent) {
            body.put("recent", true);
        }
        return body;
    }

    private UploadResult persistFile(long tenantId, UUID knowledgeBaseId, String originalName, byte[] content) {
        requireKnowledgeBase(tenantId, knowledgeBaseId);
        if (content.length == 0) {
            throw ApiException.badRequest("文件不能为空");
        }
        String fileName = sanitizeFileName(originalName);
        String extension = extensionOf(fileName);
        if (!ALLOWED_EXTENSIONS.contains(extension)) {
            throw ApiException.badRequest("暂不支持该文件类型");
        }
        String hash = md5(content);
        Optional<KnowledgeView> existing = findDuplicate(tenantId, knowledgeBaseId, fileName, extension, content.length, hash);
        if (existing.isPresent()) {
            return new UploadResult(existing.get(), true);
        }

        UUID id = UUID.randomUUID();
        String storedPath = fileStore.save(tenantId, id, extension, content);
        try {
            jdbc.update(
                    """
                    INSERT INTO knowledges (
                        id, tenant_id, knowledge_base_id, type, title,
                        parse_status, enable_status, file_name, file_type, file_size,
                        file_path, file_hash, storage_size
                    ) VALUES (?, ?, ?, 'file', ?, 'pending', 'disabled', ?, ?, ?, ?, ?, ?)
                    """,
                    id,
                    tenantId,
                    knowledgeBaseId,
                    fileName,
                    fileName,
                    extension,
                    content.length,
                    storedPath,
                    hash,
                    content.length);
        } catch (RuntimeException ex) {
            fileStore.delete(storedPath);
            throw ex;
        }
        return new UploadResult(getKnowledge(tenantId, id), false);
    }

    private Optional<KnowledgeView> findDuplicate(
            long tenantId, UUID knowledgeBaseId, String fileName, String extension, long size, String hash) {
        return jdbc.query(
                        "SELECT " + KNOWLEDGE_COLUMNS + """
                         FROM knowledges
                        WHERE tenant_id = ?
                          AND knowledge_base_id = ?
                          AND deleted_at IS NULL
                          AND file_hash = ?
                          AND file_name = ?
                          AND file_size = ?
                          AND lower(file_type) = ?
                          AND parse_status NOT IN ('failed', 'deleting')
                        LIMIT 1
                        """,
                        KNOWLEDGE_ROW,
                        tenantId,
                        knowledgeBaseId,
                        hash,
                        fileName,
                        size,
                        extension)
                .stream()
                .findFirst();
    }

    private void requireKnowledgeBase(long tenantId, UUID knowledgeBaseId) {
        Integer count = jdbc.queryForObject(
                """
                SELECT count(*) FROM knowledge_bases
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                Integer.class,
                knowledgeBaseId,
                tenantId);
        if (count == null || count == 0) {
            throw ApiException.notFound("知识库不存在");
        }
    }

    static String sanitizeFileName(String originalName) {
        if (originalName == null || originalName.isBlank()) {
            throw ApiException.badRequest("文件名不能为空");
        }
        String name = originalName.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.trim();
        if (name.isBlank() || name.contains("..") || name.indexOf('\0') >= 0) {
            throw ApiException.badRequest("文件名无效");
        }
        if (name.length() > 255) {
            throw ApiException.badRequest("文件名不能超过 255 个字符");
        }
        return name;
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            throw ApiException.badRequest("文件缺少扩展名");
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String md5(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(content);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("MD5 not available", ex);
        }
    }

    public record KnowledgeView(
            UUID id,
            long tenantId,
            UUID knowledgeBaseId,
            String type,
            String title,
            String parseStatus,
            String enableStatus,
            String fileName,
            String fileType,
            Long fileSize,
            String fileHash,
            String filePath,
            String errorMessage,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            String folderPath,
            String source,
            String channel,
            List<TagChip> tags,
            String description,
            String summaryStatus) {

        public KnowledgeView withTags(List<TagChip> next) {
            return new KnowledgeView(
                    id,
                    tenantId,
                    knowledgeBaseId,
                    type,
                    title,
                    parseStatus,
                    enableStatus,
                    fileName,
                    fileType,
                    fileSize,
                    fileHash,
                    filePath,
                    errorMessage,
                    createdAt,
                    updatedAt,
                    folderPath,
                    source,
                    channel,
                    next == null ? List.of() : next,
                    description,
                    summaryStatus);
        }
    }

    public record TagChip(UUID id, int seqId, String name, String color) {
    }

    public record ChunkView(
            UUID id,
            UUID knowledgeId,
            UUID knowledgeBaseId,
            int chunkIndex,
            String chunkType,
            String content,
            boolean isEnabled,
            int contentRevision,
            String indexStatus,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            String metadata) {
    }

    public record PageResult<T>(List<T> data, int total, int page, int pageSize) {
    }

    public record UploadResult(KnowledgeView knowledge, boolean duplicate) {
    }
}
