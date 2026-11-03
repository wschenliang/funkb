package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.knowledge.ChunkService;
import com.funkb.platform.knowledge.GalleryService;
import com.funkb.platform.knowledge.KnowledgeCatalogService;
import com.funkb.platform.knowledge.KnowledgeEnrichService;
import com.funkb.platform.knowledge.KnowledgeService;
import com.funkb.platform.storage.LocalFileStore;
import com.funkb.platform.knowledge.KnowledgeService.KnowledgeView;
import com.funkb.platform.knowledge.KnowledgeService.PageResult;
import com.funkb.platform.knowledge.KnowledgeService.UploadResult;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1")
public class KnowledgeController {

    private final KnowledgeService knowledgeService;
    private final ChunkService chunkService;
    private final KnowledgeCatalogService catalog;
    private final KnowledgeEnrichService enrich;
    private final GalleryService gallery;
    private final LocalFileStore fileStore;
    private final long maxBytes;

    public KnowledgeController(
            KnowledgeService knowledgeService,
            ChunkService chunkService,
            KnowledgeCatalogService catalog,
            KnowledgeEnrichService enrich,
            GalleryService gallery,
            LocalFileStore fileStore,
            @Value("${funkb.upload.max-size-mb:50}") int maxSizeMb) {
        this.knowledgeService = knowledgeService;
        this.chunkService = chunkService;
        this.catalog = catalog;
        this.enrich = enrich;
        this.gallery = gallery;
        this.fileStore = fileStore;
        this.maxBytes = maxSizeMb * 1024L * 1024L;
    }

