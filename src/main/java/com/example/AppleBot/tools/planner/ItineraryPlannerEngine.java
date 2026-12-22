package com.example.AppleBot.tools.planner;

import com.example.AppleBot.entity.record.EpisodicMemoryRecord;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import com.example.AppleBot.tools.planner.model.SearchCandidateBundle;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
import com.example.AppleBot.tools.policy.TravelPolicy;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 确定性行程规划计算引擎：负责硬差标过滤、组合算价、四维评分、Top 3 多样性筛选与异常降级。
 */
@Component
public class ItineraryPlannerEngine {

    private static final int MAX_LEG_POOL = 8;
    private static final int MAX_MODE_QUOTA = 4;
    private static final int MAX_HOTEL_POOL = 8;
    private static final int MAX_OVER_CAP_HOTELS = 4;
    private static final int MAX_OVER_BUDGET_OPTIONS = 2;
    private static final int DEFAULT_MAX_OPTIONS = 3;
    private static final int SAME_DAY_MIN_STAY_HOURS = 2;
    private static final double AVOID_TOTAL_PENALTY = 0.35;
    private static final Pattern ENTITY_STRIP_PATTERN = Pattern.compile("[\\s\\p{Punct}（）【】《》、，。·-]+");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter MEMORY_DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE;

    public record PlannedOption(
            String optionTag,
            String planSummary,
            BigDecimal totalAmount,
            boolean withinPolicy,
            ItineraryPlanDetail detail
    ) {}

    public record PlanningResult(
            boolean degradedToManual,
            List<PlannedOption> options,
            List<String> notes
    ) {}

    public PlanningResult plan(
            TravelOrderRespVO order,
            TravelPolicy policy,
            SearchCandidateBundle bundle,
            int maxOptions) {
        return plan(order, policy, bundle, maxOptions, List.of());
    }

    public PlanningResult plan(
            TravelOrderRespVO order,
            TravelPolicy policy,
            SearchCandidateBundle bundle,
            int maxOptions,
            List<EpisodicMemoryRecord> episodicMemories) {
        List<String> notes = new ArrayList<>();
        if (bundle != null && bundle.degradationNotes() != null) {
            notes.addAll(bundle.degradationNotes());
        }

        String invalidReason = validateOrder(order);
        if (invalidReason != null) {
            notes.add(invalidReason);
            return new PlanningResult(true, List.of(), List.copyOf(notes));
        }

        TravelPolicy effectivePolicy = policy != null
                ? policy
                : TravelPolicy.defaultForCity(order.getDestCity());
        int optionLimit = Math.max(1, Math.min(maxOptions <= 0 ? DEFAULT_MAX_OPTIONS : maxOptions, 5));
        List<EpisodicMemoryRecord> safeMemories = episodicMemories != null ? episodicMemories : List.of();

        long tripDays = resolveTripDays(order);
        int nights = resolveNights(order);
        BigDecimal totalBudgetCap = effectivePolicy.dailyTotalCap().multiply(BigDecimal.valueOf(tripDays));

        List<TransportCandidate> rawOutbound = bundle != null && bundle.outbound() != null
                ? bundle.outbound() : List.of();
        List<TransportCandidate> rawInbound = bundle != null && bundle.inbound() != null
                ? bundle.inbound() : List.of();
        List<HotelCandidate> rawHotels = bundle != null && bundle.hotels() != null
                ? bundle.hotels() : List.of();

        List<TransportCandidate> outboundPool = selectDiverseTransportPool(
                filterCompliantTransport(rawOutbound, effectivePolicy, notes), safeMemories);
        boolean hasReturnLeg = order.getEndDate() != null;
        List<TransportCandidate> inboundPool = hasReturnLeg
                ? selectDiverseTransportPool(filterCompliantTransport(rawInbound, effectivePolicy, notes), safeMemories)
                : Collections.singletonList(null);

        if (outboundPool.isEmpty() || (hasReturnLeg && inboundPool.isEmpty())) {
            notes.add("可用实时交通候选不足，已切换为手工规划兜底模式");
            return new PlanningResult(true, List.of(), List.copyOf(notes));
        }

        HotelSelection hotelSelection = prepareHotels(rawHotels, effectivePolicy, nights, safeMemories);
        if (hotelSelection.note() != null) {
            notes.add(hotelSelection.note());
        }

        boolean sameDayRoundTrip = order.getEndDate() != null && order.getEndDate().equals(order.getStartDate());
        List<RawCombination> validCombos = buildValidCombinations(
                outboundPool, inboundPool, hotelSelection.hotels(), sameDayRoundTrip);
        if (validCombos.isEmpty()) {
            notes.add("所有交通组合均存在时间衔接冲突，已切换为手工规划兜底模式");
            return new PlanningResult(true, List.of(), List.copyOf(notes));
        }

        int minDur = validCombos.stream().mapToInt(RawCombination::totalDurationMinutes).min().orElse(0);
        int maxDur = validCombos.stream().mapToInt(RawCombination::totalDurationMinutes).max().orElse(0);

        LocalDateTime expiresAt = bundle != null ? bundle.expiresAt()
                : LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE).plusMinutes(30);

