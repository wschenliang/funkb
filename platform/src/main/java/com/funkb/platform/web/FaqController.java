package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.knowledge.FaqService;
import com.funkb.platform.knowledge.FaqService.DeleteRequest;
import com.funkb.platform.knowledge.FaqService.EntryWrite;
import com.funkb.platform.knowledge.FaqService.SearchRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/knowledge-bases/{kbId}/faq")
public class FaqController {

    private final FaqService faqs;

    public FaqController(FaqService faqs) {
        this.faqs = faqs;
    }

    @GetMapping("/entries")
    public Map<String, Object> list(
            @PathVariable("kbId") String kbId,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "page_size", required = false) Integer pageSize,
            @RequestParam(value = "keyword", required = false) String keyword,
            HttpServletRequest request) {
        return ok(faqs.list(AuthContext.tenantId(request), parse(kbId), page, pageSize, keyword));
    }

    @PostMapping("/entry")
    public Map<String, Object> create(
            @PathVariable("kbId") String kbId,
            @RequestBody EntryWrite body,
            HttpServletRequest request) {
        return ok(faqs.create(AuthContext.tenantId(request), parse(kbId), body));
    }

    @PutMapping("/entries/{entryId}")
    public Map<String, Object> update(
            @PathVariable("kbId") String kbId,
            @PathVariable("entryId") long entryId,
            @RequestBody EntryWrite body,
            HttpServletRequest request) {
        return ok(faqs.update(AuthContext.tenantId(request), parse(kbId), entryId, body));
    }

    @DeleteMapping("/entries")
    public Map<String, Object> delete(
            @PathVariable("kbId") String kbId,
            @RequestBody DeleteRequest body,
            HttpServletRequest request) {
        faqs.delete(AuthContext.tenantId(request), parse(kbId), body == null ? null : body.ids());
        return Map.of("success", true);
    }

    @PostMapping("/entries")
    public Map<String, Object> importEntries(
            @PathVariable("kbId") String kbId,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        return ok(faqs.importEntries(AuthContext.tenantId(request), parse(kbId), body));
    }

    @PutMapping("/import/last-result/display")
    public Map<String, Object> importDisplay(
            @PathVariable("kbId") String kbId,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        faqs.updateImportDisplay(
                AuthContext.tenantId(request),
                parse(kbId),
                body == null ? "" : body.path("display_status").asText(""));
        return Map.of("success", true);
    }

    @PostMapping("/search")
    public Map<String, Object> search(
            @PathVariable("kbId") String kbId,
            @RequestBody SearchRequest body,
            HttpServletRequest request) {
        return ok(faqs.search(
                AuthContext.tenantId(request),
                parse(kbId),
                body == null ? null : body.queryText(),
                body == null ? null : body.vectorThreshold(),
                body == null ? null : body.matchCount()));
    }

    private static Map<String, Object> ok(Object data) {
        return Map.of("success", true, "data", data);
    }

    private static UUID parse(String kbId) {
        try {
            return UUID.fromString(kbId);
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("知识库不存在");
        }
    }
}
