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
public class TrainMcpConfig {

    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    static final Duration INIT_TIMEOUT = Duration.ofSeconds(30);

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "mcp.train-12306", name = "enabled", havingValue = "true")
    public McpClientWrapper train12306McpClient(@Value("${mcp.train-12306.url}") String url) {
        return McpConfigSupport.streamableClient("train-12306", url, REQUEST_TIMEOUT, INIT_TIMEOUT);
    }

    @Bean
    @ConditionalOnProperty(prefix = "mcp.train-12306", name = "enabled", havingValue = "true")
    public ApplicationRunner train12306McpWarmup(
            @Qualifier("train12306McpClient") McpClientWrapper mcpClientWrapper) {
        // 异步预热远端 12306 MCP，避免首轮对话扛住冷启动建连耗时。
        return McpConfigSupport.warmupRunner(mcpClientWrapper, "12306");
    }

    @Bean
    @ConditionalOnProperty(prefix = "mcp.train-12306", name = "enabled", havingValue = "true")
    public SubagentToolkitPlugin bookingTrainMcpPlugin(
            @Qualifier("train12306McpClient") McpClientWrapper mcpClientWrapper) {
        return McpConfigSupport.bookingPlugin(mcpClientWrapper, "12306", INIT_TIMEOUT);
    }
}
