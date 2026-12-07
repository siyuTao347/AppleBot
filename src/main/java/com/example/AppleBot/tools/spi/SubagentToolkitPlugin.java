package com.example.AppleBot.tools.spi;

import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import io.agentscope.core.tool.Toolkit;

/**
 * 子智能体工具包扩展插件，用于后续灵活挂载额外 Java 工具或 MCP 客户端（如天气、签证、商旅 CLI）。
 */
public interface SubagentToolkitPlugin {

    BotAgentEnum targetAgent();
    void configure(Toolkit toolkit);

}
