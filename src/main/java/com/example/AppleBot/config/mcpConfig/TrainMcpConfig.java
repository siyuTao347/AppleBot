package com.example.AppleBot.config.mcpConfig;

import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Slf4j
@Configuration
public class TrainMcpConfig {

    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    static final Duration INIT_TIMEOUT = Duration.ofSeconds(30);

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "mcp.train-12306", name = "enabled", havingValue = "true")
    public McpClientWrapper train12306McpClient(@Value("${mcp.train-12306.url}") String url) {
        return McpClientBuilder.create("train-12306")
                .streamableHttpTransport(url)
                .timeout(REQUEST_TIMEOUT)
                .initializationTimeout(INIT_TIMEOUT)
                .buildSync();
    }

    @Bean
    @ConditionalOnProperty(prefix = "mcp.train-12306", name = "enabled", havingValue = "true")
    public ApplicationRunner train12306McpWarmup(@Qualifier("train12306McpClient") McpClientWrapper mcpClientWrapper) {
        // 异步预热远端 12306 MCP，避免首轮对话扛住冷启动建连耗时。
        return args -> mcpClientWrapper.initialize().subscribe(
                ignored -> {},
                e -> log.warn("预热初始化 12306 MCP 失败，将在首次调用时重试: {}", e.getMessage()));
    }

    @Bean
    @ConditionalOnProperty(prefix = "mcp.train-12306", name = "enabled", havingValue = "true")
    public SubagentToolkitPlugin bookingTrainMcpPlugin(@Qualifier("train12306McpClient")McpClientWrapper mcpClientWrapper) {
        return new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }
            @Override
            public void configure(Toolkit toolkit) {
                try {
                    toolkit.registerMcpClient(mcpClientWrapper).block(INIT_TIMEOUT);
                } catch (Exception e) {
                    log.warn("挂载 12306 MCP 失败，已降级跳过: {}", e.getMessage());
                }
            }
        };
    }
}
