package com.example.AppleBot.config.mcpConfig;

import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FlightMcpConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(FlightMcpConfig.class, TrainMcpConfig.class);

    @Test
    @DisplayName("未开启 mcp.flight-mcp.enabled 时不注册任何机票 MCP Bean")
    void flightMcpConfig_disabledByDefault() {
        contextRunner.run(context -> {
            assertFalse(context.containsBean("flightMcpClient"));
            assertFalse(context.containsBean("flightFliMcpWarmup"));
            assertFalse(context.containsBean("bookingFlightMcpPlugin"));
        });
    }

    @Test
    @DisplayName("同时开启 12306 与 fli 机票 MCP 时 @Qualifier 正常装配且无多 Bean 冲突")
    void flightAndTrainMcpConfigs_coexistWithoutBeanConflict() {
        contextRunner
                .withPropertyValues(
                        "mcp.flight-mcp.enabled=true",
                        "mcp.flight-mcp.url=http://127.0.0.1:8000/mcp/",
                        "mcp.train-12306.enabled=true",
                        "mcp.train-12306.url=http://127.0.0.1:8001/mcp/")
                .run(context -> {
                    assertNotNull(context.getBean("flightMcpClient", McpClientWrapper.class));
                    assertNotNull(context.getBean("train12306McpClient", McpClientWrapper.class));
                    assertNotNull(context.getBean("flightFliMcpWarmup"));
                    assertNotNull(context.getBean("train12306McpWarmup"));

                    SubagentToolkitPlugin flightPlugin =
                            context.getBean("bookingFlightMcpPlugin", SubagentToolkitPlugin.class);
                    SubagentToolkitPlugin trainPlugin =
                            context.getBean("bookingTrainMcpPlugin", SubagentToolkitPlugin.class);
                    assertEquals(BotAgentEnum.BOOKING_TRAVEL, flightPlugin.targetAgent());
                    assertEquals(BotAgentEnum.BOOKING_TRAVEL, trainPlugin.targetAgent());
                });
    }

    @Test
    @DisplayName("异步预热失败时吞掉异常，不阻断应用启动")
    void flightFliMcpWarmup_triggersAsyncInitializeAndSwallowsErrors() {
        McpClientWrapper client = mock(McpClientWrapper.class);
        when(client.initialize()).thenReturn(Mono.error(new RuntimeException("cold start failed")));

        FlightMcpConfig config = new FlightMcpConfig();
        assertDoesNotThrow(() -> config.flightFliMcpWarmup(client).run(new DefaultApplicationArguments()));
        verify(client).initialize();
    }

    @Test
    @DisplayName("挂载 fli MCP 工具正常注册且连接失败时优雅降级")
    void bookingFlightMcpPlugin_registersToolsAndDegradesGracefullyOnError() {
        McpClientWrapper okClient = mock(McpClientWrapper.class);
        when(okClient.getName()).thenReturn("flight-mcp");
        when(okClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool searchFlights = McpSchema.Tool.builder()
                .name("search_flights")
                .description("搜索实时航班")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        McpSchema.Tool searchDates = McpSchema.Tool.builder()
                .name("search_dates")
                .description("查询低价日期")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(okClient.listTools()).thenReturn(Mono.just(List.of(searchFlights, searchDates)));

        FlightMcpConfig config = new FlightMcpConfig();
        Toolkit toolkit = new Toolkit();
        SubagentToolkitPlugin plugin = config.bookingFlightMcpPlugin(okClient);
        assertEquals(BotAgentEnum.BOOKING_TRAVEL, plugin.targetAgent());
        plugin.configure(toolkit);
        assertTrue(toolkit.getToolNames().contains("search_flights"));
        assertTrue(toolkit.getToolNames().contains("search_dates"));

        McpClientWrapper failingClient = mock(McpClientWrapper.class);
        when(failingClient.getName()).thenReturn("flight-mcp");
        when(failingClient.initialize()).thenReturn(Mono.error(new RuntimeException("timeout")));

        Toolkit degradedToolkit = new Toolkit();
        assertDoesNotThrow(() -> config.bookingFlightMcpPlugin(failingClient).configure(degradedToolkit));
        assertTrue(degradedToolkit.getToolNames().isEmpty());
    }

    @Test
    @DisplayName("可选联调：传入 FLIGHT_MCP_URL 后直连远端 fli-mcp 打印工具与参数 Schema")
    void testFlightMcpConfig_liveSmokeWhenUrlProvided() {
        String url = System.getProperty("FLIGHT_MCP_URL", System.getenv("FLIGHT_MCP_URL"));
        Assumptions.assumeTrue(StringUtils.hasText(url),
                "未设置 FLIGHT_MCP_URL，跳过远端 fli-mcp 实时联调测试");

        FlightMcpConfig config = new FlightMcpConfig();
        try (McpClientWrapper client = config.flightMcpClient(url)) {
            SubagentToolkitPlugin plugin = config.bookingFlightMcpPlugin(client);
            assertEquals(BotAgentEnum.BOOKING_TRAVEL, plugin.targetAgent());

            Toolkit toolkit = new Toolkit();
            plugin.configure(toolkit);
            Set<String> toolNames = toolkit.getToolNames();
            toolkit.getToolSchemas().forEach(s ->
                    System.out.println(s.getName() + " 参数结构: " + s.getParameters()));
            System.out.println("拉取到的 fli MCP 工具: " + toolNames);
            assertFalse(toolNames.isEmpty(), "未拉取到任何 fli 机票工具，请检查 URL 或容器状态");
        }
    }
}
