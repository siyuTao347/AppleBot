package com.example.AppleBot.tools.planner;

import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.SearchCandidateBundle;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
import com.example.AppleBot.tools.policy.TravelPolicy;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * 确定性行程规划的并行查数门面：直连 12306/fli/stays MCP，共用 Redis 限流与熔断并旁路缓存候选集。
 */
@Slf4j
@Component
public class TravelSearchFacade {

    private static final int TRAIN_PRESALE_DAYS = 15;
    private static final int ADVANCE_WINDOW_DAYS = 330;
    private static final Duration TRAIN_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration FLIGHT_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration STAYS_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration BUNDLE_TTL = Duration.ofMinutes(30);

    private static final Map<String, String> CITY_TELECODES = Map.ofEntries(
            Map.entry("北京", "BJP"), Map.entry("上海", "SHH"), Map.entry("广州", "GZQ"),
            Map.entry("深圳", "SZQ"), Map.entry("杭州", "HZH"), Map.entry("成都", "CDW"),
            Map.entry("武汉", "WHN"), Map.entry("西安", "XAY"), Map.entry("南京", "NJH"),
            Map.entry("重庆", "CQW"), Map.entry("苏州", "SZH"), Map.entry("天津", "TJP"),
            Map.entry("长沙", "CSQ"), Map.entry("郑州", "ZZF"), Map.entry("厦门", "XMS"),
            Map.entry("青岛", "QDK"), Map.entry("大连", "DLT"), Map.entry("沈阳", "SYT"),
            Map.entry("合肥", "HFH"), Map.entry("福州", "FZS"), Map.entry("昆明", "KMM"),
            Map.entry("哈尔滨", "HBB"), Map.entry("无锡", "WXH"), Map.entry("宁波", "NGH")
    );

    private static final Map<String, String> CITY_IATA_CODES = Map.ofEntries(
            Map.entry("北京", "PEK,PKX"), Map.entry("上海", "SHA,PVG"), Map.entry("广州", "CAN"),
            Map.entry("深圳", "SZX"), Map.entry("杭州", "HGH"), Map.entry("成都", "CTU,TFU"),
            Map.entry("武汉", "WUH"), Map.entry("西安", "XIY"), Map.entry("南京", "NKG"),
            Map.entry("重庆", "CKG"), Map.entry("长沙", "CSX"), Map.entry("郑州", "CGO"),
            Map.entry("厦门", "XMN"), Map.entry("青岛", "TAO"), Map.entry("大连", "DLC"),
            Map.entry("沈阳", "SHE"), Map.entry("合肥", "HFE"), Map.entry("福州", "FOC"),
            Map.entry("昆明", "KMG"), Map.entry("哈尔滨", "HRB"), Map.entry("海口", "HAK"),
            Map.entry("三亚", "SYX"), Map.entry("贵阳", "KWE"), Map.entry("南宁", "NNG"),
            Map.entry("乌鲁木齐", "URC"), Map.entry("呼和浩特", "HET"), Map.entry("兰州", "LHW"),
            Map.entry("银川", "INC"), Map.entry("西宁", "XNN"), Map.entry("拉萨", "LXA"),
            Map.entry("太原", "TYN"), Map.entry("石家庄", "SJW"), Map.entry("长春", "CGQ"),
            Map.entry("南昌", "KHN"), Map.entry("天津", "TSN"), Map.entry("宁波", "NGB"),
            Map.entry("温州", "WNZ"), Map.entry("无锡", "WUX"), Map.entry("珠海", "ZUH")
    );

    private final McpClientWrapper trainMcpClient;
    private final McpClientWrapper flightMcpClient;
    private final McpClientWrapper staysMcpClient;
    private final SearchCandidateStore candidateStore;
    private final SearchResultConverter converter;
    private final McpQueryGuardSupport trainGuard;
    private final McpQueryGuardSupport flightGuard;
    private final McpQueryGuardSupport staysGuard;

    @Autowired
    public TravelSearchFacade(
            @Autowired(required = false) @Qualifier("train12306McpClient") McpClientWrapper trainMcpClient,
            @Autowired(required = false) @Qualifier("flightMcpClient") McpClientWrapper flightMcpClient,
            @Autowired(required = false) @Qualifier("staysMcpClient") McpClientWrapper staysMcpClient,
            SearchCandidateStore candidateStore,
            SearchResultConverter converter,
            @Autowired(required = false) RedissonClient redissonClient) {
        this.trainMcpClient = trainMcpClient;
        this.flightMcpClient = flightMcpClient;
        this.staysMcpClient = staysMcpClient;
        this.candidateStore = candidateStore;
        this.converter = converter;
        this.trainGuard = McpQueryGuardSupport.forTrain(redissonClient);
        this.flightGuard = McpQueryGuardSupport.forFlight(redissonClient);
        this.staysGuard = McpQueryGuardSupport.forStays(redissonClient);
    }

