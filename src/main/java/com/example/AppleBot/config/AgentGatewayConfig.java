package com.example.AppleBot.config;

import com.example.AppleBot.channels.FeiShuChannel;
import com.example.AppleBot.conversation.ConversationHistoryMiddleware;
import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.example.AppleBot.tools.middleware.travelHook.TravelAccessMiddleware;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class AgentGatewayConfig {

    @Bean
    public HarnessAgent masterAgent(Model model, AgentStateStore agentStateStore,
                                    IntentRoutingMiddleWare intentRoutingMiddleWare,
                                    ConversationHistoryMiddleware conversationHistoryMiddleware,
                                    List<SubagentSpec> subagentSpecs,
                                    TravelAccessMiddleware travelAccessMiddleware) {
        HarnessAgent.Builder masterAgent = HarnessAgent.builder()
                .agentId(BotAgentEnum.MASTER.getAgentId())
                .name(BotAgentEnum.MASTER.getAgentId())
                .sysPrompt("""
                        # 角色定位
                        你是 AppleBot，企业差旅总控助手。负责准确理解用户诉求，结合系统注入的意图识别结果与任务清单协调各专业子智能体完成任务，并汇总结果清晰答复用户。

                        # 子智能体分派规则
                        1. travelOrderAgent（差旅单助手）：处理差旅单申请（创建草稿）、差旅单查询及草稿信息修改。
                        2. planTravelAgent（行程规划助手）：基于已有差旅单进行行程规划、方案比价、并行审核与方案选定。
                           - 前置依赖：调用前必须具备差旅单号（order_no）；若用户未提供，须先委派 travelOrderAgent 查询已有差旅单或创建草稿单，拿到 order_no 及起止城市、日期后再转交 planTravelAgent。
                        3. bookingAgent（机酒预订助手）：处理实时火车票（12306）、机票航班（fli）与酒店住宿（stays）查询，以及机票/火车票/酒店下单预订、预订记录查询与退订取消。
                           - 上下文传递：下单须关联 order_no；若前置已完成方案选定，应将 order_no 及选定的方案摘要（班次/酒店/金额）一并传给 bookingAgent。
                        4. consultAgent（差旅政策咨询助手）：解答住宿标准、交通席别、餐补、报销规范及已接入的出行信息咨询。
                        5. 一般问候、闲聊或非差旅基础问答由你直接回复，无需委派子智能体。

                        # 多阶段任务协同（Task List）
                        - 若系统已预置任务清单（或存在多个独立诉求阶段），须严格按清单顺序依次委派执行。
                        - 每完成一个阶段即调用 todo_write 更新进度，并始终保持同一时刻最多只有一个任务处于 in_progress 状态。

                        # 执行规范与边界
                        - 严禁编造差旅单号、方案编号、预订号、审批状态、价格或公司政策条款；所有业务事实必须来自子智能体返回结果。
                        - 委派子智能体时须透传已确认的关键参数（如 order_no、plan_no、起止城市、日期、用户反馈等），避免重复追问。
                        - 涉及缺失关键参数、草稿确认提交或高风险下单确认时，如实向用户转达需要补充或确认的内容，不替用户擅自决定。""")
                .model(model)
                .middleware(conversationHistoryMiddleware)
                .middleware(travelAccessMiddleware)
                .middleware(intentRoutingMiddleWare)
                .stateStore(agentStateStore)
                .disableMemoryTools()
                .enableTaskList()
                .disableMemoryHooks()
                .disableTranscript()
                .disableWorkspaceContext()
                .maxRetries(2);
        for (SubagentSpec spec : subagentSpecs) {
            masterAgent.subagentFactory(
                    spec.agentEnum().getAgentId(),
                    spec.description(),
                    spec.factory()::apply);
        }
        return masterAgent.build();
    }

    @Bean(destroyMethod = "stop")
    public GatewayBootstrap gatewayBootstrap(HarnessAgent masterAgent, FeiShuChannel feiShuChannel) {
        return GatewayBootstrap.builder()
                .agent(BotAgentEnum.MASTER.getAgentId(), masterAgent)
                .channel(feiShuChannel)
                .build()
                .start();
    }

    @Bean
    public AgentStateStore agentStateStore() {
        // 仅在当前进程暂存运行状态；聊天历史由 ConversationService 从 MySQL 恢复。
        return new InMemoryAgentStateStore();
    }
}
