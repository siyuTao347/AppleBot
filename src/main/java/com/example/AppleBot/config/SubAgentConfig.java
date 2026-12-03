package com.example.AppleBot.config;

import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.tools.ItineraryPlanTools;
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

    @Bean
    public SubagentSpec itineraryPlanSubAgent(ItineraryPlanTools itineraryPlanTools) {
        return new SubagentSpec(
                BotAgentEnum.PLAN_TRAVEL,
                "负责基于已有差旅单进行行程规划、方案比价、并行审核及最终方案选定",
                sessionId -> baseSubagentBuilder(
                        BotAgentEnum.PLAN_TRAVEL,
                        "你是差旅行程规划助手，负责基于已有差旅单制定并审核出行方案。"
                                + "1. 先核对传入的差旅单号 order_no；若缺少 order_no，先提示补齐或查出差旅单。"
                                + "2. 根据差旅天数设计 1～2 套差异化方案（需包含交通方式、多日住宿安排，预估总费用不超过 1200 元/天），调用 save_itinerary_plan_tool 落库。"
                                + "3. 拿到 planNo 后调用 review_itinerary_tool 执行并行审核；若返回 REJECTED，按审核意见调整方案后最多重新保存并重审一轮。"
                                + "4. 仅将审核状态为 PASSED 的方案清晰汇总给主控助手；用户确认选定后，调用 select_itinerary_plan_tool 锁定最终方案。",
                        itineraryPlanTools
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
