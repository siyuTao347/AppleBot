package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

@Component
public class TrainQueryGuardMiddleware implements MiddlewareBase {

    private static final Set<String> TICKET_TOOLS = Set.of("get-tickets", "get-interline-tickets");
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
    private static final Duration DEDUPE_WINDOW = Duration.ofSeconds(30);
    private static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    private static final Duration CIRCUIT_OPEN_DURATION = Duration.ofSeconds(60);
    private static final String DEDUPE_KEY_PREFIX = "applebot:mcp:12306:dedupe:";
    private static final String CIRCUIT_FAIL_KEY = "applebot:mcp:12306:cb:failures";
    private static final String CIRCUIT_OPEN_KEY = "applebot:mcp:12306:cb:open";
    private static final ZoneId CHINA_ZONE = ZoneId.of("Asia/Shanghai"); // 12306 预售期统一按北京时间计算

    private final McpQueryGuardSupport guardSupport;

    public TrainQueryGuardMiddleware(RedissonClient redissonClient) {
        this.guardSupport = new McpQueryGuardSupport(
                redissonClient,
                "12306",
                ALL_TRAIN_MCP_TOOLS,
                DEDUPE_KEY_PREFIX,
                DEDUPE_WINDOW,
                CIRCUIT_FAIL_KEY,
                CIRCUIT_OPEN_KEY,
                CIRCUIT_FAILURE_THRESHOLD,
                CIRCUIT_OPEN_DURATION,
                Set.of("fromStation", "toStation", "middleStation"),
                Set.of());
    }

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
            return guardSupport.observeCalls(() -> next.apply(input));
        }

        // 3. 含查票工具时切到弹性线程池做参数校验 + Redis 防抖，避免阻塞响应式事件线程
        return Mono.fromCallable(() -> partitionCalls(agent, ctx, input.toolCalls()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(result -> guardSupport.emitCalls(result, input, next));
    }

    @Override
    public int order() {
        return 10; // 先于 PromptInjectionGuardMiddleware(1) 裁剪超长 MCP 结果，避免破坏不可信数据包裹标签
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        return guardSupport.prepareReasoningInput(agent, ctx, input, next);
    }

    private McpQueryGuardSupport.PartitionResult partitionCalls(
            Agent agent, RuntimeContext ctx, List<ToolUseBlock> calls) {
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
            } else if (guardSupport.isDuplicateQuery(ctx, call)) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(
                        agent, ctx, call,
                        "车票查询未执行：30 秒内已查询过相同线路与日期，请直接参考前一次查询结果。"));
            } else {
                allowed.add(call);
            }
        }
        return new McpQueryGuardSupport.PartitionResult(allowed, rejected);
    }

    private Optional<String> validateParams(Map<String, Object> args) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        String from = McpQueryGuardSupport.textOf(safeArgs.get("fromStation"));
        String to = McpQueryGuardSupport.textOf(safeArgs.get("toStation"));
        String dateText = McpQueryGuardSupport.textOf(safeArgs.get("date"));

        // 规则 1：出发/到达站格式与同站校验
        if (!STATION_PATTERN.matcher(from).matches() || !STATION_PATTERN.matcher(to).matches()) {
            return Optional.of("车票查询未执行：fromStation/toStation 必须传中文站名或 3 位电报码，"
                    + "请先调用 get-station-code-of-citys 或 get-station-code-by-names 获取准确站点。");
        }
        if (from.equalsIgnoreCase(to)) {
            return Optional.of("车票查询未执行：出发站与到达站不能相同，请核对后重新查询。");
        }

        // 规则 2：日期格式（yyyy-MM-dd）与 12306 预售期窗口校验
        LocalDate date;
        try {
            date = LocalDate.parse(dateText);
        } catch (DateTimeParseException e) {
            return Optional.of("车票查询未执行：date必须为 yyyy-MM-dd 格式；若不确定今天日期请先调用get-current-date。");
        }
        LocalDate today = LocalDate.now(CHINA_ZONE);
        if (date.isBefore(today) || date.isAfter(today.plusDays(PRESALE_DAYS - 1))) {
            return Optional.of("车票查询未执行：12306仅支持查询今天起 " + PRESALE_DAYS + " 天内（"
                    + today + " 至 " + today.plusDays(PRESALE_DAYS - 1) + "）的车票。");
        }
        return Optional.empty();
    }
}
