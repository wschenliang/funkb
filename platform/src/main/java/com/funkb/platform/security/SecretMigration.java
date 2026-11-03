package com.funkb.platform.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class SecretMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SecretMigration.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final SecretCipher cipher;

    public SecretMigration(JdbcTemplate jdbc, ObjectMapper objectMapper, SecretCipher cipher) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.cipher = cipher;
    }

    @Override
    public void run(ApplicationArguments args) {
        int models = encryptModelKeys();
        int sources = encryptFeedHeaders();
        if (models > 0 || sources > 0) {
            log.info("encrypted stored secrets: models={}, data_sources={}", models, sources);
        }
    }

    private int encryptModelKeys() {
        List<Row> rows = jdbc.query(
                "SELECT id, parameters::text AS body FROM models WHERE deleted_at IS NULL",
                (rs, row) -> new Row(rs.getObject("id", UUID.class), rs.getString("body")));
        int changed = 0;
        for (Row row : rows) {
            ObjectNode parameters = object(row.body());
            JsonNode key = parameters.get("api_key");
            if (key == null || !key.isTextual() || key.asText().isBlank() || key.asText().startsWith(SecretCipher.PREFIX)) {
                continue;
            }
            parameters.put("api_key", cipher.encrypt(key.asText()));
            jdbc.update("UPDATE models SET parameters = ?::jsonb, updated_at = CURRENT_TIMESTAMP WHERE id = ?", parameters.toString(), row.id());
            changed++;
        }
        return changed;
    }

    private int encryptFeedHeaders() {
        List<Row> rows = jdbc.query(
                "SELECT id, config::text AS body FROM data_sources WHERE deleted_at IS NULL",
                (rs, row) -> new Row(rs.getObject("id", UUID.class), rs.getString("body")));
        int changed = 0;
        for (Row row : rows) {
            ObjectNode config = object(row.body());
            ObjectNode credentials = config.withObject("credentials");
            String headers = credentials.path("auth_headers").asText("");
            if (headers.isBlank() || headers.startsWith(SecretCipher.PREFIX)) {
                continue;
            }
            credentials.put("auth_headers", cipher.encrypt(headers));
            jdbc.update("UPDATE data_sources SET config = ?::jsonb, updated_at = CURRENT_TIMESTAMP WHERE id = ?", config.toString(), row.id());
            changed++;
        }
        return changed;
    }

    private ObjectNode object(String raw) {
        try {
            JsonNode node = objectMapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
            if (node instanceof ObjectNode object) {
                return object;
            }
        } catch (Exception ignored) {
            // 坏数据保持原样，不在启动时改写。
        }
        return objectMapper.createObjectNode();
    }

    private record Row(UUID id, String body) {
    }
}
