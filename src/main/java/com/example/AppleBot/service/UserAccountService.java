package com.example.AppleBot.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.record.FeishuContactInfo;

import java.util.Optional;
import java.util.function.Supplier;

public interface UserAccountService extends IService<UserAccount> {

    Optional<UserAccount> resolveOrBindFeishuUser(String openId, Supplier<FeishuContactInfo> contactFetcher);
}
