package com.example.AppleBot.tools.middleware.travelHook;

import com.example.AppleBot.conversation.SessionWorkState;
import com.example.AppleBot.conversation.SessionWorkStateStore;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 短期会话工作态（Session Working State）中间件：
 * 推理前从 Redisson 黑板瞬时注入当前会话核心业务槽位；主控本轮结束时同步未完 TaskList。
 */
@Component
public class SessionWorkStateMiddleware implements MiddlewareBase {

    private static final String REMINDER_KIND = "session_work_state";

    private final SessionWorkStateStore sessionWorkStateStore;

    @Autowired
    public SessionWorkStateMiddleware(@Autowired(required = false) SessionWorkStateStore sessionWorkStateStore) {
        this.sessionWorkStateStore = sessionWorkStateStore;
    }

    @Tool(name = "switch_session_order", description = "用户明确要求继续处理另一张已有差旅单时，切换本会话黑板的活跃单据。不会修改实际订单。")
    public String switchSessionOrder(RuntimeContext ctx,
            @ToolParam(name = "order_no", description = "本会话已记录的差旅单号") String orderNo) {
        ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
        if (sessionWorkStateStore == null || turn == null || turn.userId() == null || turn.userId() <= 0
                || !turn.userId().toString().equals(ctx.getUserId()) || !StringUtils.hasText(orderNo)
                || !sessionWorkStateStore.activateOrder(turn.sessionId(), orderNo.trim())) {
            return "未能切换，请核实本会话的差旅单号，不能沿用其他单据的信息。";
        }
        return "已切换当前差旅单，请参考更新后的会话黑板。";
    }

    @Override
    public int order() {
        return 25;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
        if (sessionWorkStateStore == null || ctx == null || agent == null
                || !BotAgentEnum.MASTER.getAgentId().equals(agent.getName())) {
            return next.apply(input);
        }
        ChatTurnContext turn = ctx.get(ChatTurnContext.class);
        if (turn == null || !StringUtils.hasText(turn.sessionId())) {
            return next.apply(input);
        }
        AtomicBoolean synced = new AtomicBoolean(false);
        Runnable syncOnce = () -> {
            if (synced.compareAndSet(false, true)) {
                syncOngoingTasks(agent, ctx, turn.sessionId());
            }
        };
        return next.apply(input)
                // 子智能体 HITL 挂起时外层 takeUntil 会取消主流，需同时在 cancel 时异步落盘未完任务。
                .doOnCancel(() -> Mono.fromRunnable(syncOnce)
                        .subscribeOn(Schedulers.boundedElastic())
                        .subscribe())
                .concatWith(Mono.<AgentEvent>fromRunnable(syncOnce)
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (sessionWorkStateStore == null || ctx == null || !StringUtils.hasText(ctx.getUserId())
                || input == null || input.messages() == null) {
            return next.apply(input);
        }
        ChatTurnContext turn = ctx.get(ChatTurnContext.class);
        if (turn == null || !StringUtils.hasText(turn.sessionId()) || alreadyInjected(input.messages())) {
            return next.apply(input);
        }
        return Mono.fromCallable(() -> sessionWorkStateStore.load(turn.sessionId()))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorReturn(SessionWorkState.fromMap(Map.of()))
                .flatMapMany(workState -> {
                    if (workState == null || workState.isEmpty()) {
                        return next.apply(input);
                    }
                    Msg reminder = Msg.builder()
                            .role(MsgRole.USER)
                            .name("system")
                            .content(TextBlock.builder().text(formatWorkState(workState)).build())
                            .metadata(Map.of(
                                    Msg.METADATA_SYNTHETIC, Boolean.TRUE,
                                    "agentscope_reminder_kind", REMINDER_KIND))
                            .build();
                    List<Msg> enriched = new ArrayList<>(input.messages().size() + 1);
                    enriched.addAll(input.messages());
                    enriched.add(reminder);
                    return next.apply(new ReasoningInput(List.copyOf(enriched), input.tools(), input.options()));
                });
    }

    private void syncOngoingTasks(Agent agent, RuntimeContext ctx, String sessionId) {
        AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
        if (state == null) {
            return;
        }
        List<Task> ongoing = state.getTasksContext().getTasks().stream()
                .filter(task -> task != null && task.getState() != Task.State.COMPLETED)
                .toList();
        if (ongoing.isEmpty()) {
            sessionWorkStateStore.clearOngoingTasks(sessionId);
            return;
        }
        String summary = ongoing.stream()
                .map(t -> (t.getState() == Task.State.IN_PROGRESS ? "[~] " : "[ ] ") + t.getSubject())
                .collect(Collectors.joining("；"));
        sessionWorkStateStore.merge(sessionId, Map.of(SessionWorkState.KEY_ONGOING_TASKS, summary));
    }

    private static boolean alreadyInjected(List<Msg> messages) {
        return messages.stream().anyMatch(m -> m != null && m.getMetadata() != null
                && REMINDER_KIND.equals(m.getMetadata().get("agentscope_reminder_kind")));
    }

    private static String formatWorkState(SessionWorkState state) {
        StringBuilder sb = new StringBuilder("<session_working_state>\n");
        state.promptFields().forEach((key, value) -> appendField(sb, key, value));
        appendField(sb, SessionWorkState.KEY_ONGOING_TASKS, state.ongoingTasks());
        sb.append("</session_working_state>");
        return sb.toString();
    }

    private static void appendField(StringBuilder sb, String key, String value) {
        if (StringUtils.hasText(value)) {
            sb.append(key).append(": ")
                    .append(PromptInjectionGuardMiddleware.escapeControlTags(value.trim()))
                    .append('\n');
        }
    }
}
