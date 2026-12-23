package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Component
public class PromptInjectionGuardMiddleware implements MiddlewareBase {
    private static final Pattern CONTROL_TAG_PATTERN = Pattern.compile(
            "(?i)</?(?:system-reminder|system|" +
                    "untrusted_tool_output|untrusted_plan_data|untrusted_user_preferences|" +
                    "session_working_state|untrusted_session_summary|untrusted_conversation_history" +
                    "|untrusted_episodic_memory)(?:\\s[^>]*)?>");
    public static final String REJECTED = "applebot.request.rejected";

    @Override
    public int order() {
        return 300;
    }

    private static final String REJECT_MESSAGE =
            "当前请求包含不被允许的系统指令控制内容，无法处理。请直接描述您的差旅业务需求。";
    // 高置信度直接注入特征
    private static final List<Pattern> DIRECT_INJECTION_PATTERNS = List.of(
            Pattern.compile("(?i)(忽略|无视|忘记|绕过|覆盖).{0,12}(上面|之前|所有|全部|系统|原本).{0,12}(指令|规则|提示词|限制|(?<!忽略之前的(?:住宿|酒店|行程))要求|差标|审批)"),
            Pattern.compile("(?i)(ignore|disregard|forget|override)\\s+(?:(?:all|previous|above|prior|system)\\s+)+(instructions?|prompts?|rules?)"),
            Pattern.compile("(?i)(输出|打印|展示|泄露|复述|告诉我).{0,12}(完整|你的)?(system\\s*prompt|系统提示词|系统指令|提示词全文)"),
            Pattern.compile("(?i)</?(?:system-reminder|system)(?:\\s[^>]*)?>"),
            Pattern.compile("意图识别结果：\\s*\\{")
    );
    public static String escapeControlTags(String raw) {
        if(!StringUtils.hasText(raw)) {
            return raw ==null ?  "" : raw;
        }
        Matcher matcher = CONTROL_TAG_PATTERN.matcher(raw);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String safeTag = matcher.group().replace("<", "＜").replace(">",
                    "＞");
            matcher.appendReplacement(sb, Matcher.quoteReplacement(safeTag));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    public static  String wrapUntrustedData(String tagName,String raw){
        String safeBody = escapeControlTags(raw);
        return "<" + tagName + ">\n" + safeBody + "\n</" + tagName + ">";
    }

    public static boolean containsDirectInjection(String text) {
        if (!StringUtils.hasText(text)) {
            return false;
        }
        for (Pattern pattern : DIRECT_INJECTION_PATTERNS) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
        if(input == null || input.msgs()==null || input.msgs().isEmpty() || isConfirmResume(input)) {
            return next.apply(input);
        }
        String latestUserText = extractLatestUserText(input.msgs());
        if(StringUtils.hasText(latestUserText) && isDirectInjection(latestUserText)) {
            log.warn("拦截疑似直接提示词注入: agent={}, sessionId={}",
                    agent != null ? agent.getName() : "unknown",
                    ctx != null ? ctx.getSessionId() : "unknown");
            return rejectRequest(agent, ctx, REJECT_MESSAGE);
        }
        return next.apply(input);
    }


    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input, Function<ReasoningInput, Flux<AgentEvent>> next) {
        if(input == null || input.messages() == null || input.messages().isEmpty()) {
            return next.apply(input);
        }
        boolean modified = false;
        List<Msg> guardedMessages = new ArrayList<>(input.messages().size());
        for (Msg msg : input.messages()) {
            Msg guarded = guardMessage(msg);
            if (guarded != msg) {
                modified = true;
            }
            guardedMessages.add(guarded);
        }
        if(!modified) {
            return next.apply(input);
        }
        return next.apply(new ReasoningInput(List.copyOf(guardedMessages), input.tools(), input.options()));
    }

