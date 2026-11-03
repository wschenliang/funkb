package com.funkb.platform;

import com.funkb.platform.auth.AiProperties;
import com.funkb.platform.auth.AuthProperties;
import com.funkb.platform.storage.StorageProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties({StorageProperties.class, AuthProperties.class, AiProperties.class})
public class FunkbApplication {

    public static void main(String[] args) {
        SpringApplication.run(FunkbApplication.class, args);
    }
}
