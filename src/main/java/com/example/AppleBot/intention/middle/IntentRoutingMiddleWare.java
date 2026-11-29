package com.example.AppleBot.intention.middle;

import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;
import com.example.AppleBot.intention.component.IntentRuleMatcher;
import com.example.AppleBot.intention.component.IntentVectorMatcher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Component
public class IntentRoutingMiddleWare implements MiddlewareBase {
    @Resource
    private IntentRuleMatcher intentRuleMatcher;
    @Resource
    private IntentVectorMatcher intentVectorMatcher;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final String INTENT_RESULT_KEY = "applebot.intent.result";
    @Autowired(required = false)
    private Model model;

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
        return resolveRoute(agent, ctx, userText)
                .flatMapMany(routeOpt -> {
                    if (routeOpt.isEmpty()) {
                        return next.apply(input); // 兜底放行给 MasterAgent
                    }
                    IntentRouteResult route = routeOpt.get();
                    log.info("意图路由命中 {}: text={}, intents={}", route.source(),
                            userText, route.intents());
                    if (ctx != null) {
                        try {
                            ctx.put(INTENT_RESULT_KEY,
                                    objectMapper.writeValueAsString(route));
                        } catch (Exception e) {
                            log.warn("序列化意图路由结果失败: {}", e.getMessage());
                        }
                    }
                    return next.apply(input);
                });
    }

    private String buildHistoryText(RuntimeContext ctx, Agent agent) {
        if(ctx==null){
            return "";
        }
        AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
        List<Msg> history = (state!=null && state.getContext()!=null) ?
                state.getContext() : List.of();
        if(history.isEmpty()){
            return "";
        }
        List<Msg> validMsgs = history.stream()
                .filter(m->m!=null&&(m.getRole()==MsgRole.USER ||
                        m.getRole() == MsgRole.ASSISTANT))
                .filter(msg -> StringUtils.hasText(msg.getTextContent()))
                .toList();
        if(validMsgs.isEmpty()){
            return "";
        }
        int maxCount = 6;
        int fromIndex = Math.max(0, validMsgs.size() - maxCount);
        List<Msg> recent = validMsgs.subList(fromIndex, validMsgs.size());
        StringBuilder sb = new StringBuilder();
        for (Msg m : recent) {
            String role = m.getRole() == MsgRole.USER ? "USER" : "ASSISTANT";
            String content = m.getTextContent().trim();
            if (content.length() > 200) {
                content = content.substring(0, 200) + "...";
            }
            sb.append(role).append(": ").append(content).append("\n");
        }
        return sb.toString().trim();
    }
    private Mono<Optional<IntentRouteResult>> resolveRoute(Agent agent, RuntimeContext
            ctx, String userText) {
        String historyText = buildHistoryText(ctx, agent);
        if (StringUtils.hasText(historyText) && intentRuleMatcher.requiresContext(userText)) {
            return recognizeL3(userText, historyText);
        }
        // 1. L1 规则匹配
        Optional<IntentRouteResult> l1 = intentRuleMatcher.match(userText);
        if (l1.isPresent()) {
            return Mono.just(l1);
        }

        // 2. L2 向量匹配
        Mono<Optional<IntentRouteResult>> l2Mono = intentVectorMatcher != null
                ? Mono.fromCallable(() -> intentVectorMatcher.match(userText))
                .subscribeOn(Schedulers.boundedElastic())
                : Mono.just(Optional.empty());

        return l2Mono.flatMap(l2Opt -> {
            if (l2Opt.isPresent()) {
                return Mono.just(l2Opt);
            }
            log.debug("L3 意图识别获取到的对话历史上下文:\n{}", historyText);

            return recognizeL3(userText, historyText);
        });
    }
    private Mono<Optional<IntentRouteResult>> recognizeL3(String userText, String historyText) {
        String systemPrompt = """
                你是一个企业差旅助手的意图识别与改写专家。
                请结合历史对话上下文，对用户输入进行【Query改写】与【意图分类】。

                【候选意图】
                - TRAVEL_APPLY: 差旅单申请、修改、取消，以及具体申请单的查询和审批进度
                - ITINERARY_PLAN: 差旅规划、路线或住宿区域推荐、方案比较、比价、行程安排
                - BOOKING: 机票/火车票/酒店/用车的具体票源、房源、价格查询，以及预订或退改
                - POLICY_CONSULT: 差旅标准、报销规则、补贴政策、通用审批流程和时长咨询
                - GENERAL_CHAT: 问候、闲聊、身份询问、无关对话

                【分类边界】
                1. 只识别本轮有效诉求。历史用于补全省略信息，不自动继承历史任务或已完成任务的意图。
                2. 明确否定或暂缓的动作不计入意图；拒绝推荐且没有新诉求时归 GENERAL_CHAT。
                3. 确认语应结合上一轮待确认内容分类，不要仅因“好”“OK”就判断为闲聊。
                4. 仅提到机票、酒店、申请、审批等对象，不代表请求执行相应动作。
                5. 咨询能否报销、是否符合标准、超标处理流程，归 POLICY_CONSULT，不附加 BOOKING 或 TRAVEL_APPLY。
                6. 推荐住宿区域、比较出行方案归 ITINERARY_PLAN；查询具体票价或余票归 BOOKING。
                7. 只有明确提出两个不同类别的有效诉求才输出两个意图；同类多个对象仍只输出一个意图。
                   一个诉求在两个类别间有歧义时选择最符合的一类，不要用双标签表示不确定。
                   “能报销的话就预订”包含咨询和条件式预订两个诉求，条件应在改写中保留。

                【输出规则】
                1. 严格输出标准 JSON 对象，禁止输出任何 Markdown 格式标记（如 ```json）、解释说明或思考过程。
                2. 字段规范：
                   - "intents": 字符串数组，从上述候选意图中选取最符合的 1~2 个（无法识别则填 ["GENERAL_CHAT"]）
                   - "rewrittenQuery": 结合上下文补全代词与省略信息后的自包含语句；保留否定与条件，不补造信息；若无需改写则保留原句。
                示例：{"intents":["BOOKING"],"rewrittenQuery":"帮我查询下周一去上海的机票"}
                """;

        String userPrompt = StringUtils.hasText(historyText)
                ? "【历史对话】\n" + historyText + "\n\n【用户输入】\n" + userText
                : "【用户输入】\n" + userText;

        return callModelOnce(systemPrompt, userPrompt)
                .map(llmOutput -> parseL3Output(llmOutput, userText))
                .defaultIfEmpty(Optional.empty())
                .onErrorResume(e -> {
                    log.warn("L3 大模型意图识别异常，降级放行: {}", e.getMessage());
                    return Mono.just(Optional.empty());
                });
    }

    Optional<IntentRouteResult> parseL3Output(String llmOutput, String userText) {
        if (!StringUtils.hasText(llmOutput)) {
            return Optional.empty();
        }
        try {
            String raw = llmOutput.trim();
            int start = raw.indexOf('{');
            int end = raw.lastIndexOf('}');
            if (start != -1 && end != -1 && end > start) {
                raw = raw.substring(start, end + 1);
            }
            JsonNode root = objectMapper.readTree(raw);
            JsonNode intentsNode = root.get("intents");
            List<TravelIntentEnum> intents = new ArrayList<>();
            if (intentsNode != null && intentsNode.isArray()) {
                for (JsonNode item : intentsNode) {
                    try {
                        intents.add(TravelIntentEnum.valueOf(item.asText().trim().toUpperCase()));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
            if (intents.isEmpty()) {
                intents.add(TravelIntentEnum.GENERAL_CHAT);
            }
            String rewrittenQuery = root.has("rewrittenQuery") && StringUtils.hasText(root.get("rewrittenQuery").asText())
                    ? root.get("rewrittenQuery").asText().trim()
                    : userText;

            log.info("L3 识别成功: intents={}, rewrittenQuery={}", intents, rewrittenQuery);
            return Optional.of(new IntentRouteResult(intents, IntentRouteResult.SOURCE_L3, rewrittenQuery));
        } catch (Exception e) {
            log.warn("L3 输出 JSON 解析失败 (raw={}): {}", llmOutput, e.getMessage());
            return Optional.empty();
        }
    }

    private Mono<String> callModelOnce(String systemPrompt, String userPrompt) {
        if (model == null) {
            return Mono.empty();
        }
        List<Msg> msgList = List.of(
                Msg.builder().role(MsgRole.SYSTEM).textContent(systemPrompt).build(),
                Msg.builder().role(MsgRole.USER).textContent(userPrompt).build());

        GenerateOptions options = GenerateOptions.builder().temperature(0.0).build();
        return model.stream(msgList, List.of(), options)
                .flatMapIterable(ChatResponse::getContent)
                .filter(TextBlock.class::isInstance)
                .cast(TextBlock.class)
                .mapNotNull(TextBlock::getText)
                .collect(Collectors.joining())
                .timeout(Duration.ofSeconds(15));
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
