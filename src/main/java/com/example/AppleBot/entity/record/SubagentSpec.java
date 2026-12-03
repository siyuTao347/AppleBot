package com.example.AppleBot.entity.record;

import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import io.agentscope.core.agent.Agent;

import java.util.function.Function;

public record SubagentSpec(
        BotAgentEnum agentEnum,
        String description,
        Function<String, Agent> factory) {
}
