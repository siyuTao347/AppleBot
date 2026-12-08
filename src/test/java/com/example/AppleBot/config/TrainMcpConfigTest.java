package com.example.AppleBot.config;

import com.example.AppleBot.config.mcpConfig.TrainMcpConfig;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class TrainMcpConfigTest {

    @Test
    public void testTrainMcpConfig() {
        String url = System.getenv().getOrDefault("TRAIN_12306_MCP_URL",
                "https://mcp.api-inference");
        TrainMcpConfig config = new TrainMcpConfig();
        try (McpClientWrapper client =
                     config.train12306McpClient(url)) {
            SubagentToolkitPlugin plugin =
                    config.bookingTrainMcpPlugin(client);
            assertEquals(BotAgentEnum.BOOKING_TRAVEL,
                    plugin.targetAgent());
            Toolkit toolkit = new Toolkit();
            plugin.configure(toolkit);
            Set<String> toolNames = toolkit.getToolNames();
            toolkit.getToolSchemas().stream()
                    .filter(s ->
                            s.getName().equals("get-tickets") ||
                            s.getName().equals("get-interline-tickets"))
                            .forEach(s ->System.out.println(s.getName()
                                    + " 参数结构: " + s.getParameters()));
            System.out.println("拉取到的 12306 MCP 工具: " +
                    toolNames);
            assertFalse(toolNames.isEmpty(), "未拉取到任何12306 工具，请检查 URL 或鉴权头");
        }
    }

    @Test
    void train12306McpWarmup_triggersAsyncInitializeAndSwallowsErrors() {
        McpClientWrapper client = mock(McpClientWrapper.class);
        when(client.initialize()).thenReturn(Mono.error(new RuntimeException("cold start failed")));

        TrainMcpConfig config = new TrainMcpConfig();
        assertDoesNotThrow(() -> config.train12306McpWarmup(client).run(new DefaultApplicationArguments()));
        verify(client).initialize();
    }

    @Test
    void bookingTrainMcpPlugin_registersToolsAndDegradesGracefullyOnError() {
        McpClientWrapper okClient = mock(McpClientWrapper.class);
        when(okClient.getName()).thenReturn("train-12306");
        when(okClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool getTickets = McpSchema.Tool.builder()
                .name("get-tickets")
                .description("查询车次余票")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(okClient.listTools()).thenReturn(Mono.just(List.of(getTickets)));

        TrainMcpConfig config = new TrainMcpConfig();
        Toolkit toolkit = new Toolkit();
        config.bookingTrainMcpPlugin(okClient).configure(toolkit);
        assertTrue(toolkit.getToolNames().contains("get-tickets"));

        McpClientWrapper failingClient = mock(McpClientWrapper.class);
        when(failingClient.getName()).thenReturn("train-12306");
        when(failingClient.initialize()).thenReturn(Mono.error(new RuntimeException("timeout")));

        Toolkit degradedToolkit = new Toolkit();
        assertDoesNotThrow(() -> config.bookingTrainMcpPlugin(failingClient).configure(degradedToolkit));
        assertTrue(degradedToolkit.getToolNames().isEmpty());
    }
}
