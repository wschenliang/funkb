package com.funkb.platform.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.mcp.McpEndpointService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class McpProtocolController {

    private final McpEndpointService endpoints;
    private final ObjectMapper objectMapper;

    public McpProtocolController(McpEndpointService endpoints, ObjectMapper objectMapper) {
        this.endpoints = endpoints;
        this.objectMapper = objectMapper;
    }

    @PostMapping(value = "/mcp/{endpointId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> call(
            @PathVariable("endpointId") String endpointId,
            @org.springframework.web.bind.annotation.RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        try {
            JsonNode result = endpoints.handle(Ids.parse(endpointId), request.getHeader("Authorization"), body);
            if (endpoints.isNotification(body)) {
                return ResponseEntity.accepted().build();
            }
            return ResponseEntity.ok(result);
        } catch (ApiException ex) {
            return ResponseEntity.status(ex.status()).contentType(MediaType.APPLICATION_JSON).body(error(ex.getMessage()));
        }
    }

    @GetMapping("/mcp/{endpointId}")
    public ResponseEntity<JsonNode> probe() {
        return ResponseEntity.status(405).contentType(MediaType.APPLICATION_JSON).body(error("请使用 POST 调用 MCP"));
    }

    private ObjectNode error(String message) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.putNull("id");
        ObjectNode error = body.putObject("error");
        error.put("code", -32000);
        error.put("message", message);
        return body;
    }
}
