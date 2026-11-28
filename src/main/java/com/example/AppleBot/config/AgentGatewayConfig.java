package com.example.AppleBot.config;

import com.example.AppleBot.channels.FeiShuChannel;
import com.example.AppleBot.enums.BotAgentEnum;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.mysql.state.MysqlAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

@Configuration
public class AgentGatewayConfig {

    @Bean
    public HarnessAgent masterAgent(Model model,AgentStateStore agentStateStore) {
        return HarnessAgent.builder()
                .agentId(BotAgentEnum.MASTER.getAgentId())
                .name(BotAgentEnum.MASTER.getAgentId())
                .sysPrompt("你是AppleBot，一个简洁、准确、友好的智能助手。由Apple-yu开发")
                .model(model)
                .stateStore(agentStateStore)
                .maxRetries(2)
                .build();
    }
    @Bean(destroyMethod = "stop")
    public GatewayBootstrap gatewayBootstrap(HarnessAgent masterAgent, FeiShuChannel feiShuChannel) {
        GatewayBootstrap bootstrap = GatewayBootstrap.builder()
                .agent(BotAgentEnum.MASTER.getAgentId(), masterAgent)
                .channel(feiShuChannel)
                .build();
        bootstrap.gateway().registerAgent(BotAgentEnum.MASTER.getAgentId(),masterAgent);
        return bootstrap.start();
    }

    @Bean
    public AgentStateStore agentStateStore(DataSource dataSource) {
        return new MysqlAgentStateStore(dataSource , "apple_bot",
                "agentscope_sessions",false);
    }

}
