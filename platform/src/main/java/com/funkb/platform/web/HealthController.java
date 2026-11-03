package com.funkb.platform.web;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final JdbcTemplate jdbcTemplate;

    public HealthController(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        Map<String, String> body = new LinkedHashMap<>();
        try {
            jdbcTemplate.queryForObject("select 1", Integer.class);
            body.put("status", "up");
            body.put("postgres", "up");
            return ResponseEntity.ok(body);
        } catch (RuntimeException ex) {
            log.warn("postgres health check failed", ex);
            body.put("status", "down");
            body.put("postgres", "down");
            return ResponseEntity.status(503).body(body);
        }
    }
}
