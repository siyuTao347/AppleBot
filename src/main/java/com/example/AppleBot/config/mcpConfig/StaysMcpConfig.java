package com.example.AppleBot.config.mcpConfig;

import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class StaysMcpConfig {

    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(45);
    static final Duration INIT_TIMEOUT = Duration.ofSeconds(30);

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "mcp.stays-mcp", name = "enabled", havingValue = "true")
    public McpClientWrapper staysMcpClient(@Value("${mcp.stays-mcp.url}") String url) {
        return McpConfigSupport.streamableClient("stays-mcp", url, REQUEST_TIMEOUT, INIT_TIMEOUT);
    }

    @Bean
    @ConditionalOnProperty(prefix = "mcp.stays-mcp", name = "enabled", havingValue = "true")
    public ApplicationRunner staysMcpWarmup(
            @Qualifier("staysMcpClient") McpClientWrapper mcpClientWrapper) {
        return McpConfigSupport.warmupRunner(mcpClientWrapper, "stays 酒店");
    }

    @Bean
    @ConditionalOnProperty(prefix = "mcp.stays-mcp", name = "enabled", havingValue = "true")
    public SubagentToolkitPlugin bookingStaysMcpPlugin(
            @Qualifier("staysMcpClient") McpClientWrapper mcpClientWrapper) {
        return McpConfigSupport.bookingPlugin(mcpClientWrapper, "stays 酒店", INIT_TIMEOUT);
    }
}
