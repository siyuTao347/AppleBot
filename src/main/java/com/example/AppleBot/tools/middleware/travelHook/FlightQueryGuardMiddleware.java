package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RateIntervalUnit;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 机票 fli MCP 企业级前置防护中间件：
 * 1. 单轮并发膨胀拦截（合并多机场与往返查询）
 * 2. 基础参数合规校验（IATA 三字码、日期窗口、起止不同）
 * 3. 企业差标拦截（舱位与 CNY 币种）
 * 4. Redis 同会话防抖 + 全局速率限流 + 分布式熔断
 */
@Slf4j
@Component
public class FlightQueryGuardMiddleware implements MiddlewareBase {

    private static final Set<String> FLIGHT_TOOLS =
            Set.of("search_flights", "search_dates", "search_explore");
    private static final Pattern IATA_SINGLE_PATTERN = Pattern.compile("^[A-Za-z]{3}$");
    private static final ZoneId CHINA_ZONE = ZoneId.of("Asia/Shanghai");
    // 民航常见远期售票窗口约 11 个月，切勿照抄 12306 的 15 天预售期
    private static final int MAX_ADVANCE_DAYS = 330;
    private static final int MAX_CALLS_PER_TURN = 1;

    private static final Set<String> KNOWN_CABIN_CLASSES =
            Set.of("ECONOMY", "PREMIUM_ECONOMY", "BUSINESS", "FIRST");
    private static final List<String> CABIN_ARG_KEYS = List.of("cabin_class", "seat_type", "seatType");
    private static final String ALLOWED_CABIN_DEFAULT = "ECONOMY";
    private static final String ALLOWED_CURRENCY = "CNY";

    private static final Duration DEDUPE_WINDOW = Duration.ofSeconds(30);
    private static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    private static final Duration CIRCUIT_OPEN_DURATION = Duration.ofSeconds(60);
    private static final long GLOBAL_RATE_LIMIT_PER_MINUTE = 20L;

    private static final String DEDUPE_KEY_PREFIX = "applebot:mcp:flight:dedupe:";
    private static final String CIRCUIT_FAIL_KEY = "applebot:mcp:flight:cb:failures";
    private static final String CIRCUIT_OPEN_KEY = "applebot:mcp:flight:cb:open";
    private static final String GLOBAL_RATE_LIMIT_KEY = "applebot:mcp:flight:rate:global";

    private final RedissonClient redissonClient;
    private final McpQueryGuardSupport guardSupport;

    public FlightQueryGuardMiddleware(RedissonClient redissonClient) {
        this.redissonClient = redissonClient;
        this.guardSupport = new McpQueryGuardSupport(
                redissonClient,
                "fli 机票",
                FLIGHT_TOOLS,
                DEDUPE_KEY_PREFIX,
                DEDUPE_WINDOW,
                CIRCUIT_FAIL_KEY,
                CIRCUIT_OPEN_KEY,
                CIRCUIT_FAILURE_THRESHOLD,
                CIRCUIT_OPEN_DURATION,
                Set.of("cabin_class", "seat_type", "seatType", "currency"),
                Set.of("origin", "destination"));
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        if (input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }
        boolean hasFlightTool = input.toolCalls().stream()
                .anyMatch(call -> FLIGHT_TOOLS.contains(call.getName()));
        if (!hasFlightTool) {
            return next.apply(input);
        }

        // 切到弹性线程池执行校验与 Redis 操作，避免阻塞响应式事件线程
        return Mono.fromCallable(() -> partitionCalls(agent, ctx, input.toolCalls()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(result -> guardSupport.emitCalls(result, input, next));
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        return guardSupport.filterWhenCircuitOpen(input, next);
    }

    private McpQueryGuardSupport.PartitionResult partitionCalls(
            Agent agent, RuntimeContext ctx, List<ToolUseBlock> calls) {
        List<ToolUseBlock> allowed = new ArrayList<>();
        List<Flux<AgentEvent>> rejected = new ArrayList<>();
        int flightCallsInTurn = 0;

        for (ToolUseBlock call : calls) {
            if (!FLIGHT_TOOLS.contains(call.getName())) {
                allowed.add(call);
                continue;
            }
            flightCallsInTurn++;
            if (flightCallsInTurn > MAX_CALLS_PER_TURN) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(
                        agent, ctx, call,
                        "机票查询未执行：单轮对话最多允许发起 " + MAX_CALLS_PER_TURN
                                + " 次机票查询，请勿并发拆分多机场或往返航线；多机场请用英文逗号合并（如 PEK,PKX），往返请使用 return_date 参数。"));
                continue;
            }

            Optional<String> rejectionReason = validateParams(call.getName(), call.getInput())
                    .or(() -> validateTravelPolicy(call.getInput()));
            if (rejectionReason.isPresent()) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(agent, ctx, call, rejectionReason.get()));
                continue;
            }

