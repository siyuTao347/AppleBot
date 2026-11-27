package com.example.AppleBot.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "apple.bot")
public class AppleBotProperties {
    private String appId;
    private String appSecret;
}
