package com.example.AppleBot.tools.review;

import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import com.example.AppleBot.tools.policy.TravelPolicy;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 行程方案客观硬规则校验器（确定性规则，不依赖大模型）。
 */
@Component
public class ObjectiveReviewEngine {

    public static final BigDecimal DAILY_BUDGET_CAP = TravelPolicy.DEFAULT_DAILY_TOTAL_CAP;

    private static final Pattern TRANSPORT_PATTERN =
            Pattern.compile("高铁|动车|火车|航班|机票|飞机|大巴|自驾");
    private static final Pattern LODGING_PATTERN =
            Pattern.compile("酒店|宾馆|住宿|公寓|民宿");

    public ObjectiveReviewResult review(TravelOrderRespVO order, TravelItineraryPlan plan) {
        TravelPolicy fallback = TravelPolicy.defaultForCity(order != null ? order.getDestCity() : null);
        return review(order, plan, fallback);
    }

    public ObjectiveReviewResult review(TravelOrderRespVO order, TravelItineraryPlan plan, TravelPolicy policy) {
        List<String> issues = new ArrayList<>();

        if (order == null) {
            issues.add("未找到关联的差旅申请单");
            return new ObjectiveReviewResult(false, List.copyOf(issues));
        }
        if (TravelOrderStatus.CANCELLED.matches(order.getStatus())) {
            issues.add("关联差旅申请单已取消，无法通过审核");
        }

        long tripDays = resolveTripDays(order, issues);

        if (plan == null) {
            issues.add("行程方案为空");
            return new ObjectiveReviewResult(false, List.copyOf(issues));
        }

        TravelPolicy effectivePolicy = policy != null
                ? policy
                : TravelPolicy.defaultForCity(order.getDestCity());

        BigDecimal estimatedAmount = plan.getEstimatedAmount();
        BigDecimal budgetCap = effectivePolicy.dailyTotalCap().multiply(BigDecimal.valueOf(tripDays));
        if (estimatedAmount == null || estimatedAmount.compareTo(BigDecimal.ZERO) <= 0) {
            issues.add("预估总费用必须大于 0");
        } else if (estimatedAmount.compareTo(budgetCap) > 0) {
            issues.add("预估总费用 " + estimatedAmount.stripTrailingZeros().toPlainString()
                    + " 元超出预算上限（" + tripDays + " 天上限 "
                    + budgetCap.stripTrailingZeros().toPlainString() + " 元）");
        }

        String summary = plan.getPlanSummary();
        if (!StringUtils.hasText(summary)) {
            issues.add("行程方案详情不能为空");
        } else {
            if (!TRANSPORT_PATTERN.matcher(summary).find()) {
                issues.add("方案详情缺少明确交通方式（如高铁、航班）");
            }
            if (tripDays > 1 && !LODGING_PATTERN.matcher(summary).find()) {
                issues.add("多日出差方案缺少住宿安排（如酒店、住宿信息）");
            }
            if (StringUtils.hasText(order.getDestCity())
                    && !summary.contains(order.getDestCity().trim())) {
                issues.add("方案详情未体现目的城市「" + order.getDestCity().trim() + "」");
            }
        }

        if (StringUtils.hasText(plan.getPlanDetailJson())) {
            verifyStructuredDetail(plan, estimatedAmount, effectivePolicy, issues);
        }

        return new ObjectiveReviewResult(issues.isEmpty(), List.copyOf(issues));
    }

    private void verifyStructuredDetail(
            TravelItineraryPlan plan,
            BigDecimal estimatedAmount,
            TravelPolicy policy,
            List<String> issues) {
        try {
            ItineraryPlanDetail detail = ItineraryPlanDetail.fromJson(plan.getPlanDetailJson());
            if (detail == null) {
                return;
            }
            if (estimatedAmount != null
                    && detail.totalAmount() != null
                    && detail.totalAmount().compareTo(estimatedAmount) != 0) {
                issues.add("结构化明细总费用（" + detail.totalAmount().stripTrailingZeros().toPlainString()
                        + " 元）与方案总费用不一致");
            }
            if (detail.hotel() != null
                    && detail.hotel().nightlyPriceCny() != null
                    && detail.hotel().nightlyPriceCny().compareTo(policy.hotelNightlyCap()) > 0) {
                issues.add("酒店单晚费用 " + detail.hotel().nightlyPriceCny().stripTrailingZeros().toPlainString()
                        + " 元超出城市住宿上限（" + policy.hotelNightlyCap().stripTrailingZeros().toPlainString() + " 元/晚）");
            }
        } catch (IllegalStateException e) {
            issues.add("结构化行程明细格式无效，无法核验");
        }
    }

    private long resolveTripDays(TravelOrderRespVO order, List<String> issues) {
        if (order.getStartDate() == null || order.getEndDate() == null) {
            return 1L;
        }
        if (order.getEndDate().isBefore(order.getStartDate())) {
            issues.add("差旅返程日期早于出发日期");
            return 1L;
        }
        return ChronoUnit.DAYS.between(order.getStartDate(), order.getEndDate()) + 1L;
    }

    public record ObjectiveReviewResult(boolean passed, List<String> issues) {

        public String summary() {
            if (passed) {
                return "通过（预算、交通/住宿要素与行程起止信息核验无误）";
            }
            return "未通过：" + String.join("；", issues);
        }
    }
}
