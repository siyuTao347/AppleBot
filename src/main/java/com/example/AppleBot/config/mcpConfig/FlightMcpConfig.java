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
public class FlightMcpConfig {

    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    static final Duration INIT_TIMEOUT = Duration.ofSeconds(30);

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "mcp.flight-mcp", name = "enabled", havingValue = "true")
    public McpClientWrapper flightMcpClient(@Value("${mcp.flight-mcp.url}") String url) {
        return McpConfigSupport.streamableClient("flight-mcp", url, REQUEST_TIMEOUT, INIT_TIMEOUT);
    }

    @Bean
    @ConditionalOnProperty(prefix = "mcp.flight-mcp", name = "enabled", havingValue = "true")
    public ApplicationRunner flightFliMcpWarmup(
            @Qualifier("flightMcpClient") McpClientWrapper mcpClientWrapper) {
        return McpConfigSupport.warmupRunner(mcpClientWrapper, "fli 机票");
    }

    @Bean
    @ConditionalOnProperty(prefix = "mcp.flight-mcp", name = "enabled", havingValue = "true")
    public SubagentToolkitPlugin bookingFlightMcpPlugin(
            @Qualifier("flightMcpClient") McpClientWrapper mcpClientWrapper) {
        return McpConfigSupport.bookingPlugin(mcpClientWrapper, "fli 机票", INIT_TIMEOUT);
    }
}
