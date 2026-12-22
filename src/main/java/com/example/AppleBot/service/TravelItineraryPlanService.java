package com.example.AppleBot.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.tools.planner.ItineraryPlannerEngine;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface TravelItineraryPlanService extends IService<TravelItineraryPlan> {

    TravelItineraryPlan createPlan(String userId,
                                   String orderNo,
                                   String planSummary,
                                   BigDecimal estimatedAmount);

    List<TravelItineraryPlan> saveEngineGeneratedPlans(
            String userId,
            String orderNo,
            List<ItineraryPlannerEngine.PlannedOption> options,
            String extraReviewNote);

    List<TravelItineraryPlan> listPlansByOrder(String userId, String orderNo);

    Optional<TravelItineraryPlan> findByPlanNo(String userId, String planNo);

    Optional<TravelItineraryPlan> findSelectedByOrder(String userId, String orderNo);

    TravelItineraryPlan updateReviewResult(String userId,
                                         String planNo,
                                         boolean passed,
                                         String reviewComment);

    TravelItineraryPlan selectPlan(String userId, String planNo);
}
