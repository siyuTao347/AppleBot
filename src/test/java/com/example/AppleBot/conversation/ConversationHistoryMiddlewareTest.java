package com.example.AppleBot.conversation;

import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.service.ConversationService;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConversationHistoryMiddlewareTest {
    private final ConversationService service = mock(ConversationService.class);
    private final InMemoryAgentStateStore store = new InMemoryAgentStateStore();
    private final ConversationHistoryMiddleware middleware = new ConversationHistoryMiddleware(service, store);

    @Test
    void actualAgentReloadsQaOnceAndDoesNotLeakOtherUsersOrSessions() {
        when(service.loadHistory(1L, "s1")).thenReturn(List.of(turn("旧问题", "旧回答")));
        when(service.loadHistory(1L, "s2")).thenReturn(List.of());
        when(service.loadHistory(2L, "s1")).thenReturn(List.of(turn("另一个用户的问题", "另一个用户的回答")));
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("offline-test");
        List<List<String>> seen = new ArrayList<>();
        when(model.stream(anyList(), anyList(), any())).thenAnswer(call -> {
            List<Msg> messages = call.getArgument(0);
            seen.add(messages.stream().filter(msg -> msg.getRole() != MsgRole.SYSTEM).map(Msg::getTextContent).toList());
            return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder().text("本轮回答").build())).build());
        });
        var agent = ReActAgent.builder().name("master").model(model).stateStore(store).middleware(middleware).build();
        store.save("1", "gw-s1", "agent_state", AgentState.builder()
                .context(List.of(message("不应恢复的内存消息"))).build());
        agent.call(List.of(message("本轮问题")), context(1L, "s1")).block(Duration.ofSeconds(5));
        agent.call(List.of(message("再次提问")), context(1L, "s1")).block(Duration.ofSeconds(5));
        agent.call(List.of(message("新会话问题")), context(1L, "s2")).block(Duration.ofSeconds(5));
        agent.call(List.of(message("第二位用户提问")), context(2L, "s1")).block(Duration.ofSeconds(5));
        assertEquals(List.of("旧问题", "旧回答", "本轮问题"), seen.get(0));
        assertEquals(List.of("旧问题", "旧回答", "再次提问"), seen.get(1));
        assertEquals(List.of("新会话问题"), seen.get(2));
        assertEquals(List.of("另一个用户的问题", "另一个用户的回答", "第二位用户提问"), seen.get(3));

        // 模拟进程重启：新 Agent、新内存存储仍能从业务表得到相同上下文。
        var freshStore = new InMemoryAgentStateStore();
        var restarted = ReActAgent.builder().name("restarted").model(model).stateStore(freshStore)
                .middleware(new ConversationHistoryMiddleware(service, freshStore)).build();
        restarted.call(List.of(message("重启后提问")), context(1L, "s1")).block(Duration.ofSeconds(5));
        assertEquals(List.of("旧问题", "旧回答", "重启后提问"), seen.getLast());
    }

    @Test
    void routingSeesOnlyHistoryAndCurrentInputIsAddedExactlyOnce() {
        when(service.loadHistory(1L, "s1")).thenReturn(List.of(turn("旧问题", "旧回答")));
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
        when(service.loadHistory(1L, "s1")).thenThrow(new IllegalStateException("数据库不可用"));
        assertThrows(IllegalStateException.class, () -> middleware.onAgent(null, context(1L, "s1"), input,
                ignored -> { fail("不能静默丢弃历史继续调用"); return Flux.empty(); }).blockLast());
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
