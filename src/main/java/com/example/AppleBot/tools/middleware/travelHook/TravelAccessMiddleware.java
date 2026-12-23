package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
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
    private static final int ACCESS_CHECK_ORDER = 400;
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
                        return PromptInjectionGuardMiddleware.rejectRequest(agent, ctx, reason.get());
                    }
                    return next.apply(input);
                });
    }
}
