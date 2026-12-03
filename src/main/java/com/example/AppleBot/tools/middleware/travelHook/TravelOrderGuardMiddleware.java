package com.example.AppleBot.tools.middleware.travelHook;

import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.enums.agentEnums.UserAgentStatus;
import com.example.AppleBot.service.UserAccountService;
import com.example.AppleBot.tools.ItineraryPlanTools;
import com.example.AppleBot.tools.TravelBookingTools;
import com.example.AppleBot.tools.TravelOrderTools;
import com.example.AppleBot.tools.TravelPolicyTools;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class TravelOrderGuardMiddleware implements MiddlewareBase {
    @Resource
    private UserAccountService userAccountService;
    private static final List<Class<?>> GUARDED_TOOL_CLASSES = List.of(
            TravelOrderTools.class,
            ItineraryPlanTools.class,
            TravelBookingTools.class,
            TravelPolicyTools.class);
    private static final Map<String, List<ToolParam>> REQUIRED_PARAMETERS =
            loadRequiredParameters();
    private static final String MISSING_PARAMETERS_MESSAGE = """ 
          本次工具未执行，缺少以下必填信息： 
          %s 
          请根据已有对话确认这些信息；仍无法确定时，向用户补问。 
          不要猜测或编造参数，不要重复发起相同的缺参调用。 
          用户补充后，再使用完整参数重新调用工具。 
          """;
    private static final String INVALID_IDENTITY_MESSAGE =
            "本次工具未执行，无法确认当前用户身份。请提示用户重新发起会话，" +
                    "不要向用户索要或猜测内部用户ID。";
    private static final String ACCOUNT_UNAVAILABLE_MESSAGE =
            "本次工具未执行，当前员工账号不存在或状态异常。请提示用户联系管理员处理，不要重试工具。";
    private static final String ACCOUNT_DISABLED_MESSAGE =
            "本次工具未执行，当前员工账号已停用。请告知用户联系管理员恢复账号，恢复前不要重试工具。";

    private Flux<AgentEvent> rejectToolCall(
        Agent agent,
        RuntimeContext ctx,
        ToolUseBlock call,
        String message){
        return Flux.defer(()->{
            AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
            if (state == null){
                return Flux.error(new IllegalStateException("无法获取 Agent 状态，不" +
                        "能返回工具校验结果"));
            }
            ToolResultBlock result = ToolResultBlock.text(message)
                    .withIdAndName(call.getId(), call.getName())
                    .withState(ToolResultState.DENIED);

            Msg resultMessage =
                    ToolResultMessageBuilder.buildToolResultMsg(result, call, agent.getName());
            state.contextMutable().add(resultMessage);
            String replyId = state.getReplyId();
            return Flux.<AgentEvent>just(
                    new ToolResultStartEvent(
                            replyId, call.getId(), call.getName()),
                    new ToolResultTextDeltaEvent(
                            replyId, call.getId(), call.getName(),
                            message),
                    new ToolResultEndEvent(
                            replyId, call.getId(), call.getName(),
                            ToolResultState.DENIED));
        });
    }



    private static Map<String, List<ToolParam>> loadRequiredParameters() {
        Map<String, List<ToolParam>> requiredParameters = new HashMap<>();

        for (Class<?> toolClass : GUARDED_TOOL_CLASSES) {
            for (Method method : toolClass.getDeclaredMethods()) {
                Tool tool = method.getAnnotation(Tool.class);
                if (tool == null) {
                    continue;
                }

                String toolName = StringUtils.hasText(tool.name())
                        ? tool.name()
                        : method.getName();

                List<ToolParam> parameters = new ArrayList<>();
                for (Parameter parameter : method.getParameters()) {
                    ToolParam toolParam = parameter.getAnnotation(ToolParam.class);
                    if (toolParam != null && toolParam.required()) {
                        parameters.add(toolParam);
                    }
                }

                if (requiredParameters.putIfAbsent(
                        toolName, List.copyOf(parameters)) != null) {
                    throw new IllegalStateException("工具名称重复：" + toolName);
                }
            }
        }

        return Map.copyOf(requiredParameters);
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        if (input.toolCalls() == null || input.toolCalls().isEmpty())
            return next.apply(input);
        boolean containsTravelTool = input.toolCalls().stream()
                .anyMatch(call ->
                        REQUIRED_PARAMETERS.containsKey(call.getName()));
        if (!containsTravelTool) {
            return next.apply(input);
        }
        return Mono.fromCallable(()-> findAccountRejectionReason(ctx))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(reason -> processToolCalls(agent,ctx,input,next,reason));
    }

    private Flux<AgentEvent> processToolCalls(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next,
            Optional<String> accountRejectionReason) {
        List<ToolUseBlock> allowedCalls = new ArrayList<>();
        List<Flux<AgentEvent>> rejectedResults = new ArrayList<>();
        for (ToolUseBlock call : input.toolCalls()) {
            if (!REQUIRED_PARAMETERS.containsKey(call.getName())) {
                allowedCalls.add(call);
                continue;
            }
            if (accountRejectionReason.isPresent()) {
                rejectedResults.add(rejectToolCall(agent, ctx, call, accountRejectionReason.get()));
                continue;
            }
            List<ToolParam> missingRequiredParameters = findMissingRequiredParameters(call);
            if(missingRequiredParameters.isEmpty()){
                allowedCalls.add(call);
                continue;
            }
            String message = buildMissingParametersMessage(missingRequiredParameters);
            rejectedResults.add(rejectToolCall(agent, ctx, call, message));
        }
        if(rejectedResults.isEmpty()){
            return next.apply(input);
        }
        Flux<AgentEvent> rejectionEvents = Flux.concat(rejectedResults);
        if(allowedCalls.isEmpty()){
            return rejectionEvents;
        }
        return rejectionEvents.concatWith(
                Flux.defer(()->next.apply(new ActingInput(allowedCalls))));
    }

    private List<ToolParam> findMissingRequiredParameters(ToolUseBlock call){
        List<ToolParam> requiredParameters
                = REQUIRED_PARAMETERS.getOrDefault(call.getName(), List.of());
        Map<String, Object> arguments =
                call.getInput() == null ? Map.of() : call.getInput();
        List<ToolParam> missingParameters = new ArrayList<>();
        for (ToolParam parameter : requiredParameters) {
            Object value = arguments.get(parameter.name());
            if (isMissingValue(value)) {
                missingParameters.add(parameter);
            }
        }

        return List.copyOf(missingParameters);
    }

    private boolean isMissingValue(Object value) {
        return value == null
                || (value instanceof String text && !
                StringUtils.hasText(text));
    }
    private String buildMissingParametersMessage(List<ToolParam>
                                                         parameters) {
        String details = parameters.stream()
                .map(parameter -> {
                    String description =
                            StringUtils.hasText(parameter.description())
                                    ? parameter.description()
                                    : parameter.name();
                    return "- " + description;
                })
                .collect(Collectors.joining(System.lineSeparator()));

        return MISSING_PARAMETERS_MESSAGE.formatted(details);
    }

    private Optional<String> findAccountRejectionReason(RuntimeContext ctx) {
        if(ctx == null || !StringUtils.hasText(ctx.getUserId())){
            return Optional.of(INVALID_IDENTITY_MESSAGE);
        }
        long userId ;
        try {
             userId =  Long.parseLong(ctx.getUserId().trim());
        }catch (NumberFormatException e){
            return Optional.of(INVALID_IDENTITY_MESSAGE);
        }
        if(userId <= 0){
            return Optional.of(INVALID_IDENTITY_MESSAGE);
        }

        UserAccount account = userAccountService.getById(userId);
        if(account == null || account.getStatus() == null){
            return Optional.of(ACCOUNT_UNAVAILABLE_MESSAGE);
        }
        if(account.getStatus() == UserAgentStatus.STATUS_DISABLED.getValue()){
            return Optional.of(ACCOUNT_DISABLED_MESSAGE);
        }
        if (account.getStatus() !=
                UserAgentStatus.STATUS_ENABLED.getValue()) {
            return Optional.of(ACCOUNT_UNAVAILABLE_MESSAGE);
        }
        return Optional.empty();
    }
}
