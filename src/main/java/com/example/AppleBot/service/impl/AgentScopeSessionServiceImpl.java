package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.example.AppleBot.entity.pojo.AgentScopeSession;
import com.example.AppleBot.mapper.AgentScopeSessionMapper;
import com.example.AppleBot.service.AgentScopeSessionService;
import org.springframework.stereotype.Service;

@Service
public class AgentScopeSessionServiceImpl extends ServiceImpl<AgentScopeSessionMapper, AgentScopeSession>
        implements AgentScopeSessionService {
}
