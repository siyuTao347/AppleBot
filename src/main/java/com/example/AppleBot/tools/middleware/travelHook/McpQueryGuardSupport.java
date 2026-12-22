package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RBucket;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RateIntervalUnit;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 外部查询类 MCP（12306 / fli 机票 / stays 酒店等）共用的 Redis 防抖、限流、分布式熔断与校验支撑组件。
 */
@Slf4j
public final class McpQueryGuardSupport {

    public static final ZoneId CHINA_ZONE = ZoneId.of("Asia/Shanghai");

    private final String globalRateLimitKey;
    private final long globalRateLimitPerMinute;

    public record PartitionResult(List<ToolUseBlock> allowed, List<Flux<AgentEvent>> rejected) {}

    public record DateCheck(LocalDate date, Optional<String> error) {
        public static DateCheck ok(LocalDate date) { return new DateCheck(date, Optional.empty()); }
        public static DateCheck fail(String msg) { return new DateCheck(null, Optional.of(msg)); }
    }

    private static final int MAX_SOFT_FAILURE_SNIPPET_CHARS = 512;
    static final int MAX_TOOL_RESULT_CHARS = 16_000;
    private static final String TRIMMED_METADATA_KEY = "applebot.mcp_trimmed";
    // 部分 MCP 在返回限流/业务失败 JSON 时仍置 isError=false，需识别关键软错误字段以触发熔断。
    private static final Pattern SOFT_FAILURE_PATTERN = Pattern.compile(
            "\"success\"\\s*:\\s*false|TransientBatchExecuteError|HTTP\\s+429\\s+from\\s+endpoint");

    private final RedissonClient redissonClient;
    private final String label;
    private final Set<String> guardedTools;
    private final String dedupeKeyPrefix;
    private final Duration dedupeWindow;
    private final String circuitFailKey;
    private final String circuitOpenKey;
    private final int circuitFailureThreshold;
    private final Duration circuitOpenDuration;
    private final Set<String> uppercaseArgKeys;
    private final Set<String> commaSortedArgKeys;

    McpQueryGuardSupport(
            RedissonClient redissonClient,
            String label,
            Set<String> guardedTools,
            String dedupeKeyPrefix,
            Duration dedupeWindow,
            String circuitFailKey,
            String circuitOpenKey,
            int circuitFailureThreshold,
            Duration circuitOpenDuration,
            Set<String> uppercaseArgKeys,
            Set<String> commaSortedArgKeys,
            String globalRateLimitKey,
            long globalRateLimitPerMinute) {
        this.redissonClient = redissonClient;
        this.label = label;
        this.guardedTools = Set.copyOf(guardedTools);
        this.dedupeKeyPrefix = dedupeKeyPrefix;
        this.dedupeWindow = dedupeWindow;
        this.circuitFailKey = circuitFailKey;
        this.circuitOpenKey = circuitOpenKey;
        this.circuitFailureThreshold = circuitFailureThreshold;
        this.circuitOpenDuration = circuitOpenDuration;
        this.uppercaseArgKeys = Set.copyOf(uppercaseArgKeys);
        this.commaSortedArgKeys = Set.copyOf(commaSortedArgKeys);
        this.globalRateLimitKey = globalRateLimitKey;
        this.globalRateLimitPerMinute = globalRateLimitPerMinute;
    }

    public static McpQueryGuardSupport forTrain(RedissonClient redissonClient) {
        return new McpQueryGuardSupport(
                redissonClient,
                "12306",
                Set.of("get-tickets", "get-interline-tickets", "get-train-route-stations",
                        "get-station-code-by-names", "get-station-code-of-citys",
                        "get-stations-code-in-city", "get-station-by-telecode", "get-current-date"),
                "applebot:mcp:12306:dedupe:",
                Duration.ofSeconds(30),
                "applebot:mcp:12306:cb:failures",
                "applebot:mcp:12306:cb:open",
                3,
                Duration.ofSeconds(60),
                Set.of("fromStation", "toStation", "middleStation"),
                Set.of(),
                null,
                0L);
    }

