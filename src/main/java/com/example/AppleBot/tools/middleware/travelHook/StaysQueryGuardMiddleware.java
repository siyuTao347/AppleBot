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
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * 酒店 stays MCP 企业级前置防护中间件：
 * 1. 单轮并发膨胀拦截 & 批量详情 max_hotels 上限保护
 * 2. 基础参数合规校验（query/entity_key、check_in/check_out 成对与顺序、远期窗口）
 * 3. 企业差标拦截（强制显式传 CNY、限制常规酒店 HOTELS）
 * 4. Redis 同会话防抖 + 全局速率限流 + 分布式熔断
 */
@Component
public class StaysQueryGuardMiddleware implements MiddlewareBase {

    private static final Set<String> STAYS_TOOLS =
            Set.of("search_hotels", "get_hotel_details", "search_hotels_with_details");
    private static final ZoneId CHINA_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_ADVANCE_DAYS = 330;
    private static final int MAX_CALLS_PER_TURN = 1;
    private static final int MAX_HOTELS_WITH_DETAILS = 3;

    private static final String ALLOWED_CURRENCY = "CNY";
    private static final Set<String> KNOWN_PROPERTY_TYPES = Set.of("HOTELS", "VACATION_RENTALS");
    private static final String ALLOWED_PROPERTY_TYPE = "HOTELS";

    private static final Duration DEDUPE_WINDOW = Duration.ofSeconds(30);
    private static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    private static final Duration CIRCUIT_OPEN_DURATION = Duration.ofSeconds(60);
    private static final long GLOBAL_RATE_LIMIT_PER_MINUTE = 20L;

    private static final String DEDUPE_KEY_PREFIX = "applebot:mcp:stays:dedupe:";
    private static final String CIRCUIT_FAIL_KEY = "applebot:mcp:stays:cb:failures";
    private static final String CIRCUIT_OPEN_KEY = "applebot:mcp:stays:cb:open";
    private static final String GLOBAL_RATE_LIMIT_KEY = "applebot:mcp:stays:rate:global";

    private final McpQueryGuardSupport guardSupport;

    public StaysQueryGuardMiddleware(RedissonClient redissonClient) {
        this.guardSupport = new McpQueryGuardSupport(
                redissonClient,
                "stays 酒店",
                STAYS_TOOLS,
                DEDUPE_KEY_PREFIX,
                DEDUPE_WINDOW,
                CIRCUIT_FAIL_KEY,
                CIRCUIT_OPEN_KEY,
                CIRCUIT_FAILURE_THRESHOLD,
                CIRCUIT_OPEN_DURATION,
                Set.of("currency", "property_type", "sort_by"),
                Set.of());
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        if (input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }
        boolean hasStaysTool = input.toolCalls().stream()
                .anyMatch(call -> STAYS_TOOLS.contains(call.getName()));
        if (!hasStaysTool) {
            return next.apply(input);
        }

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
        int staysCallsInTurn = 0;

        for (ToolUseBlock call : calls) {
            if (!STAYS_TOOLS.contains(call.getName())) {
                allowed.add(call);
                continue;
            }
            staysCallsInTurn++;
            if (staysCallsInTurn > MAX_CALLS_PER_TURN) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(
                        agent, ctx, call,
                        "酒店查询未执行：单轮对话最多允许发起 " + MAX_CALLS_PER_TURN
                                + " 次酒店查询，请勿并发拆分多轮请求；筛选多家酒店请使用单次 search_hotels。"));
                continue;
            }

