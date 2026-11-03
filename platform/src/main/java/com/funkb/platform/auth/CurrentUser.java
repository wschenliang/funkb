package com.funkb.platform.auth;

import java.util.UUID;

public record CurrentUser(UUID id, String username, String email, Long homeTenantId, long tenantId) {

    public static final String ATTRIBUTE = "funkb.currentUser";
}
