package com.example.AppleBot.config;

import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.BotAgentEnum;
import com.example.AppleBot.tools.TravelOrderTools;
import com.example.AppleBot.tools.middleware.travelHook.TravelOrderGuardMiddleware;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@RequiredArgsConstructor
public class SubAgentConfig {
    private final Model model;
    private final AgentStateStore agentStateStore;
    private final TravelOrderGuardMiddleware travelOrderGuardMiddleware;
    @Bean
    public SubagentSpec travelOrderSubAgent(TravelOrderTools travelOrderTools) {
        return new SubagentSpec(
                BotAgentEnum.ITINERARY_MANAGE,
                "负责差旅单申请、查询、修改与取消",
                sessionId -> baseSubagentBuilder(
                        BotAgentEnum.ITINERARY_MANAGE,
                        "你是差旅单管理助手，负责差旅单的申请、修改草稿和查询。"
                                + "调用 apply_trip_tool 创建草稿单后系统会自动发送确认卡片给用户；"
                                + "若用户反馈草稿信息有误需要修改，请调用 update_trip_tool 原地修改该草稿单，不要重复新建。",
                        travelOrderTools
                ).middleware(travelOrderGuardMiddleware).build());
    }
    private HarnessAgent.Builder baseSubagentBuilder(BotAgentEnum agentEnum,
                                                     String sysPrompt, Object... tools) {
        Toolkit toolkit = new Toolkit();
        for (Object tool : tools) {
            toolkit.registerTool(tool);
        }
        return HarnessAgent.builder()
                .agentId(agentEnum.getAgentId())
                .name(agentEnum.getAgentId())
                .sysPrompt(sysPrompt)
                .model(model)
                .toolkit(toolkit)
                .stateStore(agentStateStore)
                .maxRetries(2)
                .disableShellTool()
                .disableFilesystemTools()
                .disableSubagents()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableWorkspaceContext()
                .disableTranscript();
    }

}
