package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.mapper.TravelBookingOrderMapper;
import com.example.AppleBot.service.TravelBookingOrderService;
import org.springframework.stereotype.Service;

@Service
public class TravelBookingOrderServiceImpl extends ServiceImpl<TravelBookingOrderMapper, TravelBookingOrder>
        implements TravelBookingOrderService {
}