    public SearchCandidateBundle searchCandidates(
            String userId,
            TravelOrderRespVO order,
            String transportPref,
            String hotelAreaHint,
            boolean forceRefresh) {
        LocalDateTime now = LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE);
        if (order == null || order.getStartDate() == null
                || !StringUtils.hasText(order.getOriginCity())
                || !StringUtils.hasText(order.getDestCity())) {
            return new SearchCandidateBundle(
                    List.of(), List.of(), List.of(),
                    List.of("差旅单起止城市或出发日期不完整，无法检索实时方案"),
                    now, now);
        }

        String originCity = SearchResultConverter.normalizeCityName(order.getOriginCity());
        String destCity = SearchResultConverter.normalizeCityName(order.getDestCity());
        LocalDate startDate = order.getStartDate();
        LocalDate endDate = order.getEndDate();
        if (endDate != null && endDate.isBefore(startDate)) {
            return new SearchCandidateBundle(
                    List.of(), List.of(), List.of(),
                    List.of("差旅单返程日期早于出发日期，无法检索实时方案"),
                    now, now);
        }
        String queryHash = SearchCandidateStore.buildQueryHash(
                originCity, destCity, startDate, endDate, transportPref, hotelAreaHint);

        if (!forceRefresh && candidateStore != null) {
            Optional<SearchCandidateBundle> cached = candidateStore.get(userId, order.getOrderNo(), queryHash);
            if (cached.isPresent()) {
                return cached.get();
            }
        }

        LocalDate today = now.toLocalDate();
        // 当日往返（endDate == startDate）仍需查询返程交通，仅住宿晚数为 0
        boolean hasReturn = endDate != null;
        long nights = hasReturn && endDate.isAfter(startDate) ? ChronoUnit.DAYS.between(startDate, endDate) : 0L;

        List<String> notes = new ArrayList<>();
        boolean wantTrain = !"FLIGHT".equalsIgnoreCase(transportPref);
        boolean wantFlight = !"TRAIN".equalsIgnoreCase(transportPref);

        Map<String, String> stationCodes = wantTrain
                ? resolveTrainStations(originCity, destCity, startDate, hasReturn ? endDate : null, today)
                : Map.of();

        Mono<ChannelFetch<TransportCandidate>> outTrainMono = prepareTrainLeg(
                "去程高铁", wantTrain, stationCodes.get(originCity), stationCodes.get(destCity),
                startDate, today);
        Mono<ChannelFetch<TransportCandidate>> inTrainMono = hasReturn
                ? prepareTrainLeg("返程高铁", wantTrain, stationCodes.get(destCity), stationCodes.get(originCity),
                        endDate, today)
                : Mono.just(ChannelFetch.empty());

        Mono<ChannelFetch<TransportCandidate>> outFlightMono = prepareFlightLeg(
                "去程机票", wantFlight, originCity, destCity, startDate, today);
        Mono<ChannelFetch<TransportCandidate>> inFlightMono = hasReturn
                ? prepareFlightLeg("返程机票", wantFlight, destCity, originCity, endDate, today)
                : Mono.just(ChannelFetch.empty());

        Mono<ChannelFetch<HotelCandidate>> staysMono = nights > 0
                ? prepareStays(destCity, hotelAreaHint, startDate, endDate, (int) nights, today)
                : Mono.just(ChannelFetch.empty());