    @GetMapping("/knowledge-bases/{id}/knowledge")
    public Map<String, Object> list(
            @PathVariable("id") String knowledgeBaseId,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "page_size", required = false) Integer pageSize,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "parse_status", required = false) String parseStatus,
            @RequestParam(value = "folder_path", required = false) String folderPath,
            @RequestParam(value = "folder_recursive", required = false) Boolean folderRecursive,
            @RequestParam(value = "tag_ids", required = false) String tagIds,
            HttpServletRequest request) {
        PageResult<KnowledgeView> result = knowledgeService.list(
                AuthContext.tenantId(request),
                Ids.parse(knowledgeBaseId),
                page,
                pageSize,
                keyword,
                parseStatus,
                folderPath,
                Boolean.TRUE.equals(folderRecursive),
                tagIds);
        return page(result.data(), result.total(), result.page(), result.pageSize());
    }

    @GetMapping("/knowledge-bases/{id}/knowledge/folders")
    public Map<String, Object> folders(@PathVariable("id") String knowledgeBaseId, HttpServletRequest request) {
        return Map.of(
                "success",
                true,
                "data",
                catalog.folderTree(AuthContext.tenantId(request), Ids.parse(knowledgeBaseId)));
    }

    @PutMapping("/knowledge-bases/{id}/knowledge/folders")
    public Map<String, Object> renameFolder(
            @PathVariable("id") String knowledgeBaseId, @RequestBody FolderRename request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("缺少文件夹路径");
        }
        catalog.renameFolder(AuthContext.tenantId(http), Ids.parse(knowledgeBaseId), request.from(), request.to());
        return Map.of("success", true);
    }

    @PostMapping("/knowledge/folder")
    public Map<String, Object> moveFolder(@RequestBody FolderMove request, HttpServletRequest http) {
        if (request == null || request.kbId() == null) {
            throw ApiException.badRequest("缺少知识库");
        }
        catalog.moveToFolder(
                AuthContext.tenantId(http),
                Ids.parse(request.kbId()),
                parseIds(request.knowledgeIds()),
                request.folderPath());
        return Map.of("success", true);
    }

    @GetMapping("/knowledge-bases/{id}/tags")
    public Map<String, Object> tags(
            @PathVariable("id") String knowledgeBaseId,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "page_size", required = false) Integer pageSize,
            @RequestParam(value = "keyword", required = false) String keyword,
            HttpServletRequest request) {
        return Map.of(
                "success",
                true,
                "data",
                catalog.listTags(AuthContext.tenantId(request), Ids.parse(knowledgeBaseId), page, pageSize, keyword));
    }

    @PostMapping("/knowledge-bases/{id}/tags")
    public Map<String, Object> createTag(
            @PathVariable("id") String knowledgeBaseId, @RequestBody TagWrite request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("标签名不能为空");
        }
        return Map.of(
                "success",
                true,
                "data",
                catalog.createTag(
                        AuthContext.tenantId(http),
                        Ids.parse(knowledgeBaseId),
                        request.name(),
                        request.color(),
                        request.sortOrder()));
    }

    @PutMapping("/knowledge-bases/{id}/tags/{tagId}")
    public Map<String, Object> updateTag(
            @PathVariable("id") String knowledgeBaseId,
            @PathVariable("tagId") String tagId,
            @RequestBody TagWrite request,
            HttpServletRequest http) {
        return Map.of(
                "success",
                true,
                "data",
                catalog.updateTag(
                        AuthContext.tenantId(http),
                        Ids.parse(knowledgeBaseId),
                        Ids.parse(tagId),
                        request == null ? null : request.name(),
                        request == null ? null : request.color(),
                        request == null ? null : request.sortOrder()));
    }

    @DeleteMapping("/knowledge-bases/{id}/tags/{seqId}")
    public Map<String, Object> deleteTag(
            @PathVariable("id") String knowledgeBaseId,
            @PathVariable("seqId") int seqId,
            @RequestParam(value = "force", required = false) Boolean force,
            HttpServletRequest request) {
        catalog.deleteTag(AuthContext.tenantId(request), Ids.parse(knowledgeBaseId), seqId, Boolean.TRUE.equals(force));
        return Map.of("success", true);
    }

    @PutMapping("/knowledge/tags")
    public Map<String, Object> replaceTags(@RequestBody TagBatch request, HttpServletRequest http) {
        catalog.replaceKnowledgeTags(AuthContext.tenantId(http), request == null ? Map.of() : request.updates());
        return Map.of("success", true);
    }

    @PostMapping("/knowledge-bases/{id}/knowledge/file")
    public ResponseEntity<Map<String, Object>> upload(
            @PathVariable("id") String knowledgeBaseId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "fileName", required = false) String fileName,
            HttpServletRequest request) throws IOException {
        long tenantId = AuthContext.tenantId(request);
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请上传文件");
        }
        if (file.getSize() > maxBytes) {
            throw ApiException.badRequest("文件大小不能超过50MB");
        }
        String displayName = fileName == null || fileName.isBlank() ? file.getOriginalFilename() : fileName;
        UploadResult result = knowledgeService.createFromFile(
                tenantId, Ids.parse(knowledgeBaseId), displayName, file.getBytes());
        if (result.duplicate()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("error", Map.of("code", 1009, "message", "文件已存在"));
            body.put("data", result.knowledge());
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("success", true, "data", result.knowledge()));
    }

    @GetMapping("/knowledge/batch")
    public Map<String, Object> batch(
            @RequestParam(value = "ids", required = false) List<String> ids,
            @RequestParam(value = "kb_id", required = false) String knowledgeBaseId,
            HttpServletRequest request) {
        UUID kbId = knowledgeBaseId == null || knowledgeBaseId.isBlank() ? null : Ids.parse(knowledgeBaseId);
        return Map.of("success", true, "data", knowledgeService.batch(AuthContext.tenantId(request), parseIds(ids), kbId));
    }

    @GetMapping("/knowledge/search")
    public Map<String, Object> searchFiles(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "offset", required = false) Integer offset,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "recent", required = false) Boolean recent,
            HttpServletRequest request) {
        return knowledgeService.searchFiles(AuthContext.tenantId(request), keyword, offset, limit, Boolean.TRUE.equals(recent));
    }

    @PutMapping("/chunks/{knowledgeId}/{chunkId}")
    public Map<String, Object> updateChunk(
            @PathVariable("knowledgeId") String knowledgeId,
            @PathVariable("chunkId") String chunkId,
            @RequestBody ChunkUpdate request,
            HttpServletRequest http) {
        var chunk = chunkService.update(
                AuthContext.tenantId(http),
                Ids.parse(knowledgeId),
                Ids.parse(chunkId),
                request == null ? null : request.content(),
                request == null ? null : request.isEnabled(),
                request == null ? null : request.expectedRevision());
        return Map.of("success", true, "data", chunk);
    }

    @GetMapping("/chunks/{knowledgeId}/{chunkId}/revisions")
    public Map<String, Object> chunkRevisions(
            @PathVariable("knowledgeId") String knowledgeId,
            @PathVariable("chunkId") String chunkId,
            HttpServletRequest request) {
        return Map.of(
                "success",
                true,
                "data",
                chunkService.revisions(AuthContext.tenantId(request), Ids.parse(knowledgeId), Ids.parse(chunkId)));
    }

    @PostMapping("/chunks/{knowledgeId}/{chunkId}/revert")
    public Map<String, Object> revertChunk(
            @PathVariable("knowledgeId") String knowledgeId,
            @PathVariable("chunkId") String chunkId,
            @RequestBody ChunkRevert request,
            HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("缺少版本号");
        }
        var chunk = chunkService.revert(
                AuthContext.tenantId(http),
                Ids.parse(knowledgeId),
                Ids.parse(chunkId),
                request.revision(),
                request.expectedRevision());
        return Map.of("success", true, "data", chunk);
    }

    @GetMapping("/knowledge/{id}/preview")
    public ResponseEntity<byte[]> preview(@PathVariable("id") String knowledgeId, HttpServletRequest request) {
        KnowledgeView knowledge = knowledgeService.getKnowledge(AuthContext.tenantId(request), Ids.parse(knowledgeId));
        if (knowledge.filePath() == null || knowledge.filePath().isBlank()) {
            throw ApiException.notFound("文件不存在");
        }
        byte[] bytes;
        try {
            bytes = fileStore.read(knowledge.filePath());
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound("文件不存在");
        }
        String name = knowledge.fileName() == null || knowledge.fileName().isBlank() ? "file" : knowledge.fileName();
        return ResponseEntity.ok()
                .contentType(mediaType(knowledge.fileType()))
                .header(
                        "Content-Disposition",
                        ContentDisposition.inline()
                                .filename(name, StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .body(bytes);
    }

    @GetMapping("/knowledge-bases/{id}/gallery-config")
    public Map<String, Object> galleryConfig(@PathVariable("id") String knowledgeBaseId, HttpServletRequest request) {
        return Map.of("success", true, "data", gallery.config(AuthContext.tenantId(request), Ids.parse(knowledgeBaseId)));
    }

    @GetMapping("/knowledge-bases/{id}/images")
    public Map<String, Object> galleryImages(
            @PathVariable("id") String knowledgeBaseId,
            @RequestParam Map<String, String> query,
            HttpServletRequest request) {
        return gallery.list(AuthContext.tenantId(request), Ids.parse(knowledgeBaseId), null, query);
    }

    @PostMapping("/knowledge-bases/{id}/images")
    public Map<String, Object> galleryImagesQuery(
            @PathVariable("id") String knowledgeBaseId,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        return gallery.list(AuthContext.tenantId(request), Ids.parse(knowledgeBaseId), body, Map.of());
    }

    @GetMapping("/knowledge-bases/{id}/files")
    public ResponseEntity<byte[]> galleryFile(
            @PathVariable("id") String knowledgeBaseId,
            @RequestParam("file_path") String filePath,
            HttpServletRequest request) {
        GalleryService.StoredFile file = gallery.read(AuthContext.tenantId(request), Ids.parse(knowledgeBaseId), filePath);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(file.mediaType())).body(file.bytes());
    }

    @GetMapping("/knowledge/{id}/spans")
    public Map<String, Object> spans(@PathVariable("id") String knowledgeId, HttpServletRequest request) {
        knowledgeService.getKnowledge(AuthContext.tenantId(request), Ids.parse(knowledgeId));
        return Map.of("success", true, "data", Map.of());
    }

    @GetMapping("/knowledge/{id}")
    public Map<String, Object> get(@PathVariable("id") String knowledgeId, HttpServletRequest request) {
        return Map.of(
                "success",
                true,
                "data",
                knowledgeService.getKnowledge(AuthContext.tenantId(request), Ids.parse(knowledgeId)));
    }

    @PutMapping("/knowledge/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String knowledgeId, @RequestBody JsonNode body, HttpServletRequest request) {
        String description = body == null || !body.has("description") ? null : body.path("description").asText("");
        if (description == null) {
            return Map.of(
                    "success",
                    true,
                    "data",
                    knowledgeService.getKnowledge(AuthContext.tenantId(request), Ids.parse(knowledgeId)));
        }
        return Map.of(
                "success",
                true,
                "data",
                enrich.updateSummary(AuthContext.tenantId(request), Ids.parse(knowledgeId), description));
    }

    @PostMapping("/knowledge/{id}/regenerate-summary")
    public Map<String, Object> regenerateSummary(@PathVariable("id") String knowledgeId, HttpServletRequest request) {
        return Map.of(
                "success",
                true,
                "data",
                enrich.regenerateSummary(AuthContext.tenantId(request), Ids.parse(knowledgeId)));
    }

    @PostMapping("/chunks/by-id/{chunkId}/questions/regenerate")
    public Map<String, Object> regenerateQuestions(@PathVariable("chunkId") String chunkId, HttpServletRequest request) {
        return Map.of("success", true, "data", enrich.regenerateQuestions(AuthContext.tenantId(request), Ids.parse(chunkId)));
    }

    @PostMapping("/knowledge/{id}/reparse")
    public Map<String, Object> reparse(@PathVariable("id") String knowledgeId, HttpServletRequest request) {
        return Map.of(
                "success",
                true,
                "data",
                knowledgeService.reparse(AuthContext.tenantId(request), Ids.parse(knowledgeId)));
    }

    @DeleteMapping("/knowledge/{id}")
    public Map<String, Object> delete(@PathVariable("id") String knowledgeId, HttpServletRequest request) {
        knowledgeService.delete(AuthContext.tenantId(request), Ids.parse(knowledgeId));
        return Map.of("success", true);
    }

    @GetMapping("/chunks/{knowledgeId}")
    public Map<String, Object> chunks(
            @PathVariable("knowledgeId") String knowledgeId,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "page_size", required = false) Integer pageSize,
            HttpServletRequest request) {
        var result = knowledgeService.listChunks(AuthContext.tenantId(request), Ids.parse(knowledgeId), page, pageSize);
        return page(result.data(), result.total(), result.page(), result.pageSize());
    }

    public record TagWrite(String name, String color, Integer sortOrder) {
    }

    public record TagBatch(Map<String, List<String>> updates) {
    }

    public record FolderMove(String kbId, List<String> knowledgeIds, String folderPath) {
    }

    public record FolderRename(String from, String to) {
    }

    public record ChunkUpdate(String content, Boolean isEnabled, Integer expectedRevision) {
    }

    public record ChunkRevert(int revision, Integer expectedRevision) {
    }

    private static Map<String, Object> page(Object data, int total, int page, int pageSize) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("total", total);
        body.put("page", page);
        body.put("page_size", pageSize);
        return body;
    }

    private static MediaType mediaType(String fileType) {
        if (fileType == null) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        return switch (fileType.toLowerCase()) {
            case "md", "markdown" -> MediaType.parseMediaType("text/markdown;charset=UTF-8");
            case "txt", "csv" -> MediaType.parseMediaType("text/plain;charset=UTF-8");
            case "html", "htm" -> MediaType.parseMediaType("text/html;charset=UTF-8");
            case "json" -> MediaType.APPLICATION_JSON;
            case "pdf" -> MediaType.APPLICATION_PDF;
            case "png" -> MediaType.IMAGE_PNG;
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            case "gif" -> MediaType.IMAGE_GIF;
            case "webp" -> MediaType.parseMediaType("image/webp");
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
    }

    private static List<UUID> parseIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = new ArrayList<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            for (String part : item.split(",")) {
                if (!part.isBlank()) {
                    ids.add(Ids.parse(part));
                }
            }
        }
        return ids;
    }
}