            Optional<String> rejectionReason = validateParams(call.getName(), call.getInput())
                    .or(() -> validateTravelPolicy(call.getInput()));
            if (rejectionReason.isPresent()) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(agent, ctx, call, rejectionReason.get()));
                continue;
            }

            if (guardSupport.isDuplicateQuery(ctx, call)) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(
                        agent, ctx, call,
                        "酒店查询未执行：30 秒内已查询过相同酒店条件，请直接参考前一次查询结果。"));
                continue;
            }

            if (guardSupport.isGlobalRateLimited(GLOBAL_RATE_LIMIT_KEY, GLOBAL_RATE_LIMIT_PER_MINUTE)) {
                rejected.add(TravelOrderGuardMiddleware.rejectToolCall(
                        agent, ctx, call,
                        "酒店查询未执行：当前酒店查询已触发全局限流保护，请稍后再试。"));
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
            case "search_hotels" -> requireText(safeArgs, "query", "酒店查询未执行：query（城市或酒店关键词）不能为空。")
                    .or(() -> validateOptionalStayDates(safeArgs, today, maxDate));
            case "get_hotel_details" -> requireText(safeArgs, "entity_key", "酒店详情查询未执行：entity_key 不能为空，请先通过 search_hotels 获取。")
                    .or(() -> validateRequiredStayDates(safeArgs, today, maxDate));
            case "search_hotels_with_details" -> requireText(safeArgs, "query", "酒店详情检索未执行：query（城市或酒店关键词）不能为空。")
                    .or(() -> validateRequiredStayDates(safeArgs, today, maxDate))
                    .or(() -> validateMaxHotels(safeArgs));
            default -> Optional.empty();
        };
    }

    private Optional<String> validateTravelPolicy(Map<String, Object> args) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;

        // stays MCP 默认 currency=USD；必须显式传 CNY，防止 price_max 和报价按美元口径错算
        String currency = McpQueryGuardSupport.textOf(safeArgs.get("currency"));
        if (!ALLOWED_CURRENCY.equalsIgnoreCase(currency)) {
            return Optional.of("酒店查询未执行：stays MCP 默认币种为 USD，企业差旅比价与入账必须显式传入 currency=\"CNY\"。");
        }

        String propertyType = McpQueryGuardSupport.textOf(safeArgs.get("property_type"));
        if (StringUtils.hasText(propertyType)) {
            String normalized = propertyType.toUpperCase(Locale.ROOT);
            if (!KNOWN_PROPERTY_TYPES.contains(normalized)) {
                return Optional.of("酒店查询未执行：不支持的房源类型「" + propertyType
                        + "」，合法值为 HOTELS 或 VACATION_RENTALS。");
            }
            // shortcut: 默认全员按常规酒店差标拦截度假短租，接入审批特批标记后按需放行
            if (!ALLOWED_PROPERTY_TYPE.equals(normalized)) {
                return Optional.of("酒店查询未执行：根据企业差旅标准，默认仅支持查询常规酒店（HOTELS），"
                        + "暂不支持度假短租/民宿（VACATION_RENTALS）。");
            }
        }
        return Optional.empty();
    }

    private Optional<String> validateMaxHotels(Map<String, Object> args) {
        String raw = McpQueryGuardSupport.textOf(args.get("max_hotels"));
        if (!StringUtils.hasText(raw)) {
            return Optional.empty();
        }
        int maxHotels;
        try {
            maxHotels = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return Optional.of("酒店查询未执行：max_hotels 必须为 1 至 " + MAX_HOTELS_WITH_DETAILS + " 之间的整数。");
        }
        if (maxHotels < 1 || maxHotels > MAX_HOTELS_WITH_DETAILS) {
            return Optional.of("酒店查询未执行：search_hotels_with_details 的 max_hotels 单次仅允许 1～"
                    + MAX_HOTELS_WITH_DETAILS + " 家（避免放大请求触发限流）；更多酒店请先用 search_hotels 获取列表。");
        }
        return Optional.empty();
    }

    private Optional<String> requireText(Map<String, Object> args, String key, String errorMsg) {
        return StringUtils.hasText(McpQueryGuardSupport.textOf(args.get(key)))
                ? Optional.empty()
                : Optional.of(errorMsg);
    }

    private Optional<String> validateOptionalStayDates(Map<String, Object> args, LocalDate today, LocalDate maxDate) {
        String checkIn = McpQueryGuardSupport.textOf(args.get("check_in"));
        String checkOut = McpQueryGuardSupport.textOf(args.get("check_out"));
        if (!StringUtils.hasText(checkIn) && !StringUtils.hasText(checkOut)) {
            return Optional.empty();
        }
        if (!StringUtils.hasText(checkIn) || !StringUtils.hasText(checkOut)) {
            return Optional.of("酒店查询未执行：传入 check_in 时必须同时传入 check_out（yyyy-MM-dd），或两者均留空以查询弹性日期。");
        }
        return validateDatePair(checkIn, checkOut, today, maxDate);
    }

    private Optional<String> validateRequiredStayDates(Map<String, Object> args, LocalDate today, LocalDate maxDate) {
        String checkIn = McpQueryGuardSupport.textOf(args.get("check_in"));
        String checkOut = McpQueryGuardSupport.textOf(args.get("check_out"));
        if (!StringUtils.hasText(checkIn) || !StringUtils.hasText(checkOut)) {
            return Optional.of("酒店查询未执行：check_in 与 check_out 均为必填项（yyyy-MM-dd 格式）。");
        }
        return validateDatePair(checkIn, checkOut, today, maxDate);
    }

    private Optional<String> validateDatePair(String checkInText, String checkOutText,
                                            LocalDate today, LocalDate maxDate) {
        McpQueryGuardSupport.DateCheck checkIn = McpQueryGuardSupport.parseWindowDate(
                checkInText, "check_in", today, maxDate, "酒店查询未执行", MAX_ADVANCE_DAYS);
        if (checkIn.error().isPresent()) {
            return checkIn.error();
        }
        McpQueryGuardSupport.DateCheck checkOut = McpQueryGuardSupport.parseWindowDate(
                checkOutText, "check_out", today, maxDate, "酒店查询未执行", MAX_ADVANCE_DAYS);
        if (checkOut.error().isPresent()) {
            return checkOut.error();
        }
        if (!checkOut.date().isAfter(checkIn.date())) {
            return Optional.of("酒店查询未执行：离店日期 check_out 必须晚于入住日期 check_in（至少入住 1 晚）。");
        }
        return Optional.empty();
    }
}
