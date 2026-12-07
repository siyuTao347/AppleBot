package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@RequiredArgsConstructor
@Component
public class TrainQueryGuardMiddleware implements MiddlewareBase {
    private static final Set<String> TICKET_TOOLS = Set.of("get-tickets","get-interline-tickets");
    private static final Pattern STATION_PATTERN =
            Pattern.compile("^[A-Za-z]{3}$|^[\\u4e00-\\u9fa5]+$");
    private static final int PRESALE_DAYS = 15;
    private static final Set<String> ALL_TRAIN_MCP_TOOLS = Set.of(
            "get-tickets", "get-interline-tickets",
            "get-train-route-stations",
            "get-station-code-by-names",
            "get-station-code-of-citys",
            "get-stations-code-in-city",
            "get-station-by-telecode",
            "get-current-date");
    private static final Duration DEDUPE_WINDOW =
            Duration.ofSeconds(30);   // 同会话同参 30 秒内防抖
    private static final int CIRCUIT_FAILURE_THRESHOLD
            = 3;                 // 连续失败 3 次触发熔断
    private static final Duration CIRCUIT_OPEN_DURATION
            = Duration.ofSeconds(60); // 熔断冷却 60 秒
    private final RedissonClient redissonClient;
    private static final String DEDUPE_KEY_PREFIX =
            "applebot:mcp:12306:dedupe:";
    private static final String CIRCUIT_FAIL_KEY =
            "applebot:mcp:12306:cb:failures";
    private static final String CIRCUIT_OPEN_KEY =
            "applebot:mcp:12306:cb:open";


    private static final ZoneId CHINA_ZONE = ZoneId.of("Asia/Shanghai"); // 12306 预售期统一按北京时间计算

    // 用 Java record 暂存一次工具调用分流后的结果：放行的调用 vs 被拦截的拒绝事件
    private record PartitionResult(List<ToolUseBlock> allowed, List<Flux<AgentEvent>> rejected) {}

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        if (input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }

        // 1. 完全不包含 12306 MCP 工具时（如 book_travel_tool），零开销直接放行
        boolean hasAnyTrainTool = input.toolCalls().stream()
                .anyMatch(call -> ALL_TRAIN_MCP_TOOLS.contains(call.getName()));
        if (!hasAnyTrainTool) {
            return next.apply(input);
        }

        // 2. 只查站点或日期（不含 get-tickets / get-interline-tickets），跳过防抖，但监听成败用于熔断统计
        boolean hasTicketQuery = input.toolCalls().stream()
                .anyMatch(call -> TICKET_TOOLS.contains(call.getName()));
        if (!hasTicketQuery) {
            return next.apply(input).doOnNext(this::recordToolOutcomeAsync);
        }

