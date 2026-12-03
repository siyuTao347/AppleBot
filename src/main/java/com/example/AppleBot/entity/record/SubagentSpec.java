package com.example.AppleBot.entity.record;

import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import io.agentscope.harness.agent.HarnessAgent;

import java.util.function.Function;

public record SubagentSpec(
        BotAgentEnum agentEnum,
        String description,
        Function<String, HarnessAgent> factory) {
}
