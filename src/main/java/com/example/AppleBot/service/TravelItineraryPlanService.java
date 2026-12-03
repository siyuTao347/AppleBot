package com.example.AppleBot.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface TravelItineraryPlanService extends IService<TravelItineraryPlan> {

    TravelItineraryPlan createPlan(String userId,
                                   String orderNo,
                                   String planSummary,
                                   BigDecimal estimatedAmount);

    List<TravelItineraryPlan> listPlansByOrder(String userId, String orderNo);

    Optional<TravelItineraryPlan> findByPlanNo(String userId, String planNo);

    TravelItineraryPlan updateReviewResult(String userId,
                                         String planNo,
                                         boolean passed,
                                         String reviewComment);

    TravelItineraryPlan selectPlan(String userId, String planNo);
}
