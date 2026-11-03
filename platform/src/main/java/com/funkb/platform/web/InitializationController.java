package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.funkb.platform.knowledge.KnowledgeBaseService;
import com.funkb.platform.knowledge.KnowledgeBaseService.KnowledgeBaseView;
import com.funkb.platform.model.ModelService;
import com.funkb.platform.model.ModelService.ModelView;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/initialization")
public class InitializationController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final ModelService modelService;

    public InitializationController(KnowledgeBaseService knowledgeBaseService, ModelService modelService) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.modelService = modelService;
    }

    @GetMapping("/config/{kbId}")
    public Map<String, Object> getConfig(@PathVariable("kbId") String kbId, HttpServletRequest request) {
        long tenantId = AuthContext.tenantId(request);
        KnowledgeBaseView kb = knowledgeBaseService.get(tenantId, Ids.parse(kbId));
        return Map.of("success", true, "data", toConfig(tenantId, kb));
    }

    @PutMapping("/config/{kbId}")
    public Map<String, Object> updateConfig(
            @PathVariable("kbId") String kbId, @RequestBody JsonNode body, HttpServletRequest request) {
        KnowledgeBaseView kb = knowledgeBaseService.applyInitialization(AuthContext.tenantId(request), Ids.parse(kbId), body);
        return Map.of("success", true, "data", kb);
    }

    private Map<String, Object> toConfig(long tenantId, KnowledgeBaseView kb) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("hasFiles", kb.knowledgeCount() > 0);
        putModel(config, "llm", find(tenantId, kb.summaryModelId()));
        putModel(config, "embedding", find(tenantId, kb.embeddingModelId()));
        config.put("rerank", Map.of("enabled", false, "modelName", "", "baseUrl", ""));
        config.put("multimodal", Map.of("enabled", false));
        config.put("nodeExtract", Map.of("enabled", false, "text", "", "tags", List.of(), "nodes", List.of(), "relations", List.of()));
        JsonNode chunking = kb.chunkingConfig();
        Map<String, Object> splitting = new LinkedHashMap<>();
        splitting.put("chunkSize", chunking.path("chunk_size").asInt(512));
        splitting.put("chunkOverlap", chunking.path("chunk_overlap").asInt(50));
        splitting.put("separators", chunking.has("separators") ? chunking.get("separators") : List.of("\n\n", "\n"));
        if (chunking.hasNonNull("strategy")) {
            splitting.put("strategy", chunking.get("strategy").asText(""));
        }
        config.put("documentSplitting", splitting);
        return config;
    }

    private void putModel(Map<String, Object> config, String key, ModelView model) {
        if (model == null) {
            return;
        }
        JsonNode parameters = model.parameters();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("source", model.source());
        value.put("modelName", model.name());
        value.put("baseUrl", parameters.path("base_url").asText(""));
        value.put("credentials", Map.of("apiKey", !parameters.path("api_key").asText("").isBlank()));
        if ("embedding".equals(key)) {
            value.put("dimension", parameters.path("embedding_parameters").path("dimension").asInt(0));
        }
        config.put(key, value);
    }

    private ModelView find(long tenantId, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return null;
        }
        try {
            return modelService.get(tenantId, UUID.fromString(modelId));
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