        SearchCandidateBundle fetched = Mono.zip(outTrainMono, inTrainMono, outFlightMono, inFlightMono, staysMono)
                .map(tuple -> {
                    List<TransportCandidate> outbound = new ArrayList<>();
                    outbound.addAll(tuple.getT1().items());
                    outbound.addAll(tuple.getT3().items());

                    List<TransportCandidate> inbound = new ArrayList<>();
                    inbound.addAll(tuple.getT2().items());
                    inbound.addAll(tuple.getT4().items());

                    List<HotelCandidate> hotels = List.copyOf(tuple.getT5().items());

                    notes.addAll(tuple.getT1().notes());
                    notes.addAll(tuple.getT2().notes());
                    notes.addAll(tuple.getT3().notes());
                    notes.addAll(tuple.getT4().notes());
                    notes.addAll(tuple.getT5().notes());

                    LocalDateTime fetchedAt = LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE);
                    return new SearchCandidateBundle(
                            List.copyOf(outbound),
                            List.copyOf(inbound),
                            hotels,
                            List.copyOf(notes),
                            fetchedAt,
                            fetchedAt.plus(BUNDLE_TTL));
                })
                .block();

        if (fetched != null && candidateStore != null && hasAnyCandidate(fetched)) {
            candidateStore.put(userId, order.getOrderNo(), queryHash, fetched);
        }
        return fetched != null ? fetched : new SearchCandidateBundle(
                List.of(), List.of(), List.of(), List.copyOf(notes), now, now);
    }

    private Map<String, String> resolveTrainStations(
            String originCity, String destCity, LocalDate startDate, LocalDate endDate, LocalDate today) {
        Map<String, String> map = new LinkedHashMap<>();
        putIfKnownStation(map, originCity);
        putIfKnownStation(map, destCity);
        boolean startEligible = !startDate.isBefore(today) && !startDate.isAfter(today.plusDays(TRAIN_PRESALE_DAYS - 1));
        boolean endEligible = endDate != null && !endDate.isBefore(today) && !endDate.isAfter(today.plusDays(TRAIN_PRESALE_DAYS - 1));
        if ((map.containsKey(originCity) && map.containsKey(destCity))
                || (!startEligible && !endEligible)
                || trainMcpClient == null
                || trainGuard.isCircuitOpen()) {
            return map;
        }
        try {
            McpSchema.CallToolResult result = ensureInitialized(trainMcpClient)
                    .then(Mono.defer(() -> trainMcpClient.callTool(
                            "get-station-code-of-citys",
                            Map.of("citys", originCity + "|" + destCity))))
                    .timeout(TRAIN_TIMEOUT)
                    .block();
            String text = converter.extractText(result);
            boolean isError = result != null && Boolean.TRUE.equals(result.isError());
            trainGuard.recordDirectOutcome(isError, text);
            if (!isError) {
                map.putAll(converter.parseCityStationCodes(text));
            }
        } catch (Exception e) {
            trainGuard.recordDirectOutcome(true, e.getMessage());
            log.warn("查询 12306 城市车站电报码失败 ({} -> {}): {}", originCity, destCity, e.getMessage());
        }
        return map;
    }

    private static void putIfKnownStation(Map<String, String> target, String city) {
        String code = CITY_TELECODES.get(city);
        if (StringUtils.hasText(code)) {
            target.put(city, code);
        }
    }

    private Mono<ChannelFetch<TransportCandidate>> prepareTrainLeg(
            String legLabel, boolean enabled, String fromCode, String toCode, LocalDate date, LocalDate today) {
        if (!enabled) {
            return Mono.just(ChannelFetch.empty());
        }
        if (date.isBefore(today) || date.isAfter(today.plusDays(TRAIN_PRESALE_DAYS - 1))) {
            return Mono.just(ChannelFetch.noteOnly(legLabel + "：日期 " + date + " 超出 12306 "
                    + TRAIN_PRESALE_DAYS + " 天预售期，暂未查询火车票"));
        }
        if (!StringUtils.hasText(fromCode) || !StringUtils.hasText(toCode)) {
            return Mono.just(ChannelFetch.noteOnly(legLabel + "：未获取到车站电报码，已跳过火车票查询"));
        }
        Map<String, Object> args = Map.of(
                "fromStation", fromCode,
                "toStation", toCode,
                "date", date.toString());
        return callChannel(
                legLabel, trainMcpClient, trainGuard, "get-tickets", args, TRAIN_TIMEOUT,
                text -> converter.parseTrainTickets(text, date, "get-tickets"));
    }

    private Mono<ChannelFetch<TransportCandidate>> prepareFlightLeg(
            String legLabel, boolean enabled, String originCity, String destCity, LocalDate date, LocalDate today) {
        if (!enabled) {
            return Mono.just(ChannelFetch.empty());
        }
        if (date.isBefore(today) || date.isAfter(today.plusDays(ADVANCE_WINDOW_DAYS))) {
            return Mono.just(ChannelFetch.noteOnly(legLabel + "：日期 " + date + " 超出可售窗口，已跳过机票查询"));
        }
        String originIata = CITY_IATA_CODES.get(originCity);
        String destIata = CITY_IATA_CODES.get(destCity);
        if (!StringUtils.hasText(originIata) || !StringUtils.hasText(destIata)) {
            return Mono.just(ChannelFetch.noteOnly(legLabel + "：未匹配到机场三字码，已跳过机票查询"));
        }
        Map<String, Object> args = Map.of(
                "origin", originIata,
                "destination", destIata,
                "departure_date", date.toString(),
                "cabin_class", "ECONOMY",
                "currency", TravelPolicy.ALLOWED_CURRENCY);
        return callChannel(
                legLabel, flightMcpClient, flightGuard, "search_flights", args, FLIGHT_TIMEOUT,
                text -> converter.parseFlights(text, date, "search_flights"));
    }

    private Mono<ChannelFetch<HotelCandidate>> prepareStays(
            String destCity, String hotelAreaHint, LocalDate checkIn, LocalDate checkOut, int nights, LocalDate today) {
        if (checkIn.isBefore(today) || checkOut.isAfter(today.plusDays(ADVANCE_WINDOW_DAYS))) {
            return Mono.just(ChannelFetch.noteOnly("酒店查询：入离日期超出可售窗口，已改用差标参考预算"));
        }
        String query = StringUtils.hasText(hotelAreaHint)
                ? destCity + " " + hotelAreaHint.trim()
                : destCity;
        Map<String, Object> args = Map.of(
                "query", query,
                "currency", TravelPolicy.ALLOWED_CURRENCY,
                "property_type", "HOTELS",
                "adults", 1,
                "check_in", checkIn.toString(),
                "check_out", checkOut.toString(),
                "sort_by", "LOWEST_PRICE");
        return callChannel(
                "酒店查询", staysMcpClient, staysGuard, "search_hotels", args, STAYS_TIMEOUT,
                text -> converter.parseHotels(text, nights, "search_hotels"));
    }

    private <T> Mono<ChannelFetch<T>> callChannel(
            String label,
            McpClientWrapper client,
            McpQueryGuardSupport guard,
            String toolName,
            Map<String, Object> args,
            Duration timeout,
            Function<String, List<T>> parser) {
        if (client == null) {
            return Mono.just(ChannelFetch.noteOnly(label + "：未启用对应 MCP 服务，已降级跳过"));
        }
        if (guard.isCircuitOpen()) {
            return Mono.just(ChannelFetch.noteOnly(label + "：上游通道熔断保护中，已降级跳过"));
        }
        if (guard.tryAcquireGlobalRateLimit()) {
            return Mono.just(ChannelFetch.noteOnly(label + "：触发全局限流保护，已降级跳过"));
        }
        return ensureInitialized(client)
                .then(Mono.defer(() -> client.callTool(toolName, args)))
                .timeout(timeout)
                .map(result -> {
                    String text = converter.extractText(result);
                    boolean isError = result != null && Boolean.TRUE.equals(result.isError());
                    boolean softFailure = McpQueryGuardSupport.isSoftFailure(text);
                    guard.recordDirectOutcome(isError, text);
                    if (isError || softFailure) {
                        return ChannelFetch.<T>noteOnly(label + "：上游返回限流或异常响应，已降级跳过");
                    }
                    List<T> parsed = parser.apply(text);
                    if (parsed.isEmpty()) {
                        return ChannelFetch.<T>noteOnly(label + "：未返回符合格式的可用候选");
                    }
                    return new ChannelFetch<>(parsed, List.of());
                })
                .onErrorResume(e -> {
                    guard.recordDirectOutcome(true, e.getMessage());
                    log.warn("{} 调用 MCP 失败: tool={}, err={}", label, toolName, e.getMessage());
                    return Mono.just(ChannelFetch.noteOnly(label + "：查询超时或异常，已降级跳过"));
                });
    }

    private static Mono<Void> ensureInitialized(McpClientWrapper client) {
        if (client.isInitialized()) {
            return Mono.empty();
        }
        Mono<Void> init = client.initialize();
        return init != null ? init : Mono.empty();
    }

    private static boolean hasAnyCandidate(SearchCandidateBundle bundle) {
        return !bundle.outbound().isEmpty() || !bundle.inbound().isEmpty() || !bundle.hotels().isEmpty();
    }

    private record ChannelFetch<T>(List<T> items, List<String> notes) {
        static <T> ChannelFetch<T> empty() {
            return new ChannelFetch<>(List.of(), List.of());
        }

        static <T> ChannelFetch<T> noteOnly(String note) {
            return new ChannelFetch<>(List.of(), List.of(note));
        }
    }
}