    public static McpQueryGuardSupport forFlight(RedissonClient redissonClient) {
        return new McpQueryGuardSupport(
                redissonClient,
                "fli 机票",
                Set.of("search_flights", "search_dates", "search_explore"),
                "applebot:mcp:flight:dedupe:",
                Duration.ofSeconds(30),
                "applebot:mcp:flight:cb:failures",
                "applebot:mcp:flight:cb:open",
                3,
                Duration.ofSeconds(60),
                Set.of("cabin_class", "seat_type", "seatType", "currency"),
                Set.of("origin", "destination"),
                "applebot:mcp:flight:rate:global",
                20L);
    }

    public static McpQueryGuardSupport forStays(RedissonClient redissonClient) {
        return new McpQueryGuardSupport(
                redissonClient,
                "stays 酒店",
                Set.of("search_hotels", "get_hotel_details", "search_hotels_with_details"),
                "applebot:mcp:stays:dedupe:",
                Duration.ofSeconds(30),
                "applebot:mcp:stays:cb:failures",
                "applebot:mcp:stays:cb:open",
                3,
                Duration.ofSeconds(60),
                Set.of("currency", "property_type", "sort_by"),
                Set.of(),
                "applebot:mcp:stays:rate:global",
                20L);
    }

    Flux<AgentEvent> emitCalls(
            PartitionResult result,
            ActingInput originalInput,
            Function<ActingInput, Flux<AgentEvent>> next) {
        if (result.rejected().isEmpty()) {
            return observeCalls(() -> next.apply(originalInput));
        }
        Flux<AgentEvent> rejectionFlux = Flux.concat(result.rejected());
        if (result.allowed().isEmpty()) {
            return rejectionFlux;
        }
        return rejectionFlux.concatWith(observeCalls(() -> next.apply(new ActingInput(result.allowed()))));
    }

    Flux<AgentEvent> observeCalls(java.util.function.Supplier<Flux<AgentEvent>> downstream) {
        return Flux.defer(() -> {
            Map<String, StringBuilder> snippets = new ConcurrentHashMap<>();
            return downstream.get().doOnNext(event -> recordToolOutcomeAsync(event, snippets));
        });
    }

    Flux<AgentEvent> prepareReasoningInput(
            Agent agent,
            RuntimeContext ctx,
            ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
        if (state != null) {
            trimOversizedToolResults(state.contextMutable(), MAX_TOOL_RESULT_CHARS);
        }
        ReasoningInput effectiveInput = input;
        if (input != null && input.messages() != null && !input.messages().isEmpty()) {
            List<Msg> mutableView = new ArrayList<>(input.messages());
            if (trimOversizedToolResults(mutableView, MAX_TOOL_RESULT_CHARS)) {
                effectiveInput = new ReasoningInput(List.copyOf(mutableView), input.tools(), input.options());
            }
        }
        return filterWhenCircuitOpen(effectiveInput, next);
    }

    Flux<AgentEvent> filterWhenCircuitOpen(
            ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (input.tools() == null || input.tools().isEmpty()) {
            return next.apply(input);
        }
        return Mono.fromCallable(this::isCircuitOpen)
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(open -> {
                    if (!open) {
                        return next.apply(input);
                    }
                    List<ToolSchema> filtered = input.tools().stream()
                            .filter(tool -> !guardedTools.contains(tool.getName()))
                            .toList();
                    return next.apply(new ReasoningInput(input.messages(), filtered, input.options()));
                });
    }

    public boolean isCircuitOpen() {
        if (redissonClient == null) {
            return false;
        }
        try {
            return redissonClient.getBucket(circuitOpenKey, StringCodec.INSTANCE).isExists();
        } catch (Exception e) {
            log.warn("读取 {} 熔断状态失败，默认放行: {}", label, e.getMessage());
            return false;
        }
    }

    boolean isDuplicateQuery(RuntimeContext ctx, ToolUseBlock call) {
        if (redissonClient == null) {
            return false;
        }
        String userId = ctx != null && StringUtils.hasText(ctx.getUserId())
                ? ctx.getUserId().trim() : "anonymous";
        String sessionId = ctx != null && StringUtils.hasText(ctx.getSessionId())
                ? ctx.getSessionId().trim() : "global";
        // 按 userId:sessionId:toolName:argsHash 构造防抖 key，既按人/会话隔离又避免筛选条件变更被误杀
        String key = dedupeKeyPrefix + userId + ":" + sessionId + ":"
                + call.getName() + ":" + hashArgs(call.getInput());
        try {
            RBucket<String> bucket = redissonClient.getBucket(key, StringCodec.INSTANCE);
            return !bucket.setIfAbsent("1", dedupeWindow);
        } catch (Exception e) {
            log.warn("{} 查询防抖检查失败，已放行: {}", label, e.getMessage());
            return false;
        }
    }

