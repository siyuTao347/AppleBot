package com.example.AppleBot.config;

import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "apple.pgvector")
public class ApplePgVectorProperties {
    private  String jdbcUrl;
    private  String username;
    private  String password;
    private  String tableName;
    private  Integer dimensions;
    private  String embeddingModel;
    private  Double similarityThreshold;
}
