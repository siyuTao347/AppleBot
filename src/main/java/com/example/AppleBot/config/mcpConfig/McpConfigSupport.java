package com.example.AppleBot.config.mcpConfig;

import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;

import java.time.Duration;

/**
 * 差旅查询类远程 Streamable HTTP MCP 客户端装配与预热支撑。
 */
@Slf4j
final class McpConfigSupport {

    private McpConfigSupport() {}

    static McpClientWrapper streamableClient(
            String clientName, String url, Duration requestTimeout, Duration initTimeout) {
        return McpClientBuilder.create(clientName)
                .streamableHttpTransport(url)
                .timeout(requestTimeout)
                .initializationTimeout(initTimeout)
                .buildSync();
    }

    static ApplicationRunner warmupRunner(McpClientWrapper client, String label) {
        return args -> client.initialize().subscribe(
                ignored -> {},
                e -> log.warn("预热初始化 {} MCP 失败，将在首次调用时重试: {}", label, e.getMessage()));
    }

    static SubagentToolkitPlugin bookingPlugin(
            McpClientWrapper client, String label, Duration initTimeout) {
        return new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                try {
                    toolkit.registerMcpClient(client).block(initTimeout);
                } catch (Exception e) {
                    log.warn("挂载 {} MCP 失败，已降级跳过: {}", label, e.getMessage());
                }
            }
        };
    }
}
