package com.example.AppleBot.conversation;

import com.example.AppleBot.config.ConversationProperties;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.mapper.ChatSessionMapper;
import com.example.AppleBot.mapper.ChatTurnMapper;
import com.example.AppleBot.tools.HistoryRecallTools;
import com.example.AppleBot.service.ConversationService;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.Task;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConversationHistoryMiddlewareTest {
    private final ConversationService service = mock(ConversationService.class);
    private final InMemoryAgentStateStore store = new InMemoryAgentStateStore();
    private final ConversationHistoryMiddleware middleware = new ConversationHistoryMiddleware(service, store);

    @Test
    void preservesWarmTaskAndToolStateAcrossTurnsAndFallsBackToDbOnColdStart() {
        when(service.loadSessionWindow(1L, "s1")).thenReturn(
                new ConversationService.SessionWindow("此前已确定去上海出差", List.of(turn("旧问题", "旧回答"))));
        when(service.loadSessionWindow(1L, "s2")).thenReturn(
                new ConversationService.SessionWindow(null, List.of()));
        when(service.loadSessionWindow(2L, "s1")).thenReturn(
                new ConversationService.SessionWindow(null, List.of(turn("另一个用户的问题", "另一个用户的回答"))));
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("offline-test");
        List<List<String>> seen = new ArrayList<>();
        when(model.stream(anyList(), anyList(), any())).thenAnswer(call -> {
            List<Msg> messages = call.getArgument(0);
            seen.add(messages.stream()
                    .filter(msg -> msg.getRole() != MsgRole.SYSTEM)
                    .map(Msg::getTextContent)
                    .toList());
            return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder().text("本轮回答").build())).build());
        });

        var agent = ReActAgent.builder().name("master").model(model).stateStore(store).middleware(middleware).build();
        // 预先写入带 TaskList 与工具结果的 Redis 热态，模拟上一轮未完成的任务与业务单号上下文。
        AgentState warmState = AgentState.builder()
                .userId("1")
                .sessionId("gw-s1")
                .context(List.of(
                        message("第一轮问题"),
                        Msg.builder().role(MsgRole.TOOL)
                                .content(new ToolResultBlock("t1", "agent_spawn",
                                        List.of(TextBlock.builder().text("order_no=TRV-1001").build())))
                                .build(),
                        Msg.builder().role(MsgRole.ASSISTANT).textContent("已创建差旅单").build()))
                .build();
        warmState.getTasksContext().tasksMutable().add(Task.builder()
                .id("task-1")
                .subject("规划行程")
                .description("基于 TRV-1001 规划")
                .state(Task.State.IN_PROGRESS)
                .build());
        store.save("1", "gw-s1", ConversationHistoryMiddleware.AGENT_STATE_KEY, warmState);

        agent.call(List.of(message("继续规划")), context(1L, "s1")).block(Duration.ofSeconds(5));
        agent.call(List.of(message("再次提问")), context(1L, "s1")).block(Duration.ofSeconds(5));
        agent.call(List.of(message("新会话问题")), context(1L, "s2")).block(Duration.ofSeconds(5));
        agent.call(List.of(message("第二位用户提问")), context(2L, "s1")).block(Duration.ofSeconds(5));

        // 命中热态时不回源拉取 chat_turn 原文，且完整保留前序工具结果、TaskList 与多轮渐进对话。
        verify(service, never()).loadSessionWindow(1L, "s1");
        assertTrue(seen.get(0).contains("第一轮问题"));
        assertTrue(seen.get(0).contains("已创建差旅单"));
        assertTrue(seen.get(0).contains("继续规划"));
        assertTrue(seen.get(1).contains("本轮回答"));
        assertTrue(seen.get(1).contains("再次提问"));
        AgentState persistedAfterTurn = store.get("1", "gw-s1",
                ConversationHistoryMiddleware.AGENT_STATE_KEY, AgentState.class).orElseThrow();
        assertEquals(1, persistedAfterTurn.getTasksContext().getTasks().size());
        assertEquals(Task.State.IN_PROGRESS, persistedAfterTurn.getTasksContext().getTasks().getFirst().getState());
        assertEquals(List.of("新会话问题"), seen.get(2));
        assertEquals(List.of("另一个用户的问题", "另一个用户的回答", "第二位用户提问"), seen.get(3));

        // 模拟进程重启或 Redis TTL 过期：空 store 时回源 MySQL 窗口恢复滚动摘要与近期原文。
        var freshStore = new InMemoryAgentStateStore();
        var restarted = ReActAgent.builder().name("restarted").model(model).stateStore(freshStore)
                .middleware(new ConversationHistoryMiddleware(service, freshStore)).build();
        restarted.call(List.of(message("重启后提问")), context(1L, "s1")).block(Duration.ofSeconds(5));
        verify(service, times(1)).loadSessionWindow(1L, "s1");
        List<String> restartedSeen = seen.getLast();
        assertEquals(4, restartedSeen.size());
        assertTrue(restartedSeen.get(0).contains("<untrusted_session_summary>"));
        assertTrue(restartedSeen.get(0).contains("此前已确定去上海出差"));
        assertEquals(List.of("旧问题", "旧回答", "重启后提问"), restartedSeen.subList(1, 4));
    }

    @Test
    void trimContextByUserTurns_preservesRecentTurnsWithoutSplittingToolPairs() {
        List<Msg> context = new ArrayList<>(List.of(
                message("u1"),
                Msg.builder().role(MsgRole.ASSISTANT).textContent("a1").build(),
                message("u2"),
                Msg.builder().role(MsgRole.ASSISTANT)
                        .content(new ToolUseBlock("c1", "agent_spawn", Map.of(), null)).build(),
                Msg.builder().role(MsgRole.TOOL)
                        .content(new ToolResultBlock("c1", "agent_spawn",
                                List.of(TextBlock.builder().text("plan_no=PLN-1").build())))
                        .build(),
                Msg.builder().role(MsgRole.ASSISTANT).textContent("a2").build(),
                message("u3"),
                Msg.builder().role(MsgRole.ASSISTANT).textContent("a3").build()
        ));

        ConversationProperties props = new ConversationProperties();
        props.setHistoryTurnLimit(2);
        var mw = new ConversationHistoryMiddleware(service, store, props);
        AgentState state = AgentState.builder().userId("1").sessionId("gw-trim").context(context).build();
        store.save("1", "gw-trim", ConversationHistoryMiddleware.AGENT_STATE_KEY, state);

        mw.onAgent(null, context(1L, "trim"), new AgentInput(List.of(message("u4"))), input -> {
            assertEquals(List.of("u4"), input.msgs().stream().map(Msg::getTextContent).toList());
            return Flux.empty();
        }).blockLast();

        AgentState trimmed = store.get("1", "gw-trim",
                ConversationHistoryMiddleware.AGENT_STATE_KEY, AgentState.class).orElseThrow();
        List<Msg> kept = trimmed.getContext();
        assertEquals("u2", kept.getFirst().getTextContent());
        assertEquals(6, kept.size(), "第 2 轮含完整 ASSISTANT(tool_use)/TOOL/ASSISTANT 链，不得切碎");
        assertTrue(kept.stream().anyMatch(m -> !m.getContentBlocks(ToolUseBlock.class).isEmpty()));
        assertTrue(kept.stream().anyMatch(m -> !m.getContentBlocks(ToolResultBlock.class).isEmpty()));
    }

    @Test
    void warmCache_avoidsWindowGapBeforeSummaryAndInjectsSummaryAfterAdvance() {
        ConversationProperties props = new ConversationProperties();
        props.setRecentWindowTurns(2);
        props.setSummaryTriggerTurns(4);
        var mw = new ConversationHistoryMiddleware(service, store, props);

        List<Msg> threeTurns = new ArrayList<>(List.of(
                message("u1"), Msg.builder().role(MsgRole.ASSISTANT).textContent("a1").build(),
                message("u2"), Msg.builder().role(MsgRole.ASSISTANT).textContent("a2").build(),
                message("u3"), Msg.builder().role(MsgRole.ASSISTANT).textContent("a3").build()));
        store.save("1", "gw-gap", ConversationHistoryMiddleware.AGENT_STATE_KEY,
                AgentState.builder().userId("1").sessionId("gw-gap").context(threeTurns).build());

        // 摘要尚未触发（unsummarizedTurns=3 < 4）：热态不得提前把 u1 裁掉造成记忆空窗
        when(service.loadSummaryState(1L, "gap"))
                .thenReturn(new ConversationService.SessionSummaryState(null, 3));
        RuntimeContext beforeCtx = context(1L, "gap");
        mw.onAgent(null, beforeCtx, new AgentInput(List.of(message("u4"))), input -> Flux.empty()).blockLast();
        AgentState keptBefore = store.get("1", "gw-gap",
                ConversationHistoryMiddleware.AGENT_STATE_KEY, AgentState.class).orElseThrow();
        assertEquals("u1", keptBefore.getContext().getFirst().getTextContent());
        assertNull(beforeCtx.get(ConversationHistoryMiddleware.RUNNING_SUMMARY_KEY));

        // 摘要推进后（unsummarizedTurns=2 且已有摘要）：热态按 2 轮裁剪，并在 onReasoning 注入摘要
        when(service.loadSummaryState(1L, "gap"))
                .thenReturn(new ConversationService.SessionSummaryState("第1轮摘要：出差上海", 2));
        RuntimeContext afterCtx = context(1L, "gap");
        mw.onAgent(null, afterCtx, new AgentInput(List.of(message("u5"))), input -> Flux.empty()).blockLast();
        AgentState trimmedAfter = store.get("1", "gw-gap",
                ConversationHistoryMiddleware.AGENT_STATE_KEY, AgentState.class).orElseThrow();
        assertEquals("u2", trimmedAfter.getContext().getFirst().getTextContent());

        List<Msg> reasoningMsgs = List.of(
                Msg.builder().role(MsgRole.SYSTEM).textContent("sys").build(),
                message("u2"),
                message("u5"));
        List<Msg> captured = new ArrayList<>();
        mw.onReasoning(null, afterCtx,
                new ReasoningInput(reasoningMsgs, List.of(), GenerateOptions.builder().build()),
                enriched -> {
                    captured.addAll(enriched.messages());
                    return Flux.empty();
                }).blockLast();
        assertEquals(4, captured.size());
        assertEquals(MsgRole.SYSTEM, captured.get(0).getRole());
        assertTrue(captured.get(1).getTextContent().contains("<untrusted_session_summary>"));
        assertTrue(captured.get(1).getTextContent().contains("第1轮摘要：出差上海"));
        assertEquals("u2", captured.get(2).getTextContent());
    }

    @Test
    void coldStart_hydratesWorkStateFromSessionWindow() {
        SessionWorkStateStore workStateStore = mock(SessionWorkStateStore.class);
        var mw = new ConversationHistoryMiddleware(service, store, new ConversationProperties(), workStateStore);
        String persistedJson = "{\"order_no\":\"TRV-777\",\"dest_city\":\"深圳\"}";
        when(service.loadSessionWindow(1L, "s-hydrate")).thenReturn(
                new ConversationService.SessionWindow("周五摘要", List.of(turn("q", "a")), persistedJson));

        mw.onAgent(null, context(1L, "s-hydrate"), new AgentInput(List.of(message("周一继续"))), input -> Flux.empty())
                .blockLast();

        verify(workStateStore).hydrateIfAbsent("s-hydrate", persistedJson);
    }

    @Test
    void routingSeesOnlyHistoryAndCurrentInputIsAddedExactlyOnce() {
        when(service.loadSessionWindow(1L, "s1")).thenReturn(
                new ConversationService.SessionWindow(null, List.of(turn("旧问题", "旧回答"))));
        RuntimeContext ctx = context(1L, "s1");
        middleware.onAgent(null, ctx, new AgentInput(List.of(message("新问题"))), input -> {
            assertEquals(List.of("旧问题", "旧回答"), ctx.getAgentState().getContext().stream().map(Msg::getTextContent).toList());
            assertEquals(List.of("旧问题", "旧回答", "新问题"), input.msgs().stream().map(Msg::getTextContent).toList());
            return Flux.empty();
        }).blockLast();
    }

    @Test
    void missingIdentityOrHistoryFailureNeverCallsAgent() {
        var input = new AgentInput(List.of(message("问题")));
        assertThrows(IllegalArgumentException.class, () -> middleware.onAgent(null, RuntimeContext.empty(), input,
                ignored -> { fail("不应继续执行"); return Flux.empty(); }).blockLast());
        RuntimeContext forged = RuntimeContext.builder().userId("2").sessionId("gw-s1")
                .put(ChatTurnContext.class, new ChatTurnContext(1L, "s1")).build();
        assertThrows(IllegalArgumentException.class, () -> middleware.onAgent(null, forged, input,
                ignored -> { fail("不应继续执行"); return Flux.empty(); }).blockLast());
        when(service.loadSessionWindow(1L, "s1")).thenThrow(new IllegalStateException("数据库不可用"));
        assertThrows(IllegalStateException.class, () -> middleware.onAgent(null, context(1L, "s1"), input,
                ignored -> { fail("不能静默丢弃历史继续调用"); return Flux.empty(); }).blockLast());
    }

    @Test
    void resumeRestoresReferencesWithoutReplayingHistoryOrTrimmingPendingTools() {
        var board = mock(SessionWorkStateStore.class);
        var mw = new ConversationHistoryMiddleware(service, store, new ConversationProperties(), board);
        RuntimeContext ctx = context(1L, "s1");
        when(service.loadSummaryState(1L, "s1")).thenReturn(new ConversationService.SessionSummaryState("S9 | 行程", 12, "{}"));
        var input = new AgentInput(List.of(Msg.builder().role(MsgRole.TOOL)
                .content(new ToolResultBlock("t1", "ask_user", List.of(TextBlock.builder().text("周五").build()))).build()));
        mw.onAgent(null, ctx, input, actual -> {
            assertSame(input, actual);
            return Flux.empty();
        }).blockLast();
        verify(service, never()).loadSessionWindow(any(), any());
        verify(board).hydrateIfAbsent("s1", "{}");
        assertEquals("S9 | 行程", ctx.get(ConversationHistoryMiddleware.RUNNING_SUMMARY_KEY));
    }

    @Test
    void pendingRecallUsesTurnWatermarkAndRetainsPagesWithoutChangingAgentState() {
        var ctx = context(1L, "s1");
        when(service.loadSessionWindow(1L, "s1")).thenReturn(new ConversationService.SessionWindow("S1", List.of(), null, 10L));
        middleware.onAgent(null, ctx, new AgentInput(List.of(message("之前呢"))), ignored -> Flux.empty()).blockLast();
        var turns = mock(ChatTurnMapper.class);
        var tools = new HistoryRecallTools(mock(ChatSessionMapper.class), turns);
        List<ChatTurn> rows = new ArrayList<>();
        for (long i = 11; i <= 19; i++) {
            var row = turn("问题" + i, "答");
            row.setId(i);
            rows.add(row);
        }
        when(turns.selectPendingTurns(1L, "s1", 10L, 480, 9)).thenReturn(rows);
        when(turns.selectPendingTurns(1L, "s1", 18L, 480, 9)).thenReturn(rows.subList(8, 9));
        assertTrue(tools.recallPendingHistory(ctx, 2L).contains("after_id=18"));
        var history = ctx.get(HistoryRecallTools.TurnHistory.class);
        assertTrue(history.text().contains("问题11"));
        assertFalse(history.text().contains("问题19"));
        tools.recallPendingHistory(ctx, 18L);
        assertTrue(history.text().contains("问题19"));
        assertTrue(history.text().contains("问题11"), "同轮翻下一页时应保留上一页内容，避免覆盖丢失中间页答案");
        assertTrue(ctx.getAgentState().getContext().isEmpty());
        var forged = RuntimeContext.builder().userId("2").sessionId("gw-s1")
                .put(ChatTurnContext.class, new ChatTurnContext(1L, "s1"))
                .put(HistoryRecallTools.TurnHistory.class, history).build();
        assertTrue(tools.recallPendingHistory(forged, null).contains("无法回查"));
        verify(turns).selectPendingTurns(1L, "s1", 10L, 480, 9);
        verify(turns).selectPendingTurns(1L, "s1", 18L, 480, 9);
        verifyNoMoreInteractions(turns);
    }

    @Test
    void coldStartPendingRecallStopsBeforeRecentWindowAndRetainsGapPages() {
        var recent = turn("近期13", "答13");
        recent.setId(13L);
        var ctx = context(1L, "s1");
        when(service.loadSessionWindow(1L, "s1"))
                .thenReturn(new ConversationService.SessionWindow(null, List.of(recent), null, 0L));
        middleware.onAgent(null, ctx, new AgentInput(List.of(message("北馆样机？"))), ignored -> Flux.empty()).blockLast();

        var turns = mock(ChatTurnMapper.class);
        var tools = new HistoryRecallTools(mock(ChatSessionMapper.class), turns);
        List<ChatTurn> firstBatch = new ArrayList<>();
        for (long i = 1; i <= 9; i++) {
            var row = turn("问题" + i, i == 9 ? "ZT-314" : "答" + i);
            row.setId(i);
            firstBatch.add(row);
        }
        List<ChatTurn> secondBatch = new ArrayList<>();
        for (long i = 9; i <= 12; i++) {
            var row = turn("问题" + i, i == 9 ? "ZT-314" : "答" + i);
            row.setId(i);
            secondBatch.add(row);
        }
        when(turns.selectPendingTurnsBefore(1L, "s1", 0L, 13L, 480, 9)).thenReturn(firstBatch);
        when(turns.selectPendingTurnsBefore(1L, "s1", 8L, 13L, 480, 9)).thenReturn(secondBatch);

        assertTrue(tools.recallPendingHistory(ctx, null).contains("after_id=8"));
        String lastPageReply = tools.recallPendingHistory(ctx, 8L);
        assertTrue(lastPageReply.contains("最后一页"));
        var history = ctx.get(HistoryRecallTools.TurnHistory.class);
        assertTrue(history.text().contains("问题1"));
        assertTrue(history.text().contains("ZT-314"));
        assertEquals("当前会话没有更多未摘要问答。", tools.recallPendingHistory(ctx, 12L));
        verify(turns).selectPendingTurnsBefore(1L, "s1", 0L, 13L, 480, 9);
        verify(turns).selectPendingTurnsBefore(1L, "s1", 8L, 13L, 480, 9);
        verifyNoMoreInteractions(turns);
    }

    @Test
    void recallLongSegmentLeavesRoomForAllTwentyTurns() {
        var ctx = context(1L, "s1");
        var history = new HistoryRecallTools.TurnHistory(20L);
        ctx.put(HistoryRecallTools.TurnHistory.class, history);
        var turns = mock(ChatTurnMapper.class);
        var rows = new ArrayList<ChatTurn>();
        for (int i = 1; i <= 20; i++) {
            rows.add(turn("问题" + i, "回答" + i + "长".repeat(8_000)));
        }
        when(turns.selectSegmentTurns(1L, "s1", 1L, 8001, 21)).thenReturn(rows);
        new HistoryRecallTools(mock(ChatSessionMapper.class), turns).recallHistory(ctx, List.of("S1"));
        assertTrue(history.text().contains("问题20"));
        assertTrue(history.text().contains("回答20"));
        assertTrue(history.text().contains("已截断"));
        assertTrue(history.text().length() <= 8_000);
    }

    private static RuntimeContext context(Long userId, String sessionId) {
        return RuntimeContext.builder().userId(String.valueOf(userId)).sessionId("gw-" + sessionId)
                .put(ChatTurnContext.class, new ChatTurnContext(userId, sessionId)).build();
    }

    private static Msg message(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static ChatTurn turn(String question, String answer) {
        ChatTurn turn = new ChatTurn();
        turn.setQuestion(question);
        turn.setAnswer(answer);
        return turn;
    }
}
