package com.funkb.platform.web;

import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.knowledge.KnowledgeBaseService;
import com.funkb.platform.knowledge.KnowledgeBaseService.KnowledgeBaseView;
import com.funkb.platform.knowledge.KnowledgeBaseService.KnowledgeBaseWrite;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/knowledge-bases")
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;

    public KnowledgeBaseController(KnowledgeBaseService knowledgeBaseService) {
        this.knowledgeBaseService = knowledgeBaseService;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        return Map.of("success", true, "data", knowledgeBaseService.list(AuthContext.tenantId(request)));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody KnowledgeBaseWrite request, HttpServletRequest http) {
        CurrentUser current = AuthContext.require(http);
        KnowledgeBaseView created = knowledgeBaseService.create(AuthContext.tenantId(http), current.id(), request);
        return Map.of("success", true, "data", created);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", knowledgeBaseService.get(AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody KnowledgeBaseWrite request, HttpServletRequest http) {
        return Map.of(
                "success",
                true,
                "data",
                knowledgeBaseService.update(AuthContext.tenantId(http), Ids.parse(id), request));
    }

    @PutMapping("/{id}/pin")
    public Map<String, Object> pin(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", knowledgeBaseService.togglePin(AuthContext.tenantId(request), Ids.parse(id)));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        knowledgeBaseService.delete(AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }
}
