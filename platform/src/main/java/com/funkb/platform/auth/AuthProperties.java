package com.funkb.platform.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "funkb.auth")
public record AuthProperties(String jwtSecret, int accessTokenHours, int refreshTokenDays) {
}
