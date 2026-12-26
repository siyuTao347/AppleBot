package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.ToolContextState;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MasterToolGuardMiddlewareTest {

    private final MasterToolGuardMiddleware guard = new MasterToolGuardMiddleware(
            Set.of("agent_spawn", "agent_send", "agent_list", "todo_write", "ask_user"),
            Set.of("travelOrderAgent", "bookingAgent", "planTravelAgent", "consultAgent"));

    @Test
    @DisplayName("尚无活跃子智能体时隐藏 agent_send 与 agent_list；spawn 后恢复暴露")
    void onReasoning_hidesAgentSendAndListUntilSubagentSpawned() {
        Agent agent = mockAgent();
        AgentState state = AgentState.builder().userId("1").sessionId("gw-s1").build();
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("gw-s1").build();
        ctx.setAgentState(state);

        List<ToolSchema> allTools = List.of(
                ToolSchema.builder().name("agent_spawn").description("spawn").build(),
                ToolSchema.builder().name("agent_send").description("send").build(),
                ToolSchema.builder().name("agent_list").description("list").build(),
                ToolSchema.builder().name("todo_write").description("todo").build());

        AtomicReference<List<String>> beforeSpawn = new AtomicReference<>();
        guard.onReasoning(agent, ctx,
                new ReasoningInput(List.of(), allTools, GenerateOptions.builder().build()),
                in -> {
                    beforeSpawn.set(in.tools().stream().map(ToolSchema::getName).toList());
                    return Flux.empty();
                }).blockLast();
        assertEquals(List.of("agent_spawn", "todo_write"), beforeSpawn.get());

        // 模拟 agent_spawn 持久化句柄到 RedisAgentStateStore 的 ToolContextState
        state.getToolContext().putSpawnEntry("agent:travelOrderAgent:abc-1", new ToolContextState.SpawnEntry(
                "agent:travelOrderAgent:abc-1", "travelOrderAgent", "sub-1", "order", 1));

        AtomicReference<List<String>> afterSpawn = new AtomicReference<>();
        guard.onReasoning(agent, ctx,
                new ReasoningInput(List.of(), allTools, GenerateOptions.builder().build()),
                in -> {
                    afterSpawn.set(in.tools().stream().map(ToolSchema::getName).toList());
                    return Flux.empty();
                }).blockLast();
        assertEquals(List.of("agent_spawn", "agent_send", "agent_list", "todo_write"), afterSpawn.get());
    }

    @Test
    @DisplayName("拦截乱猜句柄/同时传 agent_key 与 label 的 agent_send，放行已注册真实句柄")
    void onActing_validatesAgentSendAgainstSpawnRegistry() {
        Agent agent = mockAgent();
        AgentState state = AgentState.builder().userId("1").sessionId("gw-s1").build();
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("gw-s1").build();
        ctx.setAgentState(state);

        // 1. 尚无活跃子智能体时拦截
        String emptyMsg = collectRejection(agent, ctx,
                new ToolUseBlock("c1", "agent_send", Map.of("agent_key", "agent:consultAgent:latest", "message", "hi"), null, null));
        assertTrue(emptyMsg.contains("agent_spawn"));

        // 注册真实句柄后测试各种场景
        state.getToolContext().putSpawnEntry("agent:consultAgent:real-1", new ToolContextState.SpawnEntry(
                "agent:consultAgent:real-1", "consultAgent", "sub-2", "consult", 1));

        // 2. 同时传 agent_key 和 label 拦截
        String bothMsg = collectRejection(agent, ctx,
                new ToolUseBlock("c2", "agent_send", Map.of(
                        "agent_key", "agent:consultAgent:real-1", "label", "consult", "message", "hi"), null, null));
        assertTrue(bothMsg.contains("不可同时传入"));

        // 3. 未知 agent_key 拦截并回显真实活跃句柄
        String fakeKeyMsg = collectRejection(agent, ctx,
                new ToolUseBlock("c3", "agent_send", Map.of("agent_key", "agent:consultAgent:latest", "message", "hi"), null, null));
        assertTrue(fakeKeyMsg.contains("agent:consultAgent:real-1"));

        // 4. 真实 agent_key 与真实 label 均放行
        List<String> forwarded = new ArrayList<>();
        guard.onActing(agent, ctx, new ActingInput(List.of(
                new ToolUseBlock("c4", "agent_send", Map.of("agent_key", "agent:consultAgent:real-1", "message", "hi"), null, null),
                new ToolUseBlock("c5", "agent_send", Map.of("label", "consult", "message", "hi"), null, null))),
                in -> {
                    in.toolCalls().forEach(tc -> forwarded.add(tc.getId()));
                    return Flux.empty();
                }).blockLast();
        assertEquals(List.of("c4", "c5"), forwarded);
        assertFalse(forwarded.isEmpty());
    }

    @Test
    @DisplayName("禁止主控用 ask_user(confirm) 替代下单/退订权限确认卡，放行常规补参/选择卡片")
    void onActing_blocksBookingConfirmAskUserButAllowsNormalClarification() {
        Agent agent = mockAgent();
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("gw-s1").build();
        ctx.setAgentState(AgentState.builder().userId("1").sessionId("gw-s1").build());

        String blockedCancel = collectRejection(agent, ctx, new ToolUseBlock(
                "u1", "ask_user",
                Map.of("ui_type", "confirm", "question", "是否确认仅取消酒店预订 BKG-20270228-00000002？"),
                null, null));
        assertTrue(blockedCancel.contains("bookingAgent"));

        String blockedBook = collectRejection(agent, ctx, new ToolUseBlock(
                "u2", "ask_user",
                Map.of("ui_type", "confirm", "question", "是否确认下单 G101 二等座 500 元？"),
                null, null));
        assertTrue(blockedBook.contains("book_travel_tool"));

        List<String> forwarded = new ArrayList<>();
        guard.onActing(agent, ctx, new ActingInput(List.of(
                new ToolUseBlock("u3", "ask_user",
                        Map.of("ui_type", "text", "question", "请提供预订关联的差旅单号"), null, null),
                new ToolUseBlock("u4", "ask_user",
                        Map.of("ui_type", "confirm", "question", "是否清空历史个人偏好？"), null, null))),
                in -> {
                    in.toolCalls().forEach(tc -> forwarded.add(tc.getId()));
                    return Flux.empty();
                }).blockLast();
        assertEquals(List.of("u3", "u4"), forwarded);
    }

    @Test
    @DisplayName("onAgent 自动注入强制同步子智能体委派标记，防止异步丢失草稿卡与 HITL 确认卡")
    void onAgent_enablesForceSyncDelegationWithoutOverridingExplicitSettings() {
        Agent agent = mockAgent();
        RuntimeContext defaultCtx = RuntimeContext.builder().userId("1").sessionId("gw-s1").build();
        guard.onAgent(agent, defaultCtx, new AgentInput(List.of()), in -> Flux.empty()).blockLast();
        assertEquals(Boolean.TRUE, defaultCtx.get(AgentSpawnTool.CTX_FORCE_SYNC, Boolean.class));
        assertEquals(120, defaultCtx.get(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, Integer.class));

        RuntimeContext customCtx = RuntimeContext.builder().userId("1").sessionId("gw-s1")
                .put(AgentSpawnTool.CTX_FORCE_SYNC, Boolean.FALSE)
                .put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, 45)
                .build();
        guard.onAgent(agent, customCtx, new AgentInput(List.of()), in -> Flux.empty()).blockLast();
        assertEquals(Boolean.FALSE, customCtx.get(AgentSpawnTool.CTX_FORCE_SYNC, Boolean.class));
        assertEquals(45, customCtx.get(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, Integer.class));
    }

    private String collectRejection(Agent agent, RuntimeContext ctx, ToolUseBlock call) {
        StringBuilder sb = new StringBuilder();
        List<AgentEvent> events = guard.onActing(agent, ctx, new ActingInput(List.of(call)),
                in -> Flux.error(new AssertionError("不应放行非法调用"))).collectList().block();
        if (events != null) {
            for (AgentEvent event : events) {
                if (event instanceof ToolResultTextDeltaEvent delta && delta.getDelta() != null) {
                    sb.append(delta.getDelta());
                }
            }
        }
        return sb.toString();
    }

    private static Agent mockAgent() {
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("masterAgent");
        return agent;
    }
}
