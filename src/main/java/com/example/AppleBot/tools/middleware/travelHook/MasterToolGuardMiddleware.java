package com.example.AppleBot.tools.middleware.travelHook;


import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 主控工具白名单与子智能体分派守卫，拦截越权工具及未声明子智能体（如 general-purpose）。
 */
public class MasterToolGuardMiddleware implements MiddlewareBase {
    private static final String AGENT_SPAWN = "agent_spawn";
    private static final String PARAM_AGENT_ID = "agent_id";

    private final Set<String> allowedTools;
    private final Set<String> allowedSubagentIds;

    public MasterToolGuardMiddleware(Set<String> allowedTools,
                                     Set<String> allowedSubagentIds) {
        this.allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
        this.allowedSubagentIds = allowedSubagentIds == null ? Set.of() : Set.copyOf(allowedSubagentIds);
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx,
                                     ActingInput input, Function<ActingInput, Flux<AgentEvent>> next) {
        if (input == null || input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }
        List<ToolUseBlock> allowedCalls = new ArrayList<>(input.toolCalls().size());
        List<Flux<AgentEvent>> rejections = new ArrayList<>();
        for (ToolUseBlock call : input.toolCalls()) {
            String reason = findRejectionReason(call);
            if (reason != null) {
                rejections.add(TravelOrderGuardMiddleware.rejectToolCall(agent, ctx, call, reason));
            } else {
                allowedCalls.add(call);
            }
        }
        if (rejections.isEmpty()) {
            return next.apply(input);
        }
        Flux<AgentEvent> rejectFlux = Flux.concat(rejections);
        return allowedCalls.isEmpty()
                ? rejectFlux
                : rejectFlux.concatWith(Flux.defer(() -> next.apply(new ActingInput(allowedCalls))));
    }

    private String findRejectionReason(ToolUseBlock call) {
        String name = call == null ? null : call.getName();
        if (name == null || !allowedTools.contains(name)) {
            return "主控未授权调用工具：" + name;
        }
        if (AGENT_SPAWN.equals(name)) {
            Object rawAgentId = call.getInput() == null ? null : call.getInput().get(PARAM_AGENT_ID);
            String targetId = rawAgentId == null ? "" : String.valueOf(rawAgentId).trim();
            if (!allowedSubagentIds.contains(targetId)) {
                return "禁止派发未授权子智能体（" + targetId + "），仅允许：" + allowedSubagentIds;
            }
        }
        return null;
    }
}