    void recordToolOutcomeAsync(AgentEvent event, Map<String, StringBuilder> snippets) {
        if (event instanceof ToolResultTextDeltaEvent delta
                && guardedTools.contains(delta.getToolCallName())
                && StringUtils.hasText(delta.getToolCallId())
                && StringUtils.hasText(delta.getDelta())) {
            StringBuilder sb = snippets.computeIfAbsent(delta.getToolCallId(), ignored -> new StringBuilder());
            synchronized (sb) {
                int remaining = MAX_SOFT_FAILURE_SNIPPET_CHARS - sb.length();
                if (remaining > 0) {
                    String chunk = delta.getDelta();
                    sb.append(chunk, 0, Math.min(chunk.length(), remaining));
                }
            }
            return;
        }
        if (!(event instanceof ToolResultEndEvent end) || !guardedTools.contains(end.getToolCallName())) {
            return;
        }
        String snippet = "";
        if (StringUtils.hasText(end.getToolCallId())) {
            StringBuilder sb = snippets.remove(end.getToolCallId());
            if (sb != null) {
                synchronized (sb) {
                    snippet = sb.toString();
                }
            }
        }
        ToolResultState effectiveState = (end.getState() == ToolResultState.SUCCESS && isSoftFailure(snippet))
                ? ToolResultState.ERROR
                : end.getState();
        Mono.fromRunnable(() -> updateCircuitCounter(effectiveState))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();
    }

    public static boolean isSoftFailure(String snippet) {
        return StringUtils.hasText(snippet) && SOFT_FAILURE_PATTERN.matcher(snippet).find();
    }

    /** Java 侧直调 MCP 拿到结果后同步刷新分布式熔断状态（含软错误检测）。 */
    public void recordDirectOutcome(boolean isError, String responseText) {
        if (redissonClient == null) {
            return;
        }
        String snippet = "";
        if (StringUtils.hasText(responseText)) {
            snippet = responseText.substring(0, Math.min(responseText.length(), MAX_SOFT_FAILURE_SNIPPET_CHARS));
        }
        ToolResultState effectiveState = (isError || isSoftFailure(snippet))
                ? ToolResultState.ERROR
                : ToolResultState.SUCCESS;
        updateCircuitCounter(effectiveState);
    }

    public boolean tryAcquireGlobalRateLimit() {
        if (!StringUtils.hasText(globalRateLimitKey) || globalRateLimitPerMinute <= 0) {
            return false;
        }
        return isGlobalRateLimited(globalRateLimitKey, globalRateLimitPerMinute);
    }

    public boolean isGlobalRateLimited(String rateLimitKey, long maxPerMinute) {
        if (redissonClient == null) {
            return false;
        }
        try {
            RRateLimiter limiter = redissonClient.getRateLimiter(rateLimitKey);
            limiter.trySetRate(RateType.OVERALL, maxPerMinute, 1L, RateIntervalUnit.MINUTES);
            return !limiter.tryAcquire();
        } catch (Exception e) {
            log.warn("{} 全局限流检查失败，已放行: {}", label, e.getMessage());
            return false;
        }
    }

    public static DateCheck parseWindowDate(
            Object raw, String field, LocalDate today, LocalDate maxDate, String prefix, int maxAdvanceDays) {
        String text = textOf(raw);
        LocalDate date;
        try {
            date = LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            return DateCheck.fail(prefix + "：" + field + " 必须为 yyyy-MM-dd 格式。");
        }
        if (date.isBefore(today) || date.isAfter(maxDate)) {
            return DateCheck.fail(prefix + "：" + field + " 必须在今天至未来 "
                    + maxAdvanceDays + " 天内（" + today + " 至 " + maxDate + "）。");
        }
        return DateCheck.ok(date);
    }

    public static String firstNonBlank(Map<String, Object> args, List<String> keys) {
        for (String key : keys) {
            String value = textOf(args.get(key));
            if (StringUtils.hasText(value)) {
                return value;
            }
        }
        return "";
    }

