package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.mapper.TravelItineraryPlanMapper;
import com.example.AppleBot.service.TravelItineraryPlanService;
import org.springframework.stereotype.Service;

@Service
public class TravelItineraryPlanServiceImpl extends ServiceImpl<TravelItineraryPlanMapper, TravelItineraryPlan>
        implements TravelItineraryPlanService {
}
