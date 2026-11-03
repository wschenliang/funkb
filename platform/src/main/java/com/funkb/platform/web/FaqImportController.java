package com.funkb.platform.web;

import com.funkb.platform.knowledge.FaqService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/faq/import")
public class FaqImportController {

    private final FaqService faqs;

    public FaqImportController(FaqService faqs) {
        this.faqs = faqs;
    }

    @GetMapping("/progress/{taskId}")
    public Map<String, Object> progress(@PathVariable("taskId") String taskId, HttpServletRequest request) {
        return Map.of("success", true, "data", faqs.importProgress(AuthContext.tenantId(request), taskId));
    }
}
