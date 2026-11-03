package com.funkb.platform.web;

import com.funkb.platform.model.ModelService;
import com.funkb.platform.model.ModelService.ModelView;
import com.funkb.platform.model.ModelService.ModelWrite;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/models")
public class ModelController {

    private final ModelService modelService;

    public ModelController(ModelService modelService) {
        this.modelService = modelService;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        return Map.of("success", true, "data", modelService.list(AuthContext.tenantId(request)));
    }

    @GetMapping("/providers")
    public Map<String, Object> providers(@RequestParam(value = "model_type", required = false) String modelType) {
        return Map.of("success", true, "data", modelService.providers(modelType));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody ModelWrite request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("模型名称不能为空");
        }
        ModelView model = modelService.create(AuthContext.tenantId(http), request);
        return Map.of("success", true, "data", model);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") String id, HttpServletRequest request) {
        return Map.of("success", true, "data", modelService.get(AuthContext.tenantId(request), Ids.parse(id)));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(
            @PathVariable("id") String id, @RequestBody ModelWrite request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        UUID modelId = Ids.parse(id);
        return Map.of("success", true, "data", modelService.update(AuthContext.tenantId(http), modelId, request));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id, HttpServletRequest request) {
        modelService.delete(AuthContext.tenantId(request), Ids.parse(id));
        return Map.of("success", true);
    }
}
