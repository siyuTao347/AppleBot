package com.example.AppleBot.conversation;

import com.example.AppleBot.config.ConversationProperties;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.example.AppleBot.service.ConversationService;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

@Component
public class ConversationHistoryMiddleware implements MiddlewareBase {
    static final String AGENT_STATE_KEY = "agent_state";
    private static final int DEFAULT_TURN_WINDOW = 20;

    private final ConversationService conversationService;
    private final AgentStateStore agentStateStore;
    private final ConversationProperties properties;

    public ConversationHistoryMiddleware(ConversationService conversationService,
                                         AgentStateStore agentStateStore) {
        this(conversationService, agentStateStore, null);
    }

    @Autowired
    public ConversationHistoryMiddleware(ConversationService conversationService,
                                         AgentStateStore agentStateStore,
                                         @Autowired(required = false) ConversationProperties properties) {
        this.conversationService = conversationService;
        this.agentStateStore = agentStateStore;
        this.properties = properties;
    }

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
            if (IntentRoutingMiddleWare.isResumeMessage(input)) {
                return next.apply(input);
            }
            return Mono.fromCallable(() -> prepareTurnInput(ctx, turn, input))
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMapMany(next);
        });
    }

    private AgentInput prepareTurnInput(RuntimeContext ctx, ChatTurnContext turn, AgentInput input) {
        Optional<AgentState> cachedOpt = agentStateStore != null
                ? agentStateStore.get(ctx.getUserId(), ctx.getSessionId(), AGENT_STATE_KEY, AgentState.class)
                : Optional.empty();
        if (cachedOpt.isPresent()) {
            AgentState cached = cachedOpt.get();
            int maxTurns = properties != null ? properties.getHistoryTurnLimit() : DEFAULT_TURN_WINDOW;
            if (trimContextByUserTurns(cached.contextMutable(), maxTurns)) {
                agentStateStore.save(ctx.getUserId(), ctx.getSessionId(), AGENT_STATE_KEY, cached);
            }
            // 供后续 IntentRoutingMiddleWare 读取热态历史；仅透传本轮输入，由框架增量追加并保留 TaskList/工具上下文。
            ctx.setAgentState(cached);
            return input;
        }

        List<ChatTurn> history = conversationService.loadHistory(turn.userId(), turn.sessionId());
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
        ctx.setAgentState(AgentState.builder()
                .userId(ctx.getUserId())
                .sessionId(ctx.getSessionId())
                .context(messages)
                .build());
        if (input != null && input.msgs() != null) {
            messages.addAll(input.msgs());
        }
        return new AgentInput(List.copyOf(messages));
    }

    /** 按普通 USER 消息轮次边界保留最近 maxTurns 轮，避免切断 ASSISTANT(tool_use) 与 TOOL(tool_result) 配对。 */
    static boolean trimContextByUserTurns(List<Msg> context, int maxTurns) {
        if (context == null || context.isEmpty() || maxTurns <= 0) {
            return false;
        }
        int userTurns = 0;
        int cutIndex = 0;
        for (int i = context.size() - 1; i >= 0; i--) {
            if (isUserTurnStart(context.get(i))) {
                userTurns++;
                if (userTurns > maxTurns) {
                    break;
                }
                cutIndex = i;
            }
        }
        if (userTurns <= maxTurns || cutIndex <= 0) {
            return false;
        }
        context.subList(0, cutIndex).clear();
        return true;
    }

    private static boolean isUserTurnStart(Msg msg) {
        if (msg == null || msg.getRole() != MsgRole.USER) {
            return false;
        }
        String name = msg.getName();
        if ("system".equals(name) || "__compaction_summary__".equals(name)) {
            return false;
        }
        return msg.getMetadata() == null || !Boolean.TRUE.equals(msg.getMetadata().get(Msg.METADATA_SYNTHETIC));
    }
}
