package com.example.AppleBot.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.AppleBot.entity.pojo.UserAccount;
import org.apache.ibatis.annotations.Mapper;

import java.util.Optional;

@Mapper
public interface UserAccountMapper extends BaseMapper<UserAccount> {
    Optional<UserAccount> selectByOpenId(String openId);
}
