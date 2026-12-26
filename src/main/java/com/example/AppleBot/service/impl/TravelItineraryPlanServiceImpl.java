package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.ItineraryPlanReviewStatus;
import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.mapper.TravelItineraryPlanMapper;
import com.example.AppleBot.service.TravelItineraryPlanService;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.ItineraryPlannerEngine;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

@Service
public class TravelItineraryPlanServiceImpl extends ServiceImpl<TravelItineraryPlanMapper, TravelItineraryPlan>
        implements TravelItineraryPlanService {

    public static final String PLAN_NO_PREFIX = "PLN-";
    private static final int NO_MAX_LENGTH = 64;
    private static final int TEXT_MAX_LENGTH = 16_000;

    @Resource
    private TravelOrderService travelOrderService;

    @Override
    public TravelItineraryPlan createPlan(String userId,
                                          String orderNo,
                                          String planSummary,
                                          BigDecimal estimatedAmount) {
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        String normalizedOrderNo = TravelOrderServiceImpl.requireText(orderNo, "差旅单号", NO_MAX_LENGTH);
        String normalizedSummary = TravelOrderServiceImpl.requireText(planSummary, "行程方案内容", TEXT_MAX_LENGTH);
        if (estimatedAmount == null || estimatedAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("预估总费用必须大于 0");
        }

        TravelOrderRespVO order = travelOrderService.findByOrderNo(userId, normalizedOrderNo)
                .orElseThrow(() -> new IllegalStateException("未找到该差旅申请单"));
        if (TravelOrderStatus.CANCELLED.matches(order.getStatus())) {
            throw new IllegalStateException("已取消的差旅申请单无法规划行程方案");
        }

        TravelItineraryPlan plan = TravelItineraryPlan.builder()
                .planNo(TravelOrderServiceImpl.generateBizNo(PLAN_NO_PREFIX))
                .orderNo(normalizedOrderNo)
                .userId(uid)
                .planSummary(normalizedSummary)
                .estimatedAmount(estimatedAmount)
                .pricingMode(PricingMode.ESTIMATED.getCode())
                .reviewStatus(ItineraryPlanReviewStatus.PENDING.getCode())
                .selected(0)
                .build();
        save(plan);
        return plan;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public List<TravelItineraryPlan> saveEngineGeneratedPlans(
            String userId,
            String orderNo,
            List<ItineraryPlannerEngine.PlannedOption> options,
            String extraReviewNote) {
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        String normalizedOrderNo = TravelOrderServiceImpl.requireText(orderNo, "差旅单号", NO_MAX_LENGTH);
        if (options == null || options.isEmpty()) {
            throw new IllegalArgumentException("待保存的规划方案列表不能为空");
        }

        TravelOrderRespVO order = travelOrderService.findByOrderNo(userId, normalizedOrderNo)
                .orElseThrow(() -> new IllegalStateException("未找到该差旅申请单"));
        if (TravelOrderStatus.CANCELLED.matches(order.getStatus())) {
            throw new IllegalStateException("已取消的差旅申请单无法规划行程方案");
        }

        // 数据库层按业务签名幂等复用未选定且未过期的引擎方案，避免同单重复 INSERT 脏数据。
        LocalDateTime now = LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE);
        List<TravelItineraryPlan> existingPlans = listPlansByOrder(userId, normalizedOrderNo);
        Set<String> reusedPlanNos = new HashSet<>();

        List<TravelItineraryPlan> saved = new ArrayList<>(options.size());
        for (ItineraryPlannerEngine.PlannedOption option : options) {
            if (option == null || option.totalAmount() == null
                    || option.totalAmount().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            String summary = TravelOrderServiceImpl.requireText(
                    option.planSummary(), "行程方案内容", TEXT_MAX_LENGTH);
            ItineraryPlanDetail detail = option.detail();
            String pricingMode = detail != null && StringUtils.hasText(detail.pricingMode())
                    ? detail.pricingMode()
                    : PricingMode.REALTIME.getCode();
            String reviewStatus = option.withinPolicy()
                    ? ItineraryPlanReviewStatus.PASSED.getCode()
                    : ItineraryPlanReviewStatus.REJECTED.getCode();
            String reviewComment = buildEngineReviewComment(detail, extraReviewNote);
            String detailJson = detail != null ? detail.toJson() : null;
            LocalDateTime expiresAt = detail != null ? detail.candidateExpiresAt() : null;

            TravelItineraryPlan reusable = findReusableEnginePlan(
                    existingPlans, reusedPlanNos, summary, option.totalAmount(), pricingMode, reviewStatus, now);
            if (reusable != null) {
                reusedPlanNos.add(reusable.getPlanNo());
                refreshReusablePlanIfNeeded(uid, reusable, detailJson, expiresAt, reviewComment);
                saved.add(reusable);
                continue;
            }

            TravelItineraryPlan plan = TravelItineraryPlan.builder()
                    .planNo(TravelOrderServiceImpl.generateBizNo(PLAN_NO_PREFIX))
                    .orderNo(normalizedOrderNo)
                    .userId(uid)
                    .planSummary(summary)
                    .planDetailJson(detailJson)
                    .estimatedAmount(option.totalAmount())
                    .pricingMode(pricingMode)
                    .candidateExpiresAt(expiresAt)
                    .reviewStatus(reviewStatus)
                    .reviewComment(reviewComment)
                    .selected(0)
                    .build();
            save(plan);
            saved.add(plan);
        }
        return List.copyOf(saved);
    }

    private TravelItineraryPlan findReusableEnginePlan(
            List<TravelItineraryPlan> existingPlans,
            Set<String> reusedPlanNos,
            String summary,
            BigDecimal amount,
            String pricingMode,
            String reviewStatus,
            LocalDateTime now) {
        if (existingPlans == null || existingPlans.isEmpty()) {
            return null;
        }
        for (TravelItineraryPlan existing : existingPlans) {
            if (existing == null || !StringUtils.hasText(existing.getPlanNo())
                    || reusedPlanNos.contains(existing.getPlanNo())
                    || Integer.valueOf(1).equals(existing.getSelected())) {
                continue;
            }
            if (existing.getCandidateExpiresAt() != null && !existing.getCandidateExpiresAt().isAfter(now)) {
                continue;
            }
            if (Objects.equals(existing.getPlanSummary(), summary)
                    && existing.getEstimatedAmount() != null
                    && existing.getEstimatedAmount().compareTo(amount) == 0
                    && Objects.equals(existing.getPricingMode(), pricingMode)
                    && Objects.equals(existing.getReviewStatus(), reviewStatus)) {
                return existing;
            }
        }
        return null;
    }

    private void refreshReusablePlanIfNeeded(
            Long uid,
            TravelItineraryPlan existing,
            String detailJson,
            LocalDateTime expiresAt,
            String reviewComment) {
        boolean detailChanged = detailJson != null && !Objects.equals(existing.getPlanDetailJson(), detailJson);
        boolean expiryChanged = expiresAt != null && !Objects.equals(existing.getCandidateExpiresAt(), expiresAt);
        boolean commentChanged = reviewComment != null && !Objects.equals(existing.getReviewComment(), reviewComment);
        if (!detailChanged && !expiryChanged && !commentChanged) {
            return;
        }
        lambdaUpdate()
                .eq(TravelItineraryPlan::getUserId, uid)
                .eq(TravelItineraryPlan::getPlanNo, existing.getPlanNo())
                .set(detailChanged, TravelItineraryPlan::getPlanDetailJson, detailJson)
                .set(expiryChanged, TravelItineraryPlan::getCandidateExpiresAt, expiresAt)
                .set(commentChanged, TravelItineraryPlan::getReviewComment, reviewComment)
                .update();
        if (detailChanged) {
            existing.setPlanDetailJson(detailJson);
        }
        if (expiryChanged) {
            existing.setCandidateExpiresAt(expiresAt);
        }
        if (commentChanged) {
            existing.setReviewComment(reviewComment);
        }
    }

    @Override
    public List<TravelItineraryPlan> listPlansByOrder(String userId, String orderNo) {
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        String normalizedOrderNo = TravelOrderServiceImpl.requireText(orderNo, "差旅单号", NO_MAX_LENGTH);
        return lambdaQuery()
                .eq(TravelItineraryPlan::getUserId, uid)
                .eq(TravelItineraryPlan::getOrderNo, normalizedOrderNo)
                .orderByDesc(TravelItineraryPlan::getCreatedAt)
                .orderByDesc(TravelItineraryPlan::getId)
                .list();
    }

    @Override
    public Optional<TravelItineraryPlan> findByPlanNo(String userId, String planNo) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(planNo)) {
            return Optional.empty();
        }
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        return findOwnedPlan(uid, planNo.trim());
    }

    @Override
    public Optional<TravelItineraryPlan> findSelectedByOrder(String userId, String orderNo) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(orderNo)) {
            return Optional.empty();
        }
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        return lambdaQuery()
                .eq(TravelItineraryPlan::getUserId, uid)
                .eq(TravelItineraryPlan::getOrderNo, orderNo.trim())
                .eq(TravelItineraryPlan::getSelected, 1)
                .orderByDesc(TravelItineraryPlan::getUpdatedAt)
                .orderByDesc(TravelItineraryPlan::getId)
                .last("LIMIT 1")
                .oneOpt();
    }

    @Override
    public TravelItineraryPlan updateReviewResult(String userId,
                                                String planNo,
                                                boolean passed,
                                                String reviewComment) {
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        String normalizedPlanNo = TravelOrderServiceImpl.requireText(planNo, "方案编号", NO_MAX_LENGTH);
        TravelItineraryPlan plan = findOwnedPlan(uid, normalizedPlanNo)
                .orElseThrow(() -> new IllegalStateException("未找到该行程规划方案"));

        String targetStatus = passed
                ? ItineraryPlanReviewStatus.PASSED.getCode()
                : ItineraryPlanReviewStatus.REJECTED.getCode();
        String normalizedComment = StringUtils.hasText(reviewComment) ? reviewComment.trim() : null;
        Integer targetSelected = passed ? plan.getSelected() : 0;

        var updateChain = lambdaUpdate()
                .set(TravelItineraryPlan::getReviewStatus, targetStatus)
                .set(TravelItineraryPlan::getReviewComment, normalizedComment)
                .eq(TravelItineraryPlan::getId, plan.getId())
                .eq(TravelItineraryPlan::getUserId, uid);
        if (!passed) {
            updateChain.set(TravelItineraryPlan::getSelected, 0);
        }
        updateChain.update();

        plan.setReviewStatus(targetStatus);
        plan.setReviewComment(normalizedComment);
        plan.setSelected(targetSelected);
        return plan;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public TravelItineraryPlan selectPlan(String userId, String planNo) {
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        String normalizedPlanNo = TravelOrderServiceImpl.requireText(planNo, "方案编号", NO_MAX_LENGTH);
        TravelItineraryPlan plan = findOwnedPlan(uid, normalizedPlanNo)
                .orElseThrow(() -> new IllegalStateException("未找到该行程规划方案"));

        if (!ItineraryPlanReviewStatus.PASSED.matches(plan.getReviewStatus())) {
            throw new IllegalStateException("仅允许选定审核通过的行程方案，当前状态："
                    + ItineraryPlanReviewStatus.resolveLabel(plan.getReviewStatus()));
        }

        // 先清空同一差旅单下的历史选定标记，保证仅保留当前选定方案。
        lambdaUpdate()
                .set(TravelItineraryPlan::getSelected, 0)
                .eq(TravelItineraryPlan::getUserId, uid)
                .eq(TravelItineraryPlan::getOrderNo, plan.getOrderNo())
                .update();

        boolean updated = lambdaUpdate()
                .set(TravelItineraryPlan::getSelected, 1)
                .eq(TravelItineraryPlan::getId, plan.getId())
                .eq(TravelItineraryPlan::getUserId, uid)
                .eq(TravelItineraryPlan::getReviewStatus, ItineraryPlanReviewStatus.PASSED.getCode())
                .update();
        if (!updated) {
            throw new IllegalStateException("选定行程方案失败，请稍后重试");
        }
        plan.setSelected(1);
        return plan;
    }

    private Optional<TravelItineraryPlan> findOwnedPlan(Long userId, String planNo) {
        return lambdaQuery()
                .eq(TravelItineraryPlan::getUserId, userId)
                .eq(TravelItineraryPlan::getPlanNo, planNo)
                .oneOpt();
    }

    private static String buildEngineReviewComment(ItineraryPlanDetail detail, String extraReviewNote) {
        StringBuilder sb = new StringBuilder("【确定性引擎校验】");
        if (detail != null && detail.policyNotes() != null && !detail.policyNotes().isEmpty()) {
            sb.append(String.join("；", detail.policyNotes()));
        } else {
            sb.append("已完成实时算价与差标核验");
        }
        if (StringUtils.hasText(extraReviewNote)) {
            sb.append("；").append(extraReviewNote.trim());
        }
        return sb.toString();
    }
}
