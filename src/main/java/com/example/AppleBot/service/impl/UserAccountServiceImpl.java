package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.record.FeishuContactInfo;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.enums.UserAgentStatus;
import com.example.AppleBot.mapper.UserAccountMapper;
import com.example.AppleBot.service.UserAccountService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Slf4j
@Service
public class UserAccountServiceImpl extends ServiceImpl<UserAccountMapper, UserAccount>
        implements UserAccountService {

    @Resource
    private UserAccountMapper userAccountMapper;
    @Resource
    private RedissonClient redissonClient;
    @Override
    public Optional<UserAccount> resolveOrBindFeishuUser(String openId, Supplier<FeishuContactInfo> contactFetcher) {
        if(!StringUtils.hasText(openId)){return Optional.empty();}
        Optional<UserAccount> existing = findActiveByOpenId(openId);

        if(existing.isPresent()){
            return existing;
        }
        RLock lock = redissonClient.getLock(FeishuRedisKey.USER_BIND_LOCK.key(openId));
        boolean locked = false;
        try {
            locked = lock.tryLock(5, TimeUnit.SECONDS);
            if (!locked) {
                log.warn("获取飞书身份绑定锁超时, openId={}", openId);
                return Optional.empty();
            }
            Optional<UserAccount> doubleCheck = findActiveByOpenId(openId);
            if (doubleCheck.isPresent()) {
                return doubleCheck;
            }
            FeishuContactInfo contact = contactFetcher != null ?
                    contactFetcher.get() : null;
            return matchAndBind(openId, contact);
        } catch (InterruptedException e){
            Thread.currentThread().interrupt();
            log.warn("等待飞书身份绑定锁被中断, openId={}", openId);
            return Optional.empty();
        }finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private Optional<UserAccount> matchAndBind(String openId, FeishuContactInfo contact) {
        if (contact == null) {
            return Optional.empty();
        }
        String phone = new String();
        if(!ObjectUtils.isEmpty(contact)&&contact.phone()!=null){
            phone = contact.phone().replaceFirst("^\\+?86", "");
        }
        List<UserAccount> userAccountList =new ArrayList<>();
        if(!ObjectUtils.isEmpty(contact)&&!ObjectUtils.isEmpty(contact.phone())){
             userAccountList  = lambdaQuery()
                    .eq(UserAccount::getStatus, UserAgentStatus.STATUS_ENABLED.getValue())
                    .isNull(UserAccount::getFeishuOpenId)
                    .eq(UserAccount::getPhone, phone)
                    .list();
        }

        if(!ObjectUtils.isEmpty(contact.email())&&userAccountList.isEmpty()){
            userAccountList = lambdaQuery()
                    .eq(UserAccount::getStatus, UserAgentStatus.STATUS_ENABLED.getValue())
                    .isNull(UserAccount::getFeishuOpenId)
                    .eq(UserAccount::getEmail, contact.email())
                    .list();
        }
        if(userAccountList.isEmpty()){
            return Optional.empty();
        }
        if(userAccountList.size() > 1){
            /*log.warn("重复请求"+ contact.phone());
            return Optional.empty();*/
            throw new RuntimeException("重复请求"+ phone);
        }
        UserAccount userAccount;
        try {
            if(userAccountList.size() == 1){
                userAccount = userAccountList.get(0);
                boolean updated = lambdaUpdate()
                        .set(UserAccount::getFeishuOpenId, openId)
                        .eq(UserAccount::getUserId, userAccount.getUserId())
                        .eq(UserAccount::getStatus, UserAgentStatus.STATUS_ENABLED.getValue())
                        .isNull(UserAccount::getFeishuOpenId)
                        .update();
                if(updated){
                    userAccount.setFeishuOpenId(openId);
                    return  Optional.of(userAccount);
                }
                return findActiveByOpenId(openId);
            }
        }catch (DuplicateKeyException e){
            log.warn("飞书 openId 并发绑定触发唯一键冲突, openId={}", openId);
            return findActiveByOpenId(openId);
        }
        return Optional.empty();
    }

    private Optional<UserAccount> findActiveByOpenId(String openId) {
        return lambdaQuery()
                .eq(UserAccount::getFeishuOpenId,openId)
                .eq(UserAccount::getStatus, UserAgentStatus.STATUS_ENABLED.getValue())
                .oneOpt();
    }
}
