package com.example.AppleBot.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.AppleBot.entity.pojo.ChatSession;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSession> {}
