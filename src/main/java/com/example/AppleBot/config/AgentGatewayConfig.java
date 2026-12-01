package com.example.AppleBot.config;

import com.example.AppleBot.channels.FeiShuChannel;
import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.BotAgentEnum;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.example.AppleBot.tools.middleware.travelHook.TravelAccessMiddleware;
import com.example.AppleBot.tools.middleware.travelHook.TravelAccessService;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.mysql.state.MysqlAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.List;

@Configuration
public class AgentGatewayConfig {

    @Bean
    public HarnessAgent masterAgent(Model model, AgentStateStore agentStateStore,
                                    IntentRoutingMiddleWare intentRoutingMiddleWare,
                                    List<SubagentSpec> subagentSpecs,
                                    TravelAccessMiddleware travelAccessMiddleware) {
        HarnessAgent.Builder masterAgent = HarnessAgent.builder()
                .agentId(BotAgentEnum.MASTER.getAgentId())
                .name(BotAgentEnum.MASTER.getAgentId())
                .sysPrompt("你的名字叫AppleBot，你是总控助手，负责理解需求并分派给合适子智能体，" +
                        "汇总结果回答用户。涉及差旅单申请或查询时，优先委派给 travelOrderAgent。")
                .model(model)
                .middleware(travelAccessMiddleware)
                .middleware(intentRoutingMiddleWare)
                .stateStore(agentStateStore)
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
    public AgentStateStore agentStateStore(DataSource dataSource) {
        return new MysqlAgentStateStore(dataSource , "apple_bot",
                "agentscope_sessions",false);
    }

}
