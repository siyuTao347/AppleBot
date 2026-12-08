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

class StaysMcpConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(StaysMcpConfig.class, FlightMcpConfig.class, TrainMcpConfig.class);

    @Test
    @DisplayName("未开启 mcp.stays-mcp.enabled 时不注册任何酒店 MCP Bean")
    void staysMcpConfig_disabledByDefault() {
        contextRunner.run(context -> {
            assertFalse(context.containsBean("staysMcpClient"));
            assertFalse(context.containsBean("staysMcpWarmup"));
            assertFalse(context.containsBean("bookingStaysMcpPlugin"));
        });
    }

    @Test
    @DisplayName("12306、机票与 stays 酒店 MCP 同时开启时 @Qualifier 正常装配且无多 Bean 冲突")
    void staysFlightAndTrainMcpConfigs_coexistWithoutBeanConflict() {
        contextRunner
                .withPropertyValues(
                        "mcp.stays-mcp.enabled=true",
                        "mcp.stays-mcp.url=http://100.121.74.115:7997/mcp",
                        "mcp.flight-mcp.enabled=true",
                        "mcp.flight-mcp.url=http://127.0.0.1:8000/mcp/",
                        "mcp.train-12306.enabled=true",
                        "mcp.train-12306.url=http://127.0.0.1:8001/mcp/")
                .run(context -> {
                    assertNotNull(context.getBean("staysMcpClient", McpClientWrapper.class));
                    assertNotNull(context.getBean("flightMcpClient", McpClientWrapper.class));
                    assertNotNull(context.getBean("train12306McpClient", McpClientWrapper.class));
                    assertNotNull(context.getBean("staysMcpWarmup"));

                    SubagentToolkitPlugin staysPlugin =
                            context.getBean("bookingStaysMcpPlugin", SubagentToolkitPlugin.class);
                    SubagentToolkitPlugin flightPlugin =
                            context.getBean("bookingFlightMcpPlugin", SubagentToolkitPlugin.class);
                    SubagentToolkitPlugin trainPlugin =
                            context.getBean("bookingTrainMcpPlugin", SubagentToolkitPlugin.class);
                    assertEquals(BotAgentEnum.BOOKING_TRAVEL, staysPlugin.targetAgent());
                    assertEquals(BotAgentEnum.BOOKING_TRAVEL, flightPlugin.targetAgent());
                    assertEquals(BotAgentEnum.BOOKING_TRAVEL, trainPlugin.targetAgent());
                });
    }

    @Test
    @DisplayName("异步预热失败时吞掉异常，不阻断应用启动")
    void staysMcpWarmup_triggersAsyncInitializeAndSwallowsErrors() {
        McpClientWrapper client = mock(McpClientWrapper.class);
        when(client.initialize()).thenReturn(Mono.error(new RuntimeException("cold start failed")));

        StaysMcpConfig config = new StaysMcpConfig();
        assertDoesNotThrow(() -> config.staysMcpWarmup(client).run(new DefaultApplicationArguments()));
        verify(client).initialize();
    }

    @Test
    @DisplayName("挂载 stays 酒店 MCP 工具正常注册且连接失败时优雅降级")
    void bookingStaysMcpPlugin_registersToolsAndDegradesGracefullyOnError() {
        McpClientWrapper okClient = mock(McpClientWrapper.class);
        when(okClient.getName()).thenReturn("stays-mcp");
        when(okClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool searchHotels = McpSchema.Tool.builder()
                .name("search_hotels")
                .description("搜索酒店与房价")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        McpSchema.Tool hotelDetails = McpSchema.Tool.builder()
                .name("get_hotel_details")
                .description("查询酒店房型详情")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(okClient.listTools()).thenReturn(Mono.just(List.of(searchHotels, hotelDetails)));

        StaysMcpConfig config = new StaysMcpConfig();
        Toolkit toolkit = new Toolkit();
        SubagentToolkitPlugin plugin = config.bookingStaysMcpPlugin(okClient);
        assertEquals(BotAgentEnum.BOOKING_TRAVEL, plugin.targetAgent());
        plugin.configure(toolkit);
        assertTrue(toolkit.getToolNames().contains("search_hotels"));
        assertTrue(toolkit.getToolNames().contains("get_hotel_details"));

        McpClientWrapper failingClient = mock(McpClientWrapper.class);
        when(failingClient.getName()).thenReturn("stays-mcp");
        when(failingClient.initialize()).thenReturn(Mono.error(new RuntimeException("timeout")));

        Toolkit degradedToolkit = new Toolkit();
        assertDoesNotThrow(() -> config.bookingStaysMcpPlugin(failingClient).configure(degradedToolkit));
        assertTrue(degradedToolkit.getToolNames().isEmpty());
    }

    @Test
    @DisplayName("可选联调：传入 STAYS_MCP_URL 后直连远端 stays-mcp 打印工具与参数 Schema")
    void testStaysMcpConfig_liveSmokeWhenUrlProvided() {
        String url = System.getProperty("STAYS_MCP_URL", System.getenv("STAYS_MCP_URL"));
        Assumptions.assumeTrue(StringUtils.hasText(url),
                "未设置 STAYS_MCP_URL，跳过远端 stays-mcp 实时联调测试");

        StaysMcpConfig config = new StaysMcpConfig();
        try (McpClientWrapper client = config.staysMcpClient(url)) {
            SubagentToolkitPlugin plugin = config.bookingStaysMcpPlugin(client);
            assertEquals(BotAgentEnum.BOOKING_TRAVEL, plugin.targetAgent());

            Toolkit toolkit = new Toolkit();
            plugin.configure(toolkit);
            Set<String> toolNames = toolkit.getToolNames();
            toolkit.getToolSchemas().forEach(s ->
                    System.out.println(s.getName() + " 参数结构: " + s.getParameters()));
            System.out.println("拉取到的 stays MCP 工具: " + toolNames);
            assertFalse(toolNames.isEmpty(), "未拉取到任何 stays 酒店工具，请检查 URL 或服务状态");
        }
    }
}
