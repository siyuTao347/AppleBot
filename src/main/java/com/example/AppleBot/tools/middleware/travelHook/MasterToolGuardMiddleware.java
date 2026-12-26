package com.example.AppleBot.tools.middleware.travelHook;


import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.ToolContextState;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 主控工具白名单与子智能体分派守卫：
 * 1. 拦截越权工具及未声明子智能体（如 general-purpose）；
 * 2. 基于持久化在 RedisAgentStateStore 的 spawnRegistry，尚无活跃子智能体时隐藏 agent_send/agent_list，
 *    并在调用 agent_send 时校验真实句柄，消除乱猜 agent_key/label 的无效往返；
 * 3. 禁止主控用 ask_user(confirm) 替代 bookingAgent 的框架级资金/退订确认卡；
 * 4. 强制同步委派子智能体（CTX_FORCE_SYNC），防止 timeout_seconds=0 或慢查询转异步导致草稿卡与 HITL 确认卡丢失。
 */
public class MasterToolGuardMiddleware implements MiddlewareBase {
    private static final int DEFAULT_FORCE_SYNC_TIMEOUT_SECONDS = 120;
    private static final String AGENT_SPAWN = "agent_spawn";
    private static final String AGENT_SEND = "agent_send";
    private static final String AGENT_LIST = "agent_list";
    private static final String ASK_USER = "ask_user";
    private static final String PARAM_AGENT_ID = "agent_id";
    private static final String PARAM_AGENT_KEY = "agent_key";
    private static final String PARAM_LABEL = "label";
    private static final String PARAM_UI_TYPE = "ui_type";
    private static final String PARAM_QUESTION = "question";
    private static final Pattern BOOKING_CONFIRM_PATTERN = Pattern.compile(
            "预订|下单|出票|订房|退订|退票|退房|退掉|取消.*?(?:预订|订单|酒店|机票|车票|BKG-)|BKG-",
            Pattern.CASE_INSENSITIVE);

    private final Set<String> allowedTools;
    private final Set<String> allowedSubagentIds;

    public MasterToolGuardMiddleware(Set<String> allowedTools,
                                     Set<String> allowedSubagentIds) {
        this.allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
        this.allowedSubagentIds = allowedSubagentIds == null ? Set.of() : Set.copyOf(allowedSubagentIds);
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx,
                                    AgentInput input, Function<AgentInput, Flux<AgentEvent>> next) {
        if (ctx != null) {
            if (ctx.get(AgentSpawnTool.CTX_FORCE_SYNC) == null) {
                ctx.put(AgentSpawnTool.CTX_FORCE_SYNC, Boolean.TRUE);
            }
            if (ctx.get(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS) == null) {
                ctx.put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, DEFAULT_FORCE_SYNC_TIMEOUT_SECONDS);
            }
        }
        return next.apply(input);
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx,
                                        ReasoningInput input, Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (input == null || input.tools() == null || input.tools().isEmpty()) {
            return next.apply(input);
        }
        AgentState state = resolveState(agent, ctx);
        if (state == null || !spawnRegistry(state).isEmpty()) {
            return next.apply(input);
        }
        List<ToolSchema> filtered = input.tools().stream()
                .filter(tool -> tool != null
                        && !AGENT_SEND.equals(tool.getName())
                        && !AGENT_LIST.equals(tool.getName()))
                .toList();
        if (filtered.size() == input.tools().size()) {
            return next.apply(input);
        }
        return next.apply(new ReasoningInput(input.messages(), filtered, input.options()));
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx,
                                     ActingInput input, Function<ActingInput, Flux<AgentEvent>> next) {
        if (input == null || input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }
        AgentState state = resolveState(agent, ctx);
        List<ToolUseBlock> allowedCalls = new ArrayList<>(input.toolCalls().size());
        List<Flux<AgentEvent>> rejections = new ArrayList<>();
        for (ToolUseBlock call : input.toolCalls()) {
            String reason = findRejectionReason(state, call);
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

    private String findRejectionReason(AgentState state, ToolUseBlock call) {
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
            return null;
        }
        if (AGENT_SEND.equals(name)) {
            return validateAgentSend(state, call.getInput());
        }
        if (ASK_USER.equals(name)) {
            return validateAskUser(call.getInput());
        }
        return null;
    }

    private String validateAskUser(Map<String, Object> args) {
        String uiType = readTrimmed(args, PARAM_UI_TYPE);
        if (!"confirm".equalsIgnoreCase(uiType)) {
            return null;
        }
        String question = readTrimmed(args, PARAM_QUESTION);
        if (!question.isEmpty() && BOOKING_CONFIRM_PATTERN.matcher(question).find()) {
            return "下单与退订确认必须由 bookingAgent 调用 book_travel_tool 或 cancel_booking_tool 触发框架级权限确认卡，主控严禁使用 ask_user(confirm) 预确认。请直接委派 bookingAgent 执行。";
        }
        return null;
    }

    private String validateAgentSend(AgentState state, Map<String, Object> args) {
        String key = readTrimmed(args, PARAM_AGENT_KEY);
        String label = readTrimmed(args, PARAM_LABEL);
        boolean hasKey = !key.isEmpty();
        boolean hasLabel = !label.isEmpty();
        if (hasKey && hasLabel) {
            return "agent_send 不可同时传入 agent_key 与 label，请仅传其一。";
        }
        if (!hasKey && !hasLabel) {
            return "agent_send 必须传入有效的 agent_key 或 label；若尚未创建子智能体，请直接调用 agent_spawn。";
        }
        if (state == null) {
            return null;
        }
        Map<String, ToolContextState.SpawnEntry> registry = spawnRegistry(state);
        if (registry.isEmpty()) {
            return "当前会话尚无活跃子智能体，请直接调用 agent_spawn(agent_id=...)，无需调用 agent_send 或 agent_list。";
        }
        if (hasKey && !registry.containsKey(key)) {
            return "未知 agent_key：" + key + "。当前活跃句柄：" + describeRegistry(registry)
                    + "；如需调用其他子智能体请直接调用 agent_spawn。";
        }
        if (hasLabel && registry.values().stream().noneMatch(e -> e != null && label.equalsIgnoreCase(e.label()))) {
            return "未知 label：" + label + "。当前活跃句柄：" + describeRegistry(registry)
                    + "；如需调用其他子智能体请直接调用 agent_spawn。";
        }
        return null;
    }

    private static AgentState resolveState(Agent agent, RuntimeContext ctx) {
        if (ctx == null || agent == null) {
            return null;
        }
        try {
            return RuntimeContext.resolveAgentState(ctx, agent);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Map<String, ToolContextState.SpawnEntry> spawnRegistry(AgentState state) {
        if (state == null || state.getToolContext() == null || state.getToolContext().getSpawnRegistry() == null) {
            return Map.of();
        }
        return state.getToolContext().getSpawnRegistry();
    }

    private static String readTrimmed(Map<String, Object> args, String key) {
        if (args == null) {
            return "";
        }
        Object raw = args.get(key);
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    private static String describeRegistry(Map<String, ToolContextState.SpawnEntry> registry) {
        return registry.values().stream()
                .filter(e -> e != null && e.key() != null)
                .map(e -> e.key() + "(" + e.agentId()
                        + (e.label() != null && !e.label().isBlank() ? ", label=" + e.label() : "") + ")")
                .collect(Collectors.joining(", "));
    }
}
