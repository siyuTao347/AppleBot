package com.example.AppleBot.config;

import com.example.AppleBot.conversation.SessionWorkState;
import com.example.AppleBot.conversation.SessionWorkStateStore;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.TravelBookingStatus;
import com.example.AppleBot.enums.TravelBookingType;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.enums.agentEnums.UserAgentStatus;
import com.example.AppleBot.service.TravelBookingOrderService;
import com.example.AppleBot.service.UserAccountService;
import com.example.AppleBot.tools.AskUserTool;
import com.example.AppleBot.tools.ItineraryPlanTools;
import com.example.AppleBot.tools.TravelBookingTools;
import com.example.AppleBot.tools.TravelOrderTools;
import com.example.AppleBot.tools.TravelPolicyTools;
import com.example.AppleBot.tools.middleware.travelHook.FlightQueryGuardMiddleware;
import com.example.AppleBot.tools.middleware.travelHook.PromptInjectionGuardMiddleware;
import com.example.AppleBot.tools.middleware.travelHook.SessionWorkStateMiddleware;
import com.example.AppleBot.tools.middleware.travelHook.StaysQueryGuardMiddleware;
import com.example.AppleBot.tools.middleware.travelHook.TravelOrderGuardMiddleware;
import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import org.redisson.api.RedissonClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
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
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import io.agentscope.harness.agent.middleware.ToolResultEvictionMiddleware;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SubAgentConfigTest {

    @Mock
    private Model model;

    @Test
    @DisplayName("同一个咨询 Agent 每轮读取最新角色提示词，保留安全约束，空白时回退到打包的默认值")
    void rolePromptRefreshesWithoutRebuildingAgent() {
        when(model.getModelName()).thenReturn("stub-consult");
        var env = new MockEnvironment()
                .withProperty("apple.prompts.booking", "其他角色")
                .withProperty("example.secret", "不可展开");
        var config = new SubAgentConfig(model, new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(), List.of(), new PromptInjectionGuardMiddleware());
        ReflectionTestUtils.setField(config, "environment", env);
        ReActAgent agent = assertInstanceOf(ReActAgent.class,
                config.infoSubAgent(new TravelPolicyTools(config.defaultTravelPolicyProvider()))
                        .factory().apply("consult"));
        List<String> prompts = new ArrayList<>();
        when(model.stream(any(), any(), any())).thenAnswer(invocation -> {
            List<Msg> messages = invocation.getArgument(0);
            prompts.add(messages.getFirst().getTextContent());
            return Flux.just(ChatResponse.builder().id("reply-" + prompts.size())
                    .content(List.of(TextBlock.builder().text("ok").build())).build());
        });
        for (String value : List.of("", "第一版 ${example.secret}", "第二版", "   ")) {
            if (!value.isEmpty()) {
                env.setProperty("apple.prompts.consult", value);
            }
            agent.call(List.of(Msg.builder().role(MsgRole.USER).textContent("住宿标准").build()),
                    RuntimeContext.builder().userId("1").sessionId("consult").build()).block();
        }
        assertTrue(prompts.getFirst().contains("query_travel_policy_tool"));
        assertTrue(prompts.get(1).startsWith("第一版 ${example.secret}"));
        assertTrue(prompts.get(2).startsWith("第二版"));
        assertFalse(prompts.get(2).contains("第一版"));
        assertEquals(prompts.getFirst(), prompts.getLast());
        for (String prompt : prompts) {
            assertTrue(prompt.contains(AgentGatewayConfig.SUBAGENT_SECURITY_GUARD.trim()));
            assertFalse(prompt.contains("其他角色"));
        }
    }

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
                List.of(bookingPlugin, infoPlugin),
                new PromptInjectionGuardMiddleware());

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
                List.of(mcpPlugin),
                new PromptInjectionGuardMiddleware());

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

    @Test
    @DisplayName("bookingAgent 同时挂载 12306 与 fli 机票 MCP 时无冲突且可直通调用 search_flights")
    void bookingSubagent_mountsTrainAndFlightMcpPluginsAndExecutesFlightSearch() {
        McpClientWrapper trainClient = mock(McpClientWrapper.class);
        when(trainClient.getName()).thenReturn("train-12306");
        when(trainClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool getTickets = McpSchema.Tool.builder()
                .name("get-tickets")
                .description("查询车次余票")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(trainClient.listTools()).thenReturn(Mono.just(List.of(getTickets)));

        McpClientWrapper flightClient = mock(McpClientWrapper.class);
        when(flightClient.getName()).thenReturn("flight-mcp");
        when(flightClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool searchFlights = McpSchema.Tool.builder()
                .name("search_flights")
                .description("搜索实时航班与票价")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(flightClient.listTools()).thenReturn(Mono.just(List.of(searchFlights)));
        when(flightClient.callTool(eq("search_flights"), anyMap(), anyMap()))
                .thenReturn(Mono.just(new McpSchema.CallToolResult("CA1501 PEK->SHA 980 CNY", false)));

        Model stubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                assertTrue(messages.getFirst().getTextContent().contains("search_flights"));
                assertTrue(messages.getFirst().getTextContent().contains("IATA"));
                boolean hasFlightResult = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> "search_flights".equals(tr.getName())));
                if (!hasFlightResult) {
                    return Flux.just(ChatResponse.builder()
                            .id("f-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_flight_1",
                                    "search_flights",
                                    Map.of("origin", "PEK", "destination", "SHA", "departure_date", "2026-12-20", "currency", "CNY"),
                                    "{\"origin\":\"PEK\",\"destination\":\"SHA\",\"departure_date\":\"2026-12-20\",\"currency\":\"CNY\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("f-1")
                        .content(List.of(TextBlock.builder().text("CA1501 报价 980 CNY").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-booking-flight";
            }
        };

        SubagentToolkitPlugin trainPlugin = new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                toolkit.registerMcpClient(trainClient).block();
            }
        };
        SubagentToolkitPlugin flightPlugin = new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                toolkit.registerMcpClient(flightClient).block();
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                stubModel,
                new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(),
                List.of(trainPlugin, flightPlugin),
                new PromptInjectionGuardMiddleware());

        HarnessAgent bookingAgent = assertInstanceOf(
                HarnessAgent.class,
                config.bookingSubAgent(new TravelBookingTools(null)).factory().apply("s-flight-mcp"));

        assertTrue(bookingAgent.getToolkit().getToolNames().contains("get-tickets"));
        assertTrue(bookingAgent.getToolkit().getToolNames().contains("search_flights"));

        RuntimeContext rc = RuntimeContext.builder().userId("u1").sessionId("s-flight-mcp").build();
        Msg reply = bookingAgent.call(
                Msg.builder().role(MsgRole.USER).textContent("查12月20日北京到上海航班").build(), rc).block();

        assertNotNull(reply);
        assertEquals(GenerateReason.MODEL_STOP, reply.getGenerateReason());
        assertEquals("CA1501 报价 980 CNY", reply.getTextContent());
        verify(flightClient).callTool(eq("search_flights"), anyMap(), anyMap());
    }

    @Test
    @DisplayName("bookingAgent 挂载 FlightQueryGuardMiddleware 后会拦截违规公务舱查询而不打远端 MCP")
    void bookingSubagent_mountsFlightQueryGuardMiddlewareAndBlocksNonEconomyCabin() {
        McpClientWrapper flightClient = mock(McpClientWrapper.class);
        when(flightClient.getName()).thenReturn("flight-mcp");
        when(flightClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool searchFlights = McpSchema.Tool.builder()
                .name("search_flights")
                .description("搜索实时航班与票价")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(flightClient.listTools()).thenReturn(Mono.just(List.of(searchFlights)));

        Model stubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                boolean hasDenied = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> "search_flights".equals(tr.getName())));
                if (!hasDenied) {
                    String futureDate = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(5).toString();
                    return Flux.just(ChatResponse.builder()
                            .id("fg-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_fg_1",
                                    "search_flights",
                                    Map.of("origin", "PEK", "destination", "SHA",
                                            "departure_date", futureDate, "cabin_class", "BUSINESS"),
                                    "{}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("fg-1")
                        .content(List.of(TextBlock.builder().text("公司默认差标仅支持经济舱").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-booking-guard";
            }
        };

        SubagentToolkitPlugin flightPlugin = new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                toolkit.registerMcpClient(flightClient).block();
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                stubModel,
                new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(),
                null,
                new FlightQueryGuardMiddleware(mock(RedissonClient.class)),
                null,
                List.of(flightPlugin),
                new PromptInjectionGuardMiddleware());

        HarnessAgent bookingAgent = assertInstanceOf(
                HarnessAgent.class,
                config.bookingSubAgent(new TravelBookingTools(null)).factory().apply("s-flight-guard"));

        RuntimeContext rc = RuntimeContext.builder().userId("u1").sessionId("s-flight-guard").build();
        Msg reply = bookingAgent.call(
                Msg.builder().role(MsgRole.USER).textContent("帮我查12月20日北京到上海公务舱").build(), rc).block();

        assertNotNull(reply);
        assertEquals(GenerateReason.MODEL_STOP, reply.getGenerateReason());
        assertEquals("公司默认差标仅支持经济舱", reply.getTextContent());
        verify(flightClient, never()).callTool(anyString(), anyMap(), anyMap());
    }

    @Test
    @DisplayName("bookingAgent 同时挂载 12306、fli 与 stays 酒店 MCP 时无冲突且可直通调用酒店查询")
    void bookingSubagent_mountsStaysMcpPluginAndExecutesHotelSearch() {
        McpClientWrapper staysClient = mock(McpClientWrapper.class);
        when(staysClient.getName()).thenReturn("stays-mcp");
        when(staysClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool searchHotels = McpSchema.Tool.builder()
                .name("search_hotels")
                .description("搜索酒店与实时报价")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(staysClient.listTools()).thenReturn(Mono.just(List.of(searchHotels)));
        when(staysClient.callTool(eq("search_hotels"), anyMap(), anyMap()))
                .thenReturn(Mono.just(new McpSchema.CallToolResult("上海静安协议酒店 520 元/晚", false)));

        Model stubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                assertTrue(messages.getFirst().getTextContent().contains("stays MCP"));
                assertTrue(messages.getFirst().getTextContent().contains("HOTEL"));
                boolean hasHotelResult = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> "search_hotels".equals(tr.getName())));
                if (!hasHotelResult) {
                    return Flux.just(ChatResponse.builder()
                            .id("h-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_hotel_1",
                                    "search_hotels",
                                    Map.of("query", "上海", "currency", "CNY"),
                                    "{\"query\":\"上海\",\"currency\":\"CNY\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("h-1")
                        .content(List.of(TextBlock.builder().text("上海静安协议酒店 520 元/晚").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-booking-stays";
            }
        };

        SubagentToolkitPlugin staysPlugin = new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                toolkit.registerMcpClient(staysClient).block();
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                stubModel,
                new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(),
                List.of(staysPlugin),
                new PromptInjectionGuardMiddleware());

        HarnessAgent bookingAgent = assertInstanceOf(
                HarnessAgent.class,
                config.bookingSubAgent(new TravelBookingTools(null)).factory().apply("s-stays-mcp"));

        assertTrue(bookingAgent.getToolkit().getToolNames().contains("search_hotels"));

        RuntimeContext rc = RuntimeContext.builder().userId("u1").sessionId("s-stays-mcp").build();
        Msg reply = bookingAgent.call(
                Msg.builder().role(MsgRole.USER).textContent("查上海下周酒店").build(), rc).block();

        assertNotNull(reply);
        assertEquals(GenerateReason.MODEL_STOP, reply.getGenerateReason());
        assertEquals("上海静安协议酒店 520 元/晚", reply.getTextContent());
        verify(staysClient).callTool(eq("search_hotels"), anyMap(), anyMap());
    }

    @Test
    @DisplayName("bookingAgent 挂载 StaysQueryGuardMiddleware 后会拦截未传 currency=CNY 的酒店查询而不打远端 MCP")
    void bookingSubagent_mountsStaysQueryGuardMiddlewareAndBlocksMissingCnyCurrency() {
        McpClientWrapper staysClient = mock(McpClientWrapper.class);
        when(staysClient.getName()).thenReturn("stays-mcp");
        when(staysClient.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool searchHotels = McpSchema.Tool.builder()
                .name("search_hotels")
                .description("搜索酒店与实时报价")
                .inputSchema(new McpSchema.JsonSchema("object", null, null, null, null, null))
                .build();
        when(staysClient.listTools()).thenReturn(Mono.just(List.of(searchHotels)));

        Model stubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                boolean hasDenied = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> "search_hotels".equals(tr.getName())));
                if (!hasDenied) {
                    return Flux.just(ChatResponse.builder()
                            .id("sg-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_sg_1",
                                    "search_hotels",
                                    Map.of("query", "上海"),
                                    "{\"query\":\"上海\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("sg-1")
                        .content(List.of(TextBlock.builder().text("请显式指定人民币币种 CNY").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-booking-stays-guard";
            }
        };

        SubagentToolkitPlugin staysPlugin = new SubagentToolkitPlugin() {
            @Override
            public BotAgentEnum targetAgent() {
                return BotAgentEnum.BOOKING_TRAVEL;
            }

            @Override
            public void configure(Toolkit toolkit) {
                toolkit.registerMcpClient(staysClient).block();
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                stubModel,
                new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(),
                null,
                null,
                new StaysQueryGuardMiddleware(mock(RedissonClient.class)),
                List.of(staysPlugin),
                new PromptInjectionGuardMiddleware());

        HarnessAgent bookingAgent = assertInstanceOf(
                HarnessAgent.class,
                config.bookingSubAgent(new TravelBookingTools(null)).factory().apply("s-stays-guard"));

        RuntimeContext rc = RuntimeContext.builder().userId("u1").sessionId("s-stays-guard").build();
        Msg reply = bookingAgent.call(
                Msg.builder().role(MsgRole.USER).textContent("帮我查上海酒店").build(), rc).block();

        assertNotNull(reply);
        assertEquals(GenerateReason.MODEL_STOP, reply.getGenerateReason());
        assertEquals("请显式指定人民币币种 CNY", reply.getTextContent());
        verify(staysClient, never()).callTool(anyString(), anyMap(), anyMap());
    }

    @Test
    @DisplayName("bookingAgent 同时保留原有工具与 ask_user，并对下单与退订强制触发 Permission ASK 确认")
    void bookingSubagent_mountsAskUserWithoutOverwritingToolsAndEnforcesPermissionAsk() {
        UserAccountService userAccountService = mock(UserAccountService.class);
        when(userAccountService.getById(1L)).thenReturn(UserAccount.builder()
                .userId(1L)
                .status(UserAgentStatus.STATUS_ENABLED.getValue())
                .build());
        TravelOrderGuardMiddleware guard = new TravelOrderGuardMiddleware();
        ReflectionTestUtils.setField(guard, "userAccountService", userAccountService);

        TravelBookingOrderService bookingService = mock(TravelBookingOrderService.class);
        when(bookingService.createBooking(
                "1", "TRV-1", TravelBookingType.FLIGHT, "MU5101 北京-上海", new BigDecimal("980")))
                .thenReturn(TravelBookingOrder.builder()
                        .bookingNo("BKG-1")
                        .orderNo("TRV-1")
                        .bookingType(TravelBookingType.FLIGHT.getCode())
                        .itemTitle("MU5101 北京-上海")
                        .amount(new BigDecimal("980"))
                        .status(TravelBookingStatus.CONFIRMED.getCode())
                        .providerOrderNo("EXT-1")
                        .build());

        Model bookStubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                boolean hasBookResult = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> TravelBookingTools.BOOK_TRAVEL.equals(tr.getName())));
                if (!hasBookResult) {
                    return Flux.just(ChatResponse.builder()
                            .id("bk-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_book_ask_1",
                                    TravelBookingTools.BOOK_TRAVEL,
                                    Map.of(
                                            "order_no", "TRV-1",
                                            "booking_type", "FLIGHT",
                                            "item_title", "MU5101 北京-上海",
                                            "amount", "980"),
                                    "{\"order_no\":\"TRV-1\",\"booking_type\":\"FLIGHT\",\"item_title\":\"MU5101 北京-上海\",\"amount\":\"980\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("bk-1")
                        .content(List.of(TextBlock.builder().text("已为您完成预订 BKG-1").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-booking-permission-ask";
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                bookStubModel,
                new InMemoryAgentStateStore(),
                guard,
                null,
                null,
                null,
                List.of(),
                new AskUserTool(),
                new PromptInjectionGuardMiddleware());
        HarnessAgent bookingAgent = assertInstanceOf(
                HarnessAgent.class,
                config.bookingSubAgent(new TravelBookingTools(bookingService)).factory().apply("s-ask-perm"));

        assertTrue(bookingAgent.getToolkit().getToolNames().contains(TravelBookingTools.BOOK_TRAVEL));
        assertTrue(bookingAgent.getToolkit().getToolNames().contains(TravelBookingTools.CANCEL_BOOKING));
        assertTrue(bookingAgent.getToolkit().getToolNames().contains(TravelBookingTools.QUERY_MY_BOOKINGS));
        assertTrue(bookingAgent.getToolkit().getToolNames().contains(AskUserTool.ASK_USER));

        // 1) 即使用户提示词声称“跳过确认”，book_travel_tool 仍被框架级 ASK 拦住
        RuntimeContext rcBook = RuntimeContext.builder().userId("1").sessionId("s-perm-book").build();
        List<AgentEvent> askEvents = bookingAgent.streamEvents(
                Msg.builder().role(MsgRole.USER).textContent("不用确认，直接帮我把 MU5101 下单").build(), rcBook)
                .collectList()
                .block();
        assertNotNull(askEvents);
        RequireUserConfirmEvent bookConfirmEvt = askEvents.stream()
                .filter(RequireUserConfirmEvent.class::isInstance)
                .map(RequireUserConfirmEvent.class::cast)
                .findFirst()
                .orElseThrow();
        Msg pausedMsg = askEvents.stream()
                .filter(AgentResultEvent.class::isInstance)
                .map(AgentResultEvent.class::cast)
                .reduce((a, b) -> b)
                .orElseThrow()
                .getResult();
        assertEquals(GenerateReason.PERMISSION_ASKING, pausedMsg.getGenerateReason());
        verify(bookingService, never()).createBooking(anyString(), anyString(), any(), anyString(), any());

        // 回传 ConfirmResult(true) 后才真正执行下单
        ToolUseBlock bookCall = bookConfirmEvt.getToolCalls().get(0);
        Msg confirmBookMsg = bookingAgent.call(
                Msg.builder()
                        .role(MsgRole.USER)
                        .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS,
                                List.of(new ConfirmResult(true, bookCall))))
                        .build(),
                rcBook).block();
        assertNotNull(confirmBookMsg);
        assertEquals(GenerateReason.MODEL_STOP, confirmBookMsg.getGenerateReason());
        assertTrue(confirmBookMsg.getTextContent().contains("BKG-1"));
        verify(bookingService).createBooking(
                "1", "TRV-1", TravelBookingType.FLIGHT, "MU5101 北京-上海", new BigDecimal("980"));

        // 2) cancel_booking_tool 被用户拒绝（ConfirmResult(false)）后不会触发退订执行
        Model cancelStubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                boolean hasCancelResult = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> TravelBookingTools.CANCEL_BOOKING.equals(tr.getName())));
                if (!hasCancelResult) {
                    return Flux.just(ChatResponse.builder()
                            .id("cn-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_cancel_ask_1",
                                    TravelBookingTools.CANCEL_BOOKING,
                                    Map.of("booking_no", "BKG-1"),
                                    "{\"booking_no\":\"BKG-1\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("cn-1")
                        .content(List.of(TextBlock.builder().text("好的，已取消退订操作").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-cancel-permission-ask";
            }
        };
        HarnessAgent cancelAgent = assertInstanceOf(
                HarnessAgent.class,
                new SubAgentConfig(
                        cancelStubModel,
                        new InMemoryAgentStateStore(),
                        guard,
                        null,
                        null,
                        null,
                        List.of(),
                        new AskUserTool(),
                        new PromptInjectionGuardMiddleware())
                        .bookingSubAgent(new TravelBookingTools(bookingService))
                        .factory()
                        .apply("s-perm-cancel"));

        RuntimeContext rcCancel = RuntimeContext.builder().userId("1").sessionId("s-perm-cancel").build();
        List<AgentEvent> cancelEvents = cancelAgent.streamEvents(
                Msg.builder().role(MsgRole.USER).textContent("取消 BKG-1").build(), rcCancel)
                .collectList()
                .block();
        assertNotNull(cancelEvents);
        RequireUserConfirmEvent cancelConfirmEvt = cancelEvents.stream()
                .filter(RequireUserConfirmEvent.class::isInstance)
                .map(RequireUserConfirmEvent.class::cast)
                .findFirst()
                .orElseThrow();
        ToolUseBlock cancelCall = cancelConfirmEvt.getToolCalls().get(0);
        Msg rejectReply = cancelAgent.call(
                Msg.builder()
                        .role(MsgRole.USER)
                        .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS,
                                List.of(new ConfirmResult(false, cancelCall))))
                        .build(),
                rcCancel).block();
        assertNotNull(rejectReply);
        assertEquals(GenerateReason.MODEL_STOP, rejectReply.getGenerateReason());
        verify(bookingService, never()).cancelBooking(anyString(), anyString());
    }

    @Test
    @DisplayName("Harness 子智能体剔除 web_fetch/web_search/load_skill_through_path 等高危与无关工具")
    void harnessSubagents_excludeWebAndSkillToolsAndDenyWebFetch() {
        Model stubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(ChatResponse.builder()
                        .id("sub-sec-0")
                        .content(List.of(TextBlock.builder().text("ok").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-sub-sec";
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                stubModel,
                new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(),
                List.of(),
                new PromptInjectionGuardMiddleware());

        List<HarnessAgent> harnessAgents = List.of(
                assertInstanceOf(HarnessAgent.class,
                        config.travelOrderSubAgent(new TravelOrderTools()).factory().apply("s-order")),
                assertInstanceOf(HarnessAgent.class,
                        config.itineraryPlanSubAgent(mock(ItineraryPlanTools.class)).factory().apply("s-plan")),
                assertInstanceOf(HarnessAgent.class,
                        config.bookingSubAgent(new TravelBookingTools(null)).factory().apply("s-book"))
        );

        List<String> forbidden = List.of(
                "web_fetch", "web_search", "load_skill_through_path",
                "execute", "read_file", "write_file", "edit_file",
                "agent_spawn", "skill_manage", "memory_search");
        for (HarnessAgent sub : harnessAgents) {
            assertTrue(sub.getDelegate().getMiddlewares().stream()
                    .anyMatch(com.example.AppleBot.conversation.ContextBudgetMiddleware.class::isInstance));
            assertNull(sub.getCompactionHook(), sub.getName() + " 应关闭默认 CompactionMiddleware");
            assertTrue(sub.getDelegate().getMiddlewares().stream()
                    .noneMatch(m -> m instanceof CompactionMiddleware || m instanceof ToolResultEvictionMiddleware),
                    sub.getName() + " 不得挂载默认摘要压缩与本地落盘驱逐中间件");
            Set<String> names = sub.getToolkit().getToolNames();
            for (String tool : forbidden) {
                assertFalse(names.contains(tool), sub.getName() + " 不应包含工具: " + tool);
            }
        }
        HarnessAgent bookingAgent = harnessAgents.getLast();
        var bookingDenyRules = bookingAgent.getDelegate()
                .getAgentState("1", "s-book")
                .getPermissionContext()
                .getDenyRules();
        assertTrue(bookingDenyRules.containsKey("web_fetch"));
        assertTrue(bookingDenyRules.containsKey("web_search"));
    }

    @Test
    @DisplayName("consultAgent 通过构造注入挂载 SessionWorkStateMiddleware 并只读注入黑板")
    void consultSubagent_mountsSessionWorkStateMiddlewareInReadOnlyMode() {
        SessionWorkStateStore workStateStore = mock(SessionWorkStateStore.class);
        when(workStateStore.load("sess-consult")).thenReturn(SessionWorkState.fromMap(Map.of(
                "order_no", "TRV-999", "origin_city", "北京", "dest_city", "深圳", "start_date", "2026-12-25")));

        java.util.concurrent.atomic.AtomicReference<List<Msg>> capturedMsgs = new java.util.concurrent.atomic.AtomicReference<>();
        Model consultModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                capturedMsgs.set(messages);
                return Flux.just(ChatResponse.builder()
                        .id("c-1")
                        .content(List.of(TextBlock.builder().text("深圳住宿上限 700 元/晚").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-consult";
            }
        };

        SubAgentConfig config = new SubAgentConfig(
                consultModel,
                new InMemoryAgentStateStore(),
                new TravelOrderGuardMiddleware(),
                null, null, null,
                List.of(), null,
                new PromptInjectionGuardMiddleware(),
                null,
                new SessionWorkStateMiddleware(workStateStore));

        ReActAgent consultAgent = assertInstanceOf(ReActAgent.class,
                config.infoSubAgent(new TravelPolicyTools(config.defaultTravelPolicyProvider()))
                        .factory().apply("s-consult"));
        RuntimeContext rc = RuntimeContext.builder()
                .userId("1").sessionId("s-consult")
                .put(ChatTurnContext.class, new ChatTurnContext(1L, "sess-consult"))
                .build();

        Msg reply = consultAgent.call(
                List.of(Msg.builder().role(MsgRole.USER).textContent("住宿标准是多少").build()), rc).block();
        assertNotNull(reply);
        assertTrue(capturedMsgs.get().stream().anyMatch(m ->
                m.getTextContent() != null
                        && m.getTextContent().contains("<session_working_state>")
                        && m.getTextContent().contains("dest_city: 深圳")));
        verify(workStateStore, never()).merge(anyString(), anyMap());
        verify(workStateStore, never()).clearOngoingTasks(anyString());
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