        List<ScoredCombination> scored = validCombos.stream()
                .map(combo -> scoreCombination(
                        combo, effectivePolicy, tripDays, nights, totalBudgetCap, minDur, maxDur, expiresAt, safeMemories))
                .toList();

        List<ScoredCombination> compliant = scored.stream()
                .filter(ScoredCombination::withinPolicy)
                .sorted(Comparator.comparingDouble(ScoredCombination::totalScore).reversed()
                        .thenComparing(ScoredCombination::totalAmount))
                .toList();

        List<PlannedOption> selectedOptions;
        if (!compliant.isEmpty()) {
            selectedOptions = pickDiverseTopOptions(order, compliant, optionLimit);
        } else {
            List<ScoredCombination> closestOverBudget = scored.stream()
                    .sorted(Comparator.comparing(ScoredCombination::totalAmount)
                            .thenComparing(Comparator.comparingDouble(ScoredCombination::totalScore).reversed()))
                    .limit(Math.min(MAX_OVER_BUDGET_OPTIONS, optionLimit))
                    .toList();
            notes.add("当前候选项均超出差旅标准，仅展示最接近预算上限的参考方案，提交或下单前须取得特批或调整行程日期");
            selectedOptions = toOverBudgetOptions(order, closestOverBudget);
        }

