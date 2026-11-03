package com.funkb.platform.web;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class StubController {

    @GetMapping("/me/invitations/pending-count")
    public Map<String, Object> pendingInvitations() {
        return Map.of("success", true, "data", Map.of("pending_count", 0));
    }

    @GetMapping("/image-pipelines")
    public Map<String, Object> imagePipelines() {
        return Map.of("success", true, "data", List.of());
    }

    @GetMapping("/user/favorites")
    public Map<String, Object> favorites() {
        return Map.of("success", true, "data", List.of());
    }

}
