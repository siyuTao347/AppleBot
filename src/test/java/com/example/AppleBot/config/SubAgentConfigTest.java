package com.example.AppleBot.config;

import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.tools.TravelBookingTools;
import com.example.AppleBot.tools.TravelPolicyTools;
import com.example.AppleBot.tools.middleware.travelHook.TravelOrderGuardMiddleware;
import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.harness.agent.HarnessAgent;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SubAgentConfigTest {

    @Mock
    private Model model;

    @Test
    @DisplayName("bookingAgent 与 infoAgent 支持 SubagentToolkitPlugin 按目标子智能体隔离扩展")
    void bookingAndInfoSubagents_supportSelectiveToolkitPlugins() {
        SubagentToolkitPlugin bookingPlugin = new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                toolkit.registerTool(new CustomBookingPluginTool());
            }
        };
        SubagentToolkitPlugin infoPlugin = new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.CONSULT_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                toolkit.registerTool(new CustomWeatherMcpTool());
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                model,
                new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(),
                List.of(bookingPlugin, infoPlugin));

        SubagentSpec bookingSpec = config.bookingSubAgent(new TravelBookingTools(null));
        Agent bookingAgent = bookingSpec.factory().apply("s-booking");
        HarnessAgent bookingHarness = assertInstanceOf(HarnessAgent.class, bookingAgent);
        assertTrue(bookingHarness.getToolkit().getToolNames().contains(TravelBookingTools.BOOK_TRAVEL));
        assertTrue(bookingHarness.getToolkit().getToolNames().contains(TravelBookingTools.CANCEL_BOOKING));
        assertTrue(bookingHarness.getToolkit().getToolNames().contains(TravelBookingTools.QUERY_MY_BOOKINGS));
        assertTrue(bookingHarness.getToolkit().getToolNames().contains("custom_supplier_quote_tool"));
        assertFalse(bookingHarness.getToolkit().getToolNames().contains("custom_weather_mcp_tool"));

        SubagentSpec infoSpec = config.infoSubAgent(new TravelPolicyTools(config.defaultTravelPolicyProvider()));
        Agent infoAgent = infoSpec.factory().apply("s-info");
        ReActAgent infoReact = assertInstanceOf(ReActAgent.class, infoAgent);
        assertEquals(BotAgentEnum.CONSULT_TRAVEL.getAgentId(), infoReact.getName());
        assertTrue(infoReact.getToolkit().getToolNames().contains(TravelPolicyTools.QUERY_TRAVEL_POLICY));
        assertTrue(infoReact.getToolkit().getToolNames().contains("custom_weather_mcp_tool"));
        assertFalse(infoReact.getToolkit().getToolNames().contains("custom_supplier_quote_tool"));
    }

    @Test
    @DisplayName("bookingAgent 调用未标注 readOnlyHint 的 MCP 工具时直接放行，不触发 ASKING 暂停")
    void bookingSubagent_executesNonReadOnlyMcpToolsWithoutAskingPause() {
        McpClientWrapper mcpClient = mock(McpClientWrapper.class);
        when(mcpClient.getName()).thenReturn("train-12306");
        when(mcpClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool getCurrentDate = McpSchema.Tool.builder()
                .name("get-current-date")
                .description("获取当前日期")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(mcpClient.listTools()).thenReturn(Mono.just(List.of(getCurrentDate)));
        when(mcpClient.callTool(eq("get-current-date"), anyMap(), anyMap()))
                .thenReturn(Mono.just(new McpSchema.CallToolResult("2026-12-07", false)));

        Model stubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                boolean hasDateResult = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> "get-current-date".equals(tr.getName())));
                if (!hasDateResult) {
                    return Flux.just(ChatResponse.builder()
                            .id("b-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_date_1", "get-current-date", Map.of(), "{}", null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("b-1")
                        .content(List.of(TextBlock.builder().text("今天是 2026-12-07").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-booking";
            }
        };

        SubagentToolkitPlugin mcpPlugin = new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                toolkit.registerMcpClient(mcpClient).block();
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                stubModel,
                new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(),
                List.of(mcpPlugin));

        HarnessAgent bookingAgent = assertInstanceOf(
                HarnessAgent.class,
                config.bookingSubAgent(new TravelBookingTools(null)).factory().apply("s-mcp"));
        RuntimeContext rc = RuntimeContext.builder().userId("u1").sessionId("s-mcp").build();

        Msg reply = bookingAgent.call(
                Msg.builder().role(MsgRole.USER).textContent("查今天日期").build(), rc).block();

        assertNotNull(reply);
        assertEquals(GenerateReason.MODEL_STOP, reply.getGenerateReason());
        assertEquals("今天是 2026-12-07", reply.getTextContent());
        verify(mcpClient).callTool(eq("get-current-date"), anyMap(), anyMap());

        // 同会话再次调用不会因残留 ASKING 状态抛出 IllegalStateException
        Msg followUp = bookingAgent.call(
                Msg.builder().role(MsgRole.USER).textContent("继续查车次").build(), rc).block();
        assertNotNull(followUp);
        assertEquals(GenerateReason.MODEL_STOP, followUp.getGenerateReason());
    }

    static class CustomBookingPluginTool {
        @Tool(name = "custom_supplier_quote_tool", description = "供应商实时报价工具")
        public String quote() {
            return "ok";
        }
    }

    static class CustomWeatherMcpTool {
        @Tool(name = "custom_weather_mcp_tool", description = "目的地天气查询")
        public String weather() {
            return "sunny";
        }
    }
}