            // 防抖命中直接拦截，避免同一重复查询白白消耗全局限流令牌
            if (guardSupport.isDuplicateQuery(ctx, call)) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(
                        agent, ctx, call,
                        "机票查询未执行：30 秒内已查询过相同航线、日期与筛选条件，请直接参考前一次查询结果。"));
                continue;
            }

            if (isGlobalRateLimited()) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(
                        agent, ctx, call,
                        "机票查询未执行：当前机票查询已触发全局限流保护，请稍后再试或优先参考高铁车次。"));
                continue;
            }

            allowed.add(call);
        }

        return new McpQueryGuardSupport.PartitionResult(allowed, rejected);
    }

    private Optional<String> validateParams(String toolName, Map<String, Object> args) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        LocalDate today = LocalDate.now(CHINA_ZONE);
        LocalDate maxDate = today.plusDays(MAX_ADVANCE_DAYS);

        return switch (toolName) {
            case "search_flights" -> validateOriginAndDestination(safeArgs)
                    .or(() -> validateSearchFlightsDates(safeArgs, today, maxDate));
            case "search_dates" -> validateOriginAndDestination(safeArgs)
                    .or(() -> validateDateRange(safeArgs, "start_date", "end_date", today, maxDate));
            case "search_explore" -> validateOriginOnly(safeArgs)
                    .or(() -> parseWindowDate(safeArgs.get("departure_date"), "departure_date", today, maxDate).error());
            default -> Optional.empty();
        };
    }

    private Optional<String> validateTravelPolicy(Map<String, Object> args) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;

        String cabin = firstNonBlank(safeArgs, CABIN_ARG_KEYS);
        if (StringUtils.hasText(cabin)) {
            String normalizedCabin = cabin.toUpperCase(Locale.ROOT);
            if (!KNOWN_CABIN_CLASSES.contains(normalizedCabin)) {
                return Optional.of("机票查询未执行：不支持的舱位等级「" + cabin
                        + "」，合法值为 ECONOMY、PREMIUM_ECONOMY、BUSINESS 或 FIRST。");
            }
            // shortcut: 默认全员按经济舱差标拦截，接入员工职级或审批特批标记后改为按人放行
            if (!ALLOWED_CABIN_DEFAULT.equals(normalizedCabin)) {
                return Optional.of("机票查询未执行：根据企业差旅标准，航班默认仅支持查询经济舱（ECONOMY）；"
                        + "如需查询更高舱位（" + normalizedCabin + "），请先在差旅单备注并取得审批特批。");
            }
        }

        String currency = McpQueryGuardSupport.textOf(safeArgs.get("currency"));
        if (StringUtils.hasText(currency) && !ALLOWED_CURRENCY.equalsIgnoreCase(currency)) {
            return Optional.of("机票查询未执行：企业差旅比价与入账统一使用 CNY（人民币），请传入 CNY 或留空默认。");
        }
        return Optional.empty();
    }

    private boolean isGlobalRateLimited() {
        try {
            RRateLimiter limiter = redissonClient.getRateLimiter(GLOBAL_RATE_LIMIT_KEY);
            limiter.trySetRate(RateType.OVERALL, GLOBAL_RATE_LIMIT_PER_MINUTE, 1L, RateIntervalUnit.MINUTES);
            return !limiter.tryAcquire();
        } catch (Exception e) {
            log.warn("fli 机票全局限流检查失败，已放行: {}", e.getMessage());
            return false;
        }
    }

    private Optional<String> validateOriginOnly(Map<String, Object> args) {
        Set<String> origins = parseIataCodes(args.get("origin"));
        if (origins.isEmpty()) {
            return Optional.of("航班探索未执行：origin 必须传 3 位标准 IATA 机场/城市三字码（如 PEK、SHA）。");
        }
        return Optional.empty();
    }

    private Optional<String> validateOriginAndDestination(Map<String, Object> args) {
        Set<String> origins = parseIataCodes(args.get("origin"));
        Set<String> destinations = parseIataCodes(args.get("destination"));
        if (origins.isEmpty() || destinations.isEmpty()) {
            return Optional.of("机票查询未执行：origin 与 destination 必须传 3 位标准 IATA 三字码（多机场用英文逗号分隔，如 PEK,PKX），禁止传中文城市名或火车站电报码。");
        }
        if (!Collections.disjoint(origins, destinations)) {
            return Optional.of("机票查询未执行：出发机场与到达机场不能相同或存在重叠，请核对后再查。");
        }
        return Optional.empty();
    }

    private Optional<String> validateSearchFlightsDates(Map<String, Object> args, LocalDate today, LocalDate maxDate) {
        DateCheck dep = parseWindowDate(args.get("departure_date"), "departure_date", today, maxDate);
        if (dep.error().isPresent()) {
            return dep.error();
        }
        String returnText = McpQueryGuardSupport.textOf(args.get("return_date"));
        if (!StringUtils.hasText(returnText)) {
            return Optional.empty();
        }
        DateCheck ret = parseWindowDate(returnText, "return_date", today, maxDate);
        if (ret.error().isPresent()) {
            return ret.error();
        }
        if (ret.date().isBefore(dep.date())) {
            return Optional.of("机票查询未执行：返程日期 return_date 不能早于出发日期 departure_date。");
        }
        return Optional.empty();
    }

    private Optional<String> validateDateRange(Map<String, Object> args, String startKey, String endKey,
                                               LocalDate today, LocalDate maxDate) {
        DateCheck start = parseWindowDate(args.get(startKey), startKey, today, maxDate);
        if (start.error().isPresent()) {
            return start.error();
        }
        DateCheck end = parseWindowDate(args.get(endKey), endKey, today, maxDate);
        if (end.error().isPresent()) {
            return end.error();
        }
        if (end.date().isBefore(start.date())) {
            return Optional.of("低价日历查询未执行：" + endKey + " 不能早于 " + startKey + "。");
        }
        return Optional.empty();
    }

    private DateCheck parseWindowDate(Object raw, String field, LocalDate today, LocalDate maxDate) {
        String text = McpQueryGuardSupport.textOf(raw);
        LocalDate date;
        try {
            date = LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            return DateCheck.fail("机票查询未执行：" + field + " 必须为 yyyy-MM-dd 格式。");
        }
        if (date.isBefore(today) || date.isAfter(maxDate)) {
            return DateCheck.fail("机票查询未执行：" + field + " 必须在今天至未来 "
                    + MAX_ADVANCE_DAYS + " 天内（" + today + " 至 " + maxDate + "）。");
        }
        return DateCheck.ok(date);
    }

    private Set<String> parseIataCodes(Object raw) {
        String text = McpQueryGuardSupport.textOf(raw);
        if (!StringUtils.hasText(text)) {
            return Set.of();
        }
        String[] parts = text.split(",");
        Set<String> codes = new HashSet<>();
        for (String part : parts) {
            String code = part.trim().toUpperCase(Locale.ROOT);
            if (!IATA_SINGLE_PATTERN.matcher(code).matches()) {
                return Set.of();
            }
            codes.add(code);
        }
        return codes;
    }

    private String firstNonBlank(Map<String, Object> args, List<String> keys) {
        for (String key : keys) {
            String value = McpQueryGuardSupport.textOf(args.get(key));
            if (StringUtils.hasText(value)) {
                return value;
            }
        }
        return "";
    }

    private record DateCheck(LocalDate date, Optional<String> error) {
        static DateCheck ok(LocalDate date) {
            return new DateCheck(date, Optional.empty());
        }
        static DateCheck fail(String msg) {
            return new DateCheck(null, Optional.of(msg));
        }
    }
}
