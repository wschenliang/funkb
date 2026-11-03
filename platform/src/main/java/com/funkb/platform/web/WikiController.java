package com.funkb.platform.web;

import com.funkb.platform.wiki.WikiPageService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/knowledgebase/{kbId}/wiki")
public class WikiController {

    private final WikiPageService wikiPages;

    public WikiController(WikiPageService wikiPages) {
        this.wikiPages = wikiPages;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats(@PathVariable("kbId") String kbId, HttpServletRequest request) {
        return ok(wikiPages.stats(AuthContext.tenantId(request), parse(kbId)));
    }

    @GetMapping("/pages")
    public Map<String, Object> pages(
            @PathVariable("kbId") String kbId,
            @RequestParam(value = "page_type", required = false) String pageType,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "page_size", defaultValue = "50") int pageSize,
            HttpServletRequest request) {
        return ok(wikiPages.list(AuthContext.tenantId(request), parse(kbId), pageType, page, pageSize));
    }

    @GetMapping("/pages/{slug}")
    public Map<String, Object> page(
            @PathVariable("kbId") String kbId, @PathVariable("slug") String slug, HttpServletRequest request) {
        return ok(wikiPages.get(AuthContext.tenantId(request), parse(kbId), slug));
    }

    @GetMapping("/index")
    public Map<String, Object> index(
            @PathVariable("kbId") String kbId,
            @RequestParam(value = "types", required = false) String types,
            HttpServletRequest request) {
        return ok(wikiPages.index(AuthContext.tenantId(request), parse(kbId), types));
    }

    @GetMapping("/graph")
    public Map<String, Object> graph(@PathVariable("kbId") String kbId, HttpServletRequest request) {
        return ok(wikiPages.graph(AuthContext.tenantId(request), parse(kbId)));
    }

    @GetMapping("/search")
    public Map<String, Object> search(
            @PathVariable("kbId") String kbId,
            @RequestParam("q") String query,
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            HttpServletRequest request) {
        return ok(wikiPages.search(AuthContext.tenantId(request), parse(kbId), query, limit));
    }

    @GetMapping("/folders")
    public Map<String, Object> folders(@RequestParam(value = "parent_id", required = false) String parentId) {
        return ok(wikiPages.folders(parentId));
    }

    @GetMapping("/issues")
    public Map<String, Object> issues() {
        return Map.of("success", true, "data", java.util.List.of());
    }

    @PostMapping("/generate")
    public Map<String, Object> generate(@PathVariable("kbId") String kbId, HttpServletRequest request) {
        return ok(wikiPages.start(AuthContext.tenantId(request), parse(kbId)));
    }

    private static UUID parse(String kbId) {
        return Ids.parse(kbId);
    }

    private static Map<String, Object> ok(Object data) {
        return Map.of("success", true, "data", data);
    }
}
