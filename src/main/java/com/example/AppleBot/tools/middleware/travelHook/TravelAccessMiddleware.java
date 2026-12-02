package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.function.Function;

@Component
@RequiredArgsConstructor
public class TravelAccessMiddleware implements MiddlewareBase {
    private  static final int ACCESS_CHECK_ORDER = 100;
    private final TravelAccessService travelAccessService;

    @Override
    public int order() {
        return ACCESS_CHECK_ORDER;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx,
                                    AgentInput input, Function<AgentInput,
                    Flux<AgentEvent>> next) {
        String userId = ctx == null ? null : ctx.getUserId();
        return Mono.fromCallable(
                ()->travelAccessService.findAccessDeniedReason(userId))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(reason -> {
                    if(reason.isPresent()){
                        return replyAccessDenied(agent,ctx,reason.get());
                    }
                    return next.apply(input);
                });
    }

    private  Flux<AgentEvent> replyAccessDenied(Agent agent, RuntimeContext ctx, String message) {
        return Flux.defer(()->{
            Msg reply = Msg.builder()
                    .name(agent.getName())
                    .role(MsgRole.ASSISTANT)
                    .textContent(message)
                    .build();
            String replyId = reply.getId();
            String sessionId = ctx == null ? null : ctx.getSessionId();

            return Flux.<AgentEvent>just(
                    new AgentStartEvent(sessionId, replyId, agent.getName()),
                    new AgentResultEvent(reply),
                    new AgentEndEvent(replyId));
        });
    }
}
