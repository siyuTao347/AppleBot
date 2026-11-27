package com.example.AppleBot;


import io.agentscope.core.message.Msg;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.DmScope;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class GetOfferSspApplicationTests {

    @Resource
    private GatewayBootstrap gatewayBootstrap;

    @Test
    void contextLoads() {
        ChannelConfig cfg =
                ChannelConfig.builder(ChatUiChannel.CHANNEL_ID)
                        .dmScope(DmScope.PER_PEER)
                        .build();
        ChatUiChannel chat =
                gatewayBootstrap.chatUiChannel(cfg);

        Msg r1 = chat.send("u1",
                "我叫小明，记住这个名字").block();
        Msg r2 = chat.send("u1", "我叫什么？").block();
        System.out.println("Reply1: " +
                r1.getTextContent());
        System.out.println("Reply2: " +
                r2.getTextContent());
    }

}