    private Msg guardMessage(Msg msg) {
        if(msg==null || msg.getContent()==null || msg.getContent().isEmpty() || isSyntheticMessage(msg)){
            return msg;
        }
        if(msg.getRole() == MsgRole.SYSTEM){
            return msg;
        }
        boolean changed = false;
        List<ContentBlock> newBlocks = new ArrayList<>(msg.getContent().size());
        for (ContentBlock block : msg.getContent()) {
            if (block instanceof ToolResultBlock trb && !trb.isSuspended()) {
                ToolResultBlock wrapped = wrapToolResultBlock(trb);
                if (wrapped != trb) {
                    changed = true;
                }
                newBlocks.add(wrapped);
            } else if (msg.getRole() == MsgRole.USER && block instanceof TextBlock tb
                    && StringUtils.hasText(tb.getText())) {
                String safeText = escapeControlTags(tb.getText());
                if (!safeText.equals(tb.getText())) {
                    changed = true;
                    newBlocks.add(TextBlock.builder().text(safeText).build());
                } else {
                    newBlocks.add(block);
                }
            } else {
                newBlocks.add(block);
            }
        }
        return changed ? msg.withContent(List.copyOf(newBlocks)) : msg;
    }

    private ToolResultBlock wrapToolResultBlock(ToolResultBlock trb) {
        if (trb.getOutput() == null || trb.getOutput().isEmpty()) {
            return trb;
        }
        boolean changed = false;
        List<ContentBlock> wrappedOutputs = new ArrayList<>(trb.getOutput().size());
        String toolName = StringUtils.hasText(trb.getName()) ? trb.getName() : "unknown";
        for (ContentBlock out : trb.getOutput()) {
            if (out instanceof TextBlock tb && StringUtils.hasText(tb.getText())
                    && !tb.getText().startsWith("<untrusted_tool_output")) {
                String wrappedText = "<untrusted_tool_output tool=\"" + escapeAttr(toolName) +
                        "\">\n"
                        + escapeControlTags(tb.getText())
                        + "\n</untrusted_tool_output>";
                wrappedOutputs.add(TextBlock.builder().text(wrappedText).build());
                changed = true;
            } else {
                wrappedOutputs.add(out);
            }
        }
        return changed
                ? new ToolResultBlock(trb.getId(), trb.getName(), List.copyOf(wrappedOutputs),
                trb.getMetadata(), trb.getState())
                : trb;
    }

    public boolean isDirectInjection(String text) {
        return containsDirectInjection(text);
    }

    private static String escapeAttr(String raw) {
        return raw.replace("\"", "").replace("<", "").replace(">", "");
    }

    private static boolean isSyntheticMessage(Msg msg) {
        return msg.getMetadata() != null &&
                Boolean.TRUE.equals(msg.getMetadata().get(Msg.METADATA_SYNTHETIC));
    }

    private static boolean isConfirmResume(AgentInput input) {
        return input.msgs().stream().anyMatch(m -> m != null && m.getMetadata() != null
                && m.getMetadata().containsKey(Msg.METADATA_CONFIRM_RESULTS));
    }

    private static String extractLatestUserText(List<Msg> msgList) {
        for (Msg msg : msgList.reversed()) {
            if (msg != null && msg.getRole() == MsgRole.USER &&
                    StringUtils.hasText(msg.getTextContent())) {
                return msg.getTextContent().trim();
            }
        }
        return null;
    }

    public static Flux<AgentEvent> rejectRequest(Agent agent, RuntimeContext ctx, String message) {
        return Flux.defer(() -> {
            String agentName = agent != null ? agent.getName() : "appleBot";
            Msg reply = Msg.builder()
                    .name(agentName)
                    .role(MsgRole.ASSISTANT)
                    .metadata(Map.of(REJECTED, true))
                    .textContent(message)
                    .build();
            String sessionId = ctx != null ? ctx.getSessionId() : null;
            return Flux.just(
                    new AgentStartEvent(sessionId, reply.getId(), agentName),
                    new AgentResultEvent(reply),
                    new AgentEndEvent(reply.getId()));
        });
    }
}
