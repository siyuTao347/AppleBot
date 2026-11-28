package com.example.AppleBot.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.example.AppleBot.entity.pojo.TravelOrder;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface TravelOrderService extends IService<TravelOrder> {
    List<TravelOrderRespVO> queryOrderByUserId(String userId);

    Optional<TravelOrderRespVO> findByOrderNo(String userId, String orderNo);

    TravelOrderRespVO createTravelOrder(String userId,
                                        String originCity,
                                        String destCity,
                                        LocalDate startDate,
                                        LocalDate endDate,
                                        String reason);

    TravelOrderRespVO updateDraftOrder(String userId,
                                       String orderNo,
                                       String originCity,
                                       String destCity,
                                       LocalDate startDate,
                                       LocalDate endDate,
                                       String reason);

    TravelOrderRespVO submitForApproval(String userId, String orderNo);
}
