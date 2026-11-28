package com.example.AppleBot.intention.middle;

import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.intention.component.IntentRuleMatcher;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

@Slf4j
@Component
public class IntentRoutingMiddleWare implements MiddlewareBase {
    @Resource
    private IntentRuleMatcher intentRuleMatcher;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final String INTENT_RESULT_KEY = "applebot.intent.result";
    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
        if(ctx!=null){
            ctx.put(INTENT_RESULT_KEY,null);
        }
        if(input==null || input.msgs()==null||input.msgs().isEmpty()
                || isResumeMessage(input)){
            return next.apply(input);
        }
        String  userText = extractLatestUserText(input.msgs());
        if (!StringUtils.hasText(userText)) return next.apply(input);
        Optional<IntentRouteResult> routeOpt =
                intentRuleMatcher.match(userText);
        if (routeOpt.isEmpty()) {
            // todo L2 L3 意图识别
            return next.apply(input);
        }
        log.info("意图路由命中 L1 过滤短路: text={}, intents={}", userText, routeOpt);
        if (ctx != null) {
            try {
                ctx.put(INTENT_RESULT_KEY,
                        objectMapper.writeValueAsString(routeOpt.get()));
            } catch (Exception e) {
                log.warn("序列化意图路由结果失败 text={}", e.getMessage());
            }
        }
        return next.apply(input);

    }

    private boolean isResumeMessage(AgentInput input) {
        for(Msg msg : input.msgs()){
            if(msg==null)continue;
            if(msg.getMetadata()!=null && msg.getMetadata().containsKey(Msg.METADATA_CONFIRM_RESULTS)){
                return true;
            }
            if(!msg.getContentBlocks(ToolResultBlock.class).isEmpty()){
                return true;
            }
        }
        return false;
    }

    //提取最新一条用户文本
    private String extractLatestUserText(List<Msg> msgList){
        for(Msg msg : msgList.reversed()){
            if(msg!=null && msg.getRole() == MsgRole.USER &&
                    StringUtils.hasText(msg.getTextContent())){
                return msg.getTextContent().trim();
            }
        }
        return null;
    }
    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String
            currentPrompt) {
        String intentJson = ctx != null ? ctx.get(INTENT_RESULT_KEY) : null;
        if (!StringUtils.hasText(intentJson)) {
            return Mono.just(currentPrompt);
        }
        String prefix = StringUtils.hasText(currentPrompt) ? currentPrompt +
                                                             "\n\n" : "";
        return Mono.just(prefix + "意图识别结果：" + intentJson);
    }
}
