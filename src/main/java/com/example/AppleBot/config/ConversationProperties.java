package com.example.AppleBot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "apple.conversation")
public class ConversationProperties {
    private int historyTurnLimit = 50;
    private int sessionListLimit = 10;
}
