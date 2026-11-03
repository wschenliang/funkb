package com.funkb.platform.storage;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "funkb.storage")
public record StorageProperties(Path localDir) {
}
