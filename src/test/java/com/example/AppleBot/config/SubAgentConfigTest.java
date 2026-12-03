package com.example.AppleBot.config;

import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.tools.TravelBookingTools;
import com.example.AppleBot.tools.TravelPolicyTools;
import com.example.AppleBot.tools.middleware.travelHook.TravelOrderGuardMiddleware;
import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