    public static String textOf(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    public String hashArgs(Map<String, Object> args) {
        TreeMap<String, String> normalized = new TreeMap<>();
        if (args != null) {
            for (Map.Entry<String, Object> entry : args.entrySet()) {
                String k = entry.getKey();
                String v = textOf(entry.getValue());
                // 跳过空值参数，保证不传默认值与传空串算出一致的哈希
                if (!StringUtils.hasText(k) || !StringUtils.hasText(v)) {
                    continue;
                }
                if (commaSortedArgKeys.contains(k)) {
                    v = Arrays.stream(v.split(","))
                            .map(s -> s.trim().toUpperCase(Locale.ROOT))
                            .filter(StringUtils::hasText)
                            .sorted()
                            .collect(Collectors.joining(","));
                } else if (uppercaseArgKeys.contains(k)) {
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

    private void updateCircuitCounter(ToolResultState state) {
        if (redissonClient == null) {
            return;
        }
        try {
            RAtomicLong failures = redissonClient.getAtomicLong(circuitFailKey);
            if (state == ToolResultState.ERROR) {
                long count = failures.incrementAndGet();
                // 给失败计数加过期时间，避免历史偶发错误长期累加
                failures.expire(circuitOpenDuration);
                if (count >= circuitFailureThreshold) {
                    redissonClient.getBucket(circuitOpenKey, StringCodec.INSTANCE)
                            .set("1", circuitOpenDuration);
                    failures.delete();
                    log.warn("{} MCP 连续失败 {} 次，已触发分布式熔断 {} 秒",
                            label, count, circuitOpenDuration.toSeconds());
                }
            } else if (state == ToolResultState.SUCCESS) {
                failures.delete();
            }
        } catch (Exception e) {
            log.warn("更新 {} 熔断计数失败: {}", label, e.getMessage());
        }
    }

    /** 原地截断当前 MCP 超长工具结果，防止 10K–80K+ 响应撑爆上下文并规避本地磁盘驱逐。 */
    private boolean trimOversizedToolResults(List<Msg> messages, int maxChars) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        boolean anyChanged = false;
        for (int i = 0; i < messages.size(); i++) {
            Msg msg = messages.get(i);
            if (msg == null || msg.getContent() == null || msg.getContent().isEmpty()) {
                continue;
            }
            boolean msgChanged = false;
            List<ContentBlock> newBlocks = new ArrayList<>(msg.getContent().size());
            for (ContentBlock block : msg.getContent()) {
                if (block instanceof ToolResultBlock tr
                        && tr.getName() != null
                        && guardedTools.contains(tr.getName())
                        && !isTrimmed(tr)) {
                    String fullText = extractToolResultText(tr);
                    if (fullText.length() > maxChars) {
                        newBlocks.add(withTrimmedText(tr, truncateAtLineBoundary(fullText, maxChars)));
                        msgChanged = true;
                        continue;
                    }
                }
                newBlocks.add(block);
            }
            if (msgChanged) {
                messages.set(i, msg.withContent(List.copyOf(newBlocks)));
                anyChanged = true;
            }
        }
        return anyChanged;
    }

    private static boolean isTrimmed(ToolResultBlock tr) {
        return tr.getMetadata() != null && Boolean.TRUE.equals(tr.getMetadata().get(TRIMMED_METADATA_KEY));
    }

    private static String extractToolResultText(ToolResultBlock tr) {
        if (tr.getOutput() == null || tr.getOutput().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock out : tr.getOutput()) {
            if (out instanceof TextBlock tb && tb.getText() != null) {
                sb.append(tb.getText());
            }
        }
        return sb.toString();
    }

    private static ToolResultBlock withTrimmedText(ToolResultBlock tr, String trimmedText) {
        Map<String, Object> metadata = tr.getMetadata() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(tr.getMetadata());
        metadata.put(TRIMMED_METADATA_KEY, Boolean.TRUE);
        return new ToolResultBlock(
                tr.getId(),
                tr.getName(),
                List.of(TextBlock.builder().text(trimmedText).build()),
                metadata,
                tr.getState());
    }

    private static String truncateAtLineBoundary(String raw, int maxChars) {
        int cut = raw.lastIndexOf('\n', maxChars);
        if (cut < maxChars / 2) {
            cut = maxChars;
        }
        return raw.substring(0, cut)
                + "\n...(工具结果过长，已从 " + raw.length() + " 字符截断至 " + cut
                + " 字符；如需更精准结果请补充筛选条件如 price_max / sort_by 后重查)";
    }
}
