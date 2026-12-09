package com.example.AppleBot.conversation;

import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.example.AppleBot.service.ConversationService;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

@Component
@RequiredArgsConstructor
public class ConversationHistoryMiddleware implements MiddlewareBase {
    private final ConversationService conversationService;
    private final AgentStateStore agentStateStore;

    @Override
    public int order() {
        return 200; // 先恢复历史，再执行权限校验和意图识别。
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                     Function<AgentInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
            Assert.notNull(turn, "缺少业务会话，拒绝使用隐式会话历史");
            Assert.isTrue(String.valueOf(turn.userId()).equals(ctx.getUserId()), "会话用户不匹配");
            Assert.hasText(ctx.getSessionId(), "缺少运行会话ID");
            if(IntentRoutingMiddleWare.isResumeMessage(input)){
                return next.apply(input);
            }
            return Mono.fromCallable(() -> conversationService.loadHistory(turn.userId(),
                            turn.sessionId()))
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMapMany(history -> {
                        List<Msg> messages = new ArrayList<>();
                        history.forEach(item -> {
                            messages.add(Msg.builder().role(MsgRole.USER).textContent(item.getQuestion()).build());
                            if (StringUtils.hasText(item.getAnswer())) {
                                messages.add(Msg.builder()
                                        .role(MsgRole.ASSISTANT)
                                        .textContent(item.getAnswer())
                                        .build());
                            }
                        });
                        // onAgent 发生在框架加载状态之前：清空临时存储，避免再次追加旧上下文。
                        agentStateStore.delete(ctx.getUserId(), ctx.getSessionId());
                        ctx.setAgentState(AgentState.builder().userId(ctx.getUserId())
                                .sessionId(ctx.getSessionId()).context(messages).build());
                        messages.addAll(input.msgs());
                        return next.apply(new AgentInput(List.copyOf(messages)));
                    });
        });
    }
}