        return new PlanningResult(false, selectedOptions, List.copyOf(notes));
    }

    private String validateOrder(TravelOrderRespVO order) {
        if (order == null) {
            return "未找到关联差旅申请单";
        }
        if (TravelOrderStatus.CANCELLED.matches(order.getStatus())) {
            return "关联差旅申请单已取消，无法生成方案";
        }
        if (order.getStartDate() == null) {
            return "差旅单缺少出发日期";
        }
        if (order.getEndDate() != null && order.getEndDate().isBefore(order.getStartDate())) {
            return "差旅返程日期早于出发日期";
        }
        return null;
    }

    private List<TransportCandidate> filterCompliantTransport(
            List<TransportCandidate> candidates, TravelPolicy policy, List<String> notes) {
        List<TransportCandidate> passed = new ArrayList<>();
        boolean sawForeignCurrency = false;
        for (TransportCandidate c : candidates) {
            if (c == null) {
                continue;
            }
            if (!"CNY".equalsIgnoreCase(c.originalCurrency())
                    || c.priceCny() == null
                    || c.priceCny().compareTo(BigDecimal.ZERO) <= 0) {
                if (StringUtils.hasText(c.originalCurrency()) && !"CNY".equalsIgnoreCase(c.originalCurrency())) {
                    sawForeignCurrency = true;
                }
                continue;
            }
            if ("FLIGHT".equalsIgnoreCase(c.mode())
                    && !policy.allowedFlightCabins().contains(c.seatOrCabin())) {
                continue;
            }
            if ("TRAIN".equalsIgnoreCase(c.mode())
                    && !policy.allowedTrainSeats().contains(c.seatOrCabin())) {
                continue;
            }
            passed.add(c);
        }
        if (sawForeignCurrency && !notes.contains("已自动过滤非人民币（CNY）报价交通候选")) {
            notes.add("已自动过滤非人民币（CNY）报价交通候选");
        }
        return passed;
    }

    /** 预截断至最多 8 条，同时保留高铁与机票各最多 4 条的名额，并把命中的避坑航司/车次靠后排列防挤出正常候选。 */
    private List<TransportCandidate> selectDiverseTransportPool(
            List<TransportCandidate> candidates, List<EpisodicMemoryRecord> memories) {
        if (candidates.size() <= MAX_LEG_POOL) {
            return candidates;
        }
        Comparator<TransportCandidate> preRank = Comparator
                .comparing((TransportCandidate c) -> isTransportAvoided(c, memories))
                .thenComparing(c -> c.priceCny()
                        .add(BigDecimal.valueOf(isRedEye(c) ? 300 : 0)))
                .thenComparingInt(TransportCandidate::durationMinutes);

        List<TransportCandidate> trains = candidates.stream()
                .filter(c -> "TRAIN".equalsIgnoreCase(c.mode()))
                .sorted(preRank)
                .toList();
        List<TransportCandidate> flights = candidates.stream()
                .filter(c -> "FLIGHT".equalsIgnoreCase(c.mode()))
                .sorted(preRank)
                .toList();

        List<TransportCandidate> selected = new ArrayList<>(MAX_LEG_POOL);
        Set<String> seenIds = new HashSet<>();
        addUpTo(selected, seenIds, trains, MAX_MODE_QUOTA);
        addUpTo(selected, seenIds, flights, MAX_MODE_QUOTA);

        if (selected.size() < MAX_LEG_POOL) {
            List<TransportCandidate> remaining = candidates.stream()
                    .filter(c -> !seenIds.contains(c.candidateId()))
                    .sorted(preRank)
                    .toList();
            addUpTo(selected, seenIds, remaining, MAX_LEG_POOL - selected.size());
        }
        return List.copyOf(selected);
    }

    private void addUpTo(List<TransportCandidate> target, Set<String> seenIds,
                         List<TransportCandidate> source, int limit) {
        int added = 0;
        for (TransportCandidate item : source) {
            if (added >= limit) {
                break;
            }
            if (seenIds.add(item.candidateId())) {
                target.add(item);
                added++;
            }
        }
    }

    private HotelSelection prepareHotels(
            List<HotelCandidate> rawHotels, TravelPolicy policy, int nights, List<EpisodicMemoryRecord> memories) {
        if (nights <= 0) {
            return new HotelSelection(Collections.singletonList(null), null);
        }
        Comparator<HotelCandidate> hotelPreRank = Comparator
                .comparing((HotelCandidate h) -> isHotelAvoided(h, memories))
                .thenComparing(HotelCandidate::nightlyPriceCny);
        List<HotelCandidate> validType = rawHotels.stream()
                .filter(h -> h != null
                        && h.nightlyPriceCny() != null
                        && h.nightlyPriceCny().compareTo(BigDecimal.ZERO) > 0
                        && policy.allowedPropertyTypes().contains(h.propertyType()))
                .sorted(hotelPreRank)
                .toList();

        if (validType.isEmpty()) {
            return new HotelSelection(
                    Collections.singletonList(null),
                    "未获取可用实时酒店报价，住宿费用暂按城市差标上限（"
                            + policy.hotelNightlyCap().stripTrailingZeros().toPlainString()
                            + " 元/晚）估算参考预算");
        }

        List<HotelCandidate> compliant = validType.stream()
                .filter(h -> h.nightlyPriceCny().compareTo(policy.hotelNightlyCap()) <= 0)
                .limit(MAX_HOTEL_POOL)
                .toList();
        if (!compliant.isEmpty()) {
            return new HotelSelection(compliant, null);
        }

        List<HotelCandidate> closestOverCap = validType.stream()
                .limit(MAX_OVER_CAP_HOTELS)
                .toList();
        return new HotelSelection(
                closestOverCap,
                "当前目的城市实时酒店均价均高于城市住宿上限（"
                        + policy.hotelNightlyCap().stripTrailingZeros().toPlainString() + " 元/晚）");
    }

    private List<RawCombination> buildValidCombinations(
            List<TransportCandidate> outboundPool,
            List<TransportCandidate> inboundPool,
            List<HotelCandidate> hotelPool,
            boolean sameDayRoundTrip) {
        List<RawCombination> result = new ArrayList<>();
        for (TransportCandidate out : outboundPool) {
            for (TransportCandidate in : inboundPool) {
                if (!isTimeSequenceValid(out, in, sameDayRoundTrip)) {
                    continue;
                }
                for (HotelCandidate hotel : hotelPool) {
                    int dur = Math.max(0, out.durationMinutes())
                            + (in != null ? Math.max(0, in.durationMinutes()) : 0);
                    result.add(new RawCombination(out, in, hotel, dur));
                }
            }
        }
        return result;
    }

    private boolean isTimeSequenceValid(TransportCandidate out, TransportCandidate in, boolean sameDayRoundTrip) {
        if (in == null || out.arriveTime() == null || in.departTime() == null) {
            return true;
        }
        LocalDateTime earliestReturn = sameDayRoundTrip
                ? out.arriveTime().plusHours(SAME_DAY_MIN_STAY_HOURS)
                : out.arriveTime();
        return !in.departTime().isBefore(earliestReturn);
    }

    private ScoredCombination scoreCombination(
            RawCombination combo,
            TravelPolicy policy,
            long tripDays,
            int nights,
            BigDecimal totalBudgetCap,
            int minDur,
            int maxDur,
            LocalDateTime expiresAt,
            List<EpisodicMemoryRecord> memories) {
        TransportCandidate out = combo.outbound();
        TransportCandidate in = combo.inbound();
        HotelCandidate hotel = combo.hotel();

        BigDecimal transportAmount = out.priceCny().add(in != null ? in.priceCny() : BigDecimal.ZERO);
        boolean partialHotelEstimate = nights > 0 && hotel == null;
        BigDecimal hotelAmount = hotel != null
                ? hotel.nightlyPriceCny().multiply(BigDecimal.valueOf(nights))
                : (partialHotelEstimate
                        ? policy.hotelNightlyCap().multiply(BigDecimal.valueOf(nights))
                        : BigDecimal.ZERO);
        BigDecimal totalAmount = transportAmount.add(hotelAmount);

        List<String> policyNotes = new ArrayList<>();
        boolean totalWithin = totalAmount.compareTo(totalBudgetCap) <= 0;
        boolean hotelWithin = hotel == null || hotel.nightlyPriceCny().compareTo(policy.hotelNightlyCap()) <= 0;
        boolean withinPolicy = totalWithin && hotelWithin;

        if (!totalWithin) {
            BigDecimal over = totalAmount.subtract(totalBudgetCap);
            policyNotes.add("总费用超出预算上限 " + over.stripTrailingZeros().toPlainString() + " 元（上限 "
                    + totalBudgetCap.stripTrailingZeros().toPlainString() + " 元/" + tripDays + "天）");
        }
        if (!hotelWithin) {
            BigDecimal overNight = hotel.nightlyPriceCny().subtract(policy.hotelNightlyCap());
            policyNotes.add("酒店单晚超出住宿上限 " + overNight.stripTrailingZeros().toPlainString() + " 元/晚（上限 "
                    + policy.hotelNightlyCap().stripTrailingZeros().toPlainString() + " 元/晚）");
        }
        if (partialHotelEstimate) {
            policyNotes.add("酒店暂按城市差标上限估算参考预算（待酒店通道恢复后核实）");
        }
        if (withinPolicy && !partialHotelEstimate) {
            policyNotes.add("符合差标：总费用未超 " + totalBudgetCap.stripTrailingZeros().toPlainString() + " 元上限");
        }

        double costScore = totalBudgetCap.compareTo(BigDecimal.ZERO) > 0 && totalWithin
                ? clamp01(1.0 - totalAmount.doubleValue() / totalBudgetCap.doubleValue())
                : 0.0;
        double scheduleScore = computeScheduleScore(out, in);
        double durationScore = maxDur > minDur
                ? clamp01(1.0 - (double) (combo.totalDurationMinutes() - minDur) / (maxDur - minDur))
                : 1.0;

        MemoryAssessment mem = assessMemories(out, in, hotel, memories);
        double rawScore = 0.35 * costScore + 0.30 * scheduleScore + 0.25 * durationScore + 0.10 * mem.memoryScore();
        double totalScore = Math.max(0.0, rawScore - mem.avoidPenalty());

        Map<String, Double> breakdown = new LinkedHashMap<>();
        breakdown.put("cost", round2(costScore));
        breakdown.put("schedule", round2(scheduleScore));
        breakdown.put("duration", round2(durationScore));
        breakdown.put("memory", round2(mem.memoryScore()));
        breakdown.put("total", round2(totalScore));

        String pricingMode = partialHotelEstimate
                ? PricingMode.PARTIAL_ESTIMATE.getCode()
                : PricingMode.REALTIME.getCode();

        ItineraryPlanDetail detail = new ItineraryPlanDetail(
                out, in, hotel,
                transportAmount, hotelAmount, totalAmount,
                pricingMode,
                List.copyOf(policyNotes),
                mem.hits(),
                Map.copyOf(breakdown),
                expiresAt);

        return new ScoredCombination(
                combo, totalAmount, withinPolicy, mem.hasAvoidHit(), scheduleScore, totalScore, detail);
    }

    private List<PlannedOption> pickDiverseTopOptions(
            TravelOrderRespVO order, List<ScoredCombination> compliant, int limit) {
        List<ScoredCombination> chosen = new ArrayList<>(limit);
        List<String> tags = new ArrayList<>(limit);
        Set<String> seenSignatures = new HashSet<>();

        // 1. 综合推荐：综合得分最高
        ScoredCombination first = compliant.get(0);
        chosen.add(first);
        tags.add("综合推荐");
        seenSignatures.add(signatureOf(first));

        // 2. 性价比优选：若最省钱方案尚未入选，优先锁定合规池（非避坑优先）最低总价方案
        boolean hasCleanOption = compliant.stream().anyMatch(c -> !c.hasAvoidHit());
        if (chosen.size() < limit) {
            compliant.stream()
                    .filter(c -> !chosen.contains(c))
                    .filter(c -> !hasCleanOption || !c.hasAvoidHit())
                    .min(Comparator.comparing(ScoredCombination::totalAmount)
                            .thenComparing(Comparator.comparingDouble(ScoredCombination::totalScore).reversed()))
                    .filter(cheapest -> cheapest.totalAmount().compareTo(first.totalAmount()) < 0)
                    .ifPresent(cheapest -> {
                        chosen.add(cheapest);
                        tags.add("性价比优选");
                        seenSignatures.add(signatureOf(cheapest));
                    });
        }

        // 3. 舒适/差异备选：优先挑选不同交通方式或不同酒店且作息最优的方案
        if (chosen.size() < limit) {
            compliant.stream()
                    .filter(c -> !chosen.contains(c))
                    .filter(c -> !seenSignatures.contains(signatureOf(c)))
                    .max(Comparator.comparingDouble(ScoredCombination::scheduleScore)
                            .thenComparingDouble(ScoredCombination::totalScore))
                    .ifPresent(alt -> {
                        chosen.add(alt);
                        tags.add(chosen.size() == 2 ? "差异备选" : "舒适备选");
                        seenSignatures.add(signatureOf(alt));
                    });
        }

        // 4. 若仍不足 limit（或需要更多备选），先按签名去重补齐，再按总分顺延
        for (ScoredCombination c : compliant) {
            if (chosen.size() >= limit) {
                break;
            }
            if (!chosen.contains(c) && seenSignatures.add(signatureOf(c))) {
                chosen.add(c);
                tags.add("备选方案");
            }
        }
        for (ScoredCombination c : compliant) {
            if (chosen.size() >= limit) {
                break;
            }
            if (!chosen.contains(c)) {
                chosen.add(c);
                tags.add("备选方案");
            }
        }

        List<PlannedOption> result = new ArrayList<>(chosen.size());
        for (int i = 0; i < chosen.size(); i++) {
            ScoredCombination item = chosen.get(i);
            String tag = tags.get(i);
            result.add(new PlannedOption(
                    tag,
                    formatPlanSummary(order, tag, item),
                    item.totalAmount(),
                    true,
                    item.detail()));
        }
        return List.copyOf(result);
    }

    private List<PlannedOption> toOverBudgetOptions(
            TravelOrderRespVO order, List<ScoredCombination> overBudget) {
        List<PlannedOption> result = new ArrayList<>(overBudget.size());
        for (int i = 0; i < overBudget.size(); i++) {
            ScoredCombination item = overBudget.get(i);
            String tag = "超标参考" + (i + 1);
            result.add(new PlannedOption(
                    tag,
                    formatPlanSummary(order, tag, item),
                    item.totalAmount(),
                    false,
                    item.detail()));
        }
        return List.copyOf(result);
    }

    private String formatPlanSummary(TravelOrderRespVO order, String tag, ScoredCombination item) {
        TransportCandidate out = item.combo().outbound();
        TransportCandidate in = item.combo().inbound();
        HotelCandidate hotel = item.combo().hotel();
        int nights = resolveNights(order);

        StringBuilder sb = new StringBuilder();
        sb.append("【").append(tag).append("】")
                .append(order.getOriginCity()).append("→").append(order.getDestCity())
                .append("｜去程").append(modeLabel(out.mode())).append(" ").append(out.code())
                .append(formatTimeWindow(out))
                .append("（").append(out.priceCny().stripTrailingZeros().toPlainString()).append("元）");

        if (in != null) {
            sb.append("；返程").append(modeLabel(in.mode())).append(" ").append(in.code())
                    .append(formatTimeWindow(in))
                    .append("（").append(in.priceCny().stripTrailingZeros().toPlainString()).append("元）");
        }
        if (hotel != null) {
            sb.append("；住宿：").append(hotel.name())
                    .append("（").append(hotel.nightlyPriceCny().stripTrailingZeros().toPlainString())
                    .append("元/晚×").append(nights).append("晚）");
        } else if (nights > 0) {
            sb.append("；住宿：按差标参考估算 ").append(nights).append(" 晚（")
                    .append(item.detail().hotelAmount().stripTrailingZeros().toPlainString()).append("元）");
        }
        sb.append("；合计 ").append(item.totalAmount().stripTrailingZeros().toPlainString()).append("元");
        return sb.toString();
    }

    private static String modeLabel(String mode) {
        return "FLIGHT".equalsIgnoreCase(mode) ? "航班" : "高铁/火车";
    }

    private static String formatTimeWindow(TransportCandidate c) {
        if (c.departTime() == null || c.arriveTime() == null) {
            return "";
        }
        return " " + c.departTime().format(TIME_FMT) + "~" + c.arriveTime().format(TIME_FMT);
    }

    private static double computeScheduleScore(TransportCandidate out, TransportCandidate in) {
        double sum = legScheduleScore(out);
        if (in == null) {
            return sum;
        }
        return (sum + legScheduleScore(in)) / 2.0;
    }

    private static double legScheduleScore(TransportCandidate c) {
        if (c.departTime() == null && c.arriveTime() == null) {
            return 0.60;
        }
        double score = 1.0;
        if (c.departTime() != null) {
            int hour = c.departTime().getHour();
            if (hour < 6) {
                score -= 0.45;
            } else if (hour >= 23) {
                score -= 0.25;
            }
        }
        if (c.arriveTime() != null && c.arriveTime().getHour() < 6) {
            score -= 0.40;
        }
        return Math.max(0.10, score);
    }

    private static boolean isRedEye(TransportCandidate c) {
        boolean badDep = c.departTime() != null && (c.departTime().getHour() < 6 || c.departTime().getHour() >= 23);
        boolean badArr = c.arriveTime() != null && c.arriveTime().getHour() < 6;
        return badDep || badArr;
    }

    private static String signatureOf(ScoredCombination item) {
        String inMode = item.combo().inbound() != null ? item.combo().inbound().mode() : "NONE";
        return item.combo().outbound().mode() + "|" + inMode + "|" + hotelKeyOf(item);
    }

    private static String hotelKeyOf(ScoredCombination item) {
        HotelCandidate h = item.combo().hotel();
        return h != null ? h.name() : "__NO_HOTEL__";
    }

    private static long resolveTripDays(TravelOrderRespVO order) {
        if (order.getStartDate() == null || order.getEndDate() == null) {
            return 1L;
        }
        return ChronoUnit.DAYS.between(order.getStartDate(), order.getEndDate()) + 1L;
    }

    private static int resolveNights(TravelOrderRespVO order) {
        if (order.getStartDate() == null || order.getEndDate() == null
                || !order.getEndDate().isAfter(order.getStartDate())) {
            return 0;
        }
        return (int) ChronoUnit.DAYS.between(order.getStartDate(), order.getEndDate());
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private MemoryAssessment assessMemories(
            TransportCandidate out,
            TransportCandidate in,
            HotelCandidate hotel,
            List<EpisodicMemoryRecord> memories) {
        double baseScore = hotel != null && hotel.rating() != null && hotel.rating() >= 4.5 ? 0.70 : 0.50;
        if (memories == null || memories.isEmpty()) {
            return new MemoryAssessment(baseScore, 0.0, false, List.of());
        }
        String normHotel = hotel != null ? normalizeEntity(hotel.name()) : "";
        String normOut = normalizeTransportText(out);
        String normIn = normalizeTransportText(in);

        List<String> hits = new ArrayList<>();
        Set<String> matchedKeys = new HashSet<>();
        boolean hasAvoid = false;
        boolean hasPrefer = false;

        // listActiveByCity 已按 updated_at DESC 排序，同一实体最先命中的即最新有效结论
        for (EpisodicMemoryRecord r : memories) {
            if (r == null || !StringUtils.hasText(r.entityName())) {
                continue;
            }
            String normEntity = normalizeEntity(r.entityName());
            if (normEntity.length() < 2) {
                continue;
            }
            boolean matchHotel = !normHotel.isEmpty() && entityMatches(normHotel, normEntity);
            boolean matchOut = !normOut.isEmpty() && entityMatches(normOut, normEntity);
            boolean matchIn = !normIn.isEmpty() && entityMatches(normIn, normEntity);
            if (!matchHotel && !matchOut && !matchIn) {
                continue;
            }
            if (!matchedKeys.add(normEntity)) {
                continue;
            }
            String dateLabel = r.createdAt() != null ? r.createdAt().format(MEMORY_DATE_FMT) : "历史";
            String polarity = EpisodicMemoryRecord.normalizePolarity(r.polarity());
            if ("AVOID".equals(polarity)) {
                hasAvoid = true;
                hits.add("避坑惩罚(" + dateLabel + "): " + r.entityName() + " - " + r.content());
            } else if ("PREFER".equals(polarity)) {
                hasPrefer = true;
                hits.add("偏好加分(" + dateLabel + "): " + r.entityName() + " - " + r.content());
            } else {
                hits.add("情景参考(" + dateLabel + "): " + r.entityName() + " - " + r.content());
            }
        }
        double memoryScore = hasAvoid ? 0.0 : (hasPrefer ? 1.0 : baseScore);
        double penalty = hasAvoid ? AVOID_TOTAL_PENALTY : 0.0;
        return new MemoryAssessment(memoryScore, penalty, hasAvoid, List.copyOf(hits));
    }

    private boolean isHotelAvoided(HotelCandidate hotel, List<EpisodicMemoryRecord> memories) {
        return "AVOID".equals(findLatestMatchedPolarity(hotel != null ? hotel.name() : "", memories));
    }

    private boolean isTransportAvoided(TransportCandidate c, List<EpisodicMemoryRecord> memories) {
        return "AVOID".equals(findLatestMatchedPolarity(normalizeTransportText(c), memories));
    }

    private String findLatestMatchedPolarity(String normTargetOrRaw, List<EpisodicMemoryRecord> memories) {
        if (memories == null || memories.isEmpty() || !StringUtils.hasText(normTargetOrRaw)) {
            return "NEUTRAL";
        }
        String normTarget = normalizeEntity(normTargetOrRaw);
        if (normTarget.isEmpty()) {
            return "NEUTRAL";
        }
        for (EpisodicMemoryRecord r : memories) {
            if (r == null || !StringUtils.hasText(r.entityName())) {
                continue;
            }
            String normEntity = normalizeEntity(r.entityName());
            if (normEntity.length() >= 2 && entityMatches(normTarget, normEntity)) {
                return EpisodicMemoryRecord.normalizePolarity(r.polarity());
            }
        }
        return "NEUTRAL";
    }

    private static String normalizeTransportText(TransportCandidate c) {
        if (c == null) {
            return "";
        }
        String combined = (StringUtils.hasText(c.carrier()) ? c.carrier() : "")
                + (StringUtils.hasText(c.code()) ? c.code() : "");
        return normalizeEntity(combined);
    }

    private static boolean entityMatches(String target, String entity) {
        return target.contains(entity) || entity.contains(target);
    }

    private static String normalizeEntity(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        return ENTITY_STRIP_PATTERN.matcher(raw.trim()).replaceAll("").toLowerCase(Locale.ROOT);
    }

    private record MemoryAssessment(
            double memoryScore,
            double avoidPenalty,
            boolean hasAvoidHit,
            List<String> hits
    ) {}

    private record HotelSelection(List<HotelCandidate> hotels, String note) {}

    private record RawCombination(
            TransportCandidate outbound,
            TransportCandidate inbound,
            HotelCandidate hotel,
            int totalDurationMinutes
    ) {}

    private record ScoredCombination(
            RawCombination combo,
            BigDecimal totalAmount,
            boolean withinPolicy,
            boolean hasAvoidHit,
            double scheduleScore,
            double totalScore,
            ItineraryPlanDetail detail
    ) {}
}
