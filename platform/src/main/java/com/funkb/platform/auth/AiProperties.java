package com.funkb.platform.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "funkb.ai")
public record AiProperties(String baseUrl) {
}