        // 3. 含查票工具时切到弹性线程池做参数校验 + Redis 防抖，避免阻塞响应式事件线程
        return Mono.fromCallable(() -> partitionCalls(agent, ctx, input.toolCalls()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(result -> emitCalls(result, input, next));
    }

    private PartitionResult partitionCalls(Agent agent, RuntimeContext ctx, List<ToolUseBlock> calls) {
        List<ToolUseBlock> allowed = new ArrayList<>();
        List<Flux<AgentEvent>> rejected = new ArrayList<>();

        for (ToolUseBlock call : calls) {
            if (!TICKET_TOOLS.contains(call.getName())) {
                allowed.add(call);
                continue;
            }
            // 先校验站点与 15 天预售期；通过后再检查 Redis 30 秒防抖（防止错参把后续修正锁死）
            Optional<String> reason = validateParams(call.getInput());
            if (reason.isPresent()) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(agent, ctx, call, reason.get()));
            } else if (isDuplicateQuery(ctx, call)) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(
                        agent, ctx, call,
                        "车票查询未执行：30 秒内已查询过相同线路与日期，请直接参考前一次查询结果。"));
            } else {
                allowed.add(call);
            }
        }
        return new PartitionResult(allowed, rejected);
    }

    private Flux<AgentEvent> emitCalls(PartitionResult result, ActingInput originalInput,
                                       Function<ActingInput, Flux<AgentEvent>> next) {
        if (result.rejected().isEmpty()) {
            // 全部放行：原样执行并监听 12306 执行结果以更新分布式熔断计数
            return next.apply(originalInput).doOnNext(this::recordToolOutcomeAsync);
        }
        Flux<AgentEvent> rejectionFlux = Flux.concat(result.rejected());
        if (result.allowed().isEmpty()) {
            // 全部被拦：只返回 DENIED 事件，不发远程 MCP 请求
            return rejectionFlux;
        }
        // 部分放行：先推拒绝事件，再把剩余合法调用继续往下游执行并统计成败
        return rejectionFlux.concatWith(Flux.defer(() ->
                next.apply(new ActingInput(result.allowed())).doOnNext(this::recordToolOutcomeAsync)));
    }
    private Optional<String> validateParams(Map<String,
                Object> args) {
        Map<String, Object> safeArgs = args == null ?
                Map.of() : args;
        String from =
                textOf(safeArgs.get("fromStation"));
        String to = textOf(safeArgs.get("toStation"));
        String dateText = textOf(safeArgs.get("date"));

        // 规则 1：出发/到达站格式与同站校验
        if (!STATION_PATTERN.matcher(from).matches() ||
                !STATION_PATTERN.matcher(to).matches()) {
            return
                    Optional.of("车票查询未执行：fromStation/toStation 必须传中文站名或 3 位电报码，" + "请先调用 " +
                                    "get-station-code-of-citys 或 " +
                                    "get-station-code-by-names " +
                            "获取准确站点。");
        }
        if (from.equalsIgnoreCase(to)) {
            return
                    Optional.of("车票查询未执行：出发站与到达站" +
                            "不能相同，请核对后重新查询。");
        }

        // 规则 2：日期格式（yyyy-MM-dd）与 12306预售期窗口校验
        LocalDate date;
        try {
            date = LocalDate.parse(dateText);
        } catch (DateTimeParseException e) {
            return Optional.of("车票查询未执行：date必须为 yyyy-MM-dd 格式；若不确定今天日期请先调用get-current-date。");
        }
        LocalDate today = LocalDate.now(CHINA_ZONE);
        if (date.isBefore(today) ||
                date.isAfter(today.plusDays(PRESALE_DAYS - 1)))
        {
            return Optional.of("车票查询未执行：12306仅支持查询今天起 " + PRESALE_DAYS + " 天内（" + today + " 至 " + today.plusDays(PRESALE_DAYS - 1) +
                            "）的车票。");
        }
        return Optional.empty();
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        if(input.tools() == null || input.tools().isEmpty()){
            return next.apply(input);
        }
        return Mono.fromCallable(this::isCircuitOpen)
                .subscribeOn(Schedulers.boundedElastic(
                ))
                .flatMapMany(open -> {
                    if (!open) {
                        return next.apply(input);
                    }
                    List<ToolSchema> filtered =
                            input.tools().stream()
                                    .filter(tool ->
                                            !ALL_TRAIN_MCP_TOOLS.contains(tool.getName()))
                                    .toList();
                    return next.apply(new
                            ReasoningInput(input.messages(),
                            filtered, input.options()));
                });
    }
    private boolean isCircuitOpen() {
        try {
            return
                    redissonClient.getBucket(CIRCUIT_OPEN_KEY,
                            StringCodec.INSTANCE).isExists();
        } catch (Exception e) {
            log.warn("读取 12306 熔断状态失败，默认放行: {}",
            e.getMessage());
            return false;
        }
    }
    private String textOf(Object value) {
        return value == null ? "" :
                value.toString().trim();
    }
    private boolean isDuplicateQuery(RuntimeContext ctx, ToolUseBlock call) {
        String userId = ctx != null && StringUtils.hasText(ctx.getUserId())
                ? ctx.getUserId().trim() : "anonymous";
        String sessionId = ctx != null && StringUtils.hasText(ctx.getSessionId())
                ? ctx.getSessionId().trim() : "global";
        // 按 userId:sessionId:toolName:argsHash 构造防抖 key，既按人/会话隔离又避免筛选条件变更被误杀
        String key = DEDUPE_KEY_PREFIX + userId + ":" + sessionId + ":"
                + call.getName() + ":" + hashArgs(call.getInput());
        try {
            RBucket<String> bucket = redissonClient.getBucket(key, StringCodec.INSTANCE);
            return !bucket.setIfAbsent("1", DEDUPE_WINDOW);
        } catch (Exception e) {
            log.warn("12306 查询防抖检查失败，已放行: {}", e.getMessage());
            return false;
        }
    }

    private String hashArgs(Map<String, Object> args) {
        TreeMap<String, String> normalized = new TreeMap<>();
        if (args != null) {
            for (Map.Entry<String, Object> entry : args.entrySet()) {
                String k = entry.getKey();
                String v = textOf(entry.getValue());
                // 跳过空值参数，保证不传默认值与传空串算出一致的哈希
                if (!StringUtils.hasText(k) || !StringUtils.hasText(v)) {
                    continue;
                }
                if ("fromStation".equals(k) || "toStation".equals(k) || "middleStation".equals(k)) {
                    v = v.toUpperCase(Locale.ROOT);
                }
                normalized.put(k, v);
            }
        }
        String canonical = normalized.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("&"));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 算法不可用", e);
        }
    }
    private void recordToolOutcomeAsync(AgentEvent
                                                event) {
        if (!(event instanceof ToolResultEndEvent end) ||
                !ALL_TRAIN_MCP_TOOLS.contains(end.getToolCallName())) {
            return;
        }
        // 工具结果统计异步落
       // Redis，不阻塞流式事件往下游推送
        Mono.fromRunnable(() ->
                        updateCircuitCounter(end.getState()))
                .subscribeOn(Schedulers.boundedElastic(
                ))
                .subscribe();
    }

    private void updateCircuitCounter(ToolResultState
                                              state) {
        try {
            RAtomicLong failures =
                    redissonClient.getAtomicLong(CIRCUIT_FAIL_KEY);
            if (state == ToolResultState.ERROR) {
                long count =
                        failures.incrementAndGet();
                failures.expire(CIRCUIT_OPEN_DURATION);
                //给失败计数加过期时间，避免历史偶发错误长期累加
                if (count >= CIRCUIT_FAILURE_THRESHOLD)
                {
                    redissonClient.getBucket(CIRCUIT_OPEN_KEY, StringCodec.INSTANCE)
                            .set("1",
                                    CIRCUIT_OPEN_DURATION);
                    failures.delete();
                    log.warn("12306 MCP 连续失败 {} 次，已触发分布式熔断 {} 秒", count,
                    CIRCUIT_OPEN_DURATION.toSeconds());
                }
            } else if (state ==
                    ToolResultState.SUCCESS) {
                failures.delete();
            }
        } catch (Exception e) {
            log.warn("更新 12306 熔断计数失败: {}",
                    e.getMessage());
        }
    }
}
