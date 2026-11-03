package com.funkb.platform.web;

import java.util.UUID;

public final class Ids {

    private Ids() {
    }

    public static UUID parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("ID 格式无效");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("ID 格式无效");
        }
    }
}
