package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.record.FeishuContactInfo;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.enums.UserAgentStatus;
import com.example.AppleBot.mapper.UserAccountMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserAccountServiceImplTest {

    private static final String OPEN_ID = "ou_test_001";

    @Mock
    private UserAccountMapper userAccountMapper;

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private RLock rLock;

    private UserAccountServiceImpl userAccountService;

    @BeforeAll
    static void initMybatisPlusTableInfo() {
        if (TableInfoHelper.getTableInfo(UserAccount.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                    UserAccount.class);
        }
    }

    @BeforeEach
    void setUp() {
        userAccountService = new UserAccountServiceImpl();
        ReflectionTestUtils.setField(userAccountService, "baseMapper", userAccountMapper);
        ReflectionTestUtils.setField(userAccountService, "userAccountMapper", userAccountMapper);
        ReflectionTestUtils.setField(userAccountService, "entityClass", UserAccount.class);
        ReflectionTestUtils.setField(userAccountService, "mapperClass", UserAccountMapper.class);
        ReflectionTestUtils.setField(userAccountService, "redissonClient", redissonClient);
        lenient().when(redissonClient.getLock(FeishuRedisKey.USER_BIND_LOCK.key(OPEN_ID))).thenReturn(rLock);
    }

    @Test
    @DisplayName("openId 为空或空白时直接返回 empty，不查库也不加锁")
    void resolveOrBind_blankOpenId_returnsEmptyImmediately() {
        AtomicBoolean fetcherCalled = new AtomicBoolean(false);
        Supplier<FeishuContactInfo> fetcher = () -> {
            fetcherCalled.set(true);
            return new FeishuContactInfo("13800138000", "a@b.com");
        };

        assertTrue(userAccountService.resolveOrBindFeishuUser(null, fetcher).isEmpty());
        assertTrue(userAccountService.resolveOrBindFeishuUser("   ", fetcher).isEmpty());
        assertFalse(fetcherCalled.get());
        verifyNoInteractions(userAccountMapper, redissonClient);
    }

    @Test
    @DisplayName("快路径命中已绑定启用账号时，不加分布式锁也不调用飞书通讯录回调")
    void resolveOrBind_fastPathHit_skipsLockAndContactFetcher() {
        UserAccount active = activeAccount(1001L, OPEN_ID);
        when(userAccountMapper.selectOne(any())).thenReturn(active);
        AtomicBoolean fetcherCalled = new AtomicBoolean(false);

        Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(
                OPEN_ID, () -> {
                    fetcherCalled.set(true);
                    return null;
                });

        assertTrue(result.isPresent());
        assertEquals(1001L, result.get().getUserId());
        assertFalse(fetcherCalled.get());
        verifyNoInteractions(redissonClient);
    }

    @Test
    @DisplayName("加锁后 Double-Check 命中时，跳过飞书回调并正确释放锁")
    void resolveOrBind_doubleCheckHitInsideLock_skipsFetcherAndUnlocks() throws Exception {
        UserAccount active = activeAccount(1002L, OPEN_ID);
        when(userAccountMapper.selectOne(any())).thenReturn(null, active);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        AtomicBoolean fetcherCalled = new AtomicBoolean(false);

        Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(
                OPEN_ID, () -> {
                    fetcherCalled.set(true);
                    return new FeishuContactInfo("13800138000", null);
                });

        assertTrue(result.isPresent());
        assertEquals(1002L, result.get().getUserId());
        assertFalse(fetcherCalled.get());
        verify(userAccountMapper, never()).selectList(any());
        verify(rLock).unlock();
    }

    @Test
    @DisplayName("获取分布式锁超时时返回 empty，且不误调 unlock")
    void resolveOrBind_lockTimeout_returnsEmptyWithoutUnlock() throws Exception {
        when(userAccountMapper.selectOne(any())).thenReturn(null);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(false);

        Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(
                OPEN_ID, () -> new FeishuContactInfo("13800138000", null));

        assertTrue(result.isEmpty());
        verify(rLock, never()).unlock();
    }

    @Test
    @DisplayName("等锁过程被中断时恢复线程中断标志、返回 empty 且不调用 unlock")
    void resolveOrBind_interrupted_restoresInterruptFlagAndReturnsEmpty() throws Exception {
        when(userAccountMapper.selectOne(any())).thenReturn(null);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenThrow(new InterruptedException("interrupted"));

        try {
            Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(
                    OPEN_ID, () -> new FeishuContactInfo("13800138000", null));

            assertTrue(result.isEmpty());
            assertTrue(Thread.currentThread().isInterrupted());
            verify(rLock, never()).unlock();
        } finally {
            // 清理测试线程中断状态，避免污染后续用例
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("首次通过带 +86 前缀的手机号匹配唯一账号并回填 openId")
    void resolveOrBind_bindsByPhoneWithPlus86_updatesAndReturnsBoundUser() throws Exception {
        UserAccount candidate = activeAccount(2001L, null);
        when(userAccountMapper.selectOne(any())).thenReturn(null).thenReturn(null);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(userAccountMapper.selectList(any())).thenReturn(List.of(candidate));
        when(userAccountMapper.update(isNull(), any())).thenReturn(1);

        Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(
                OPEN_ID, () -> new FeishuContactInfo("+8613800138000", "emp@company.com"));

        assertTrue(result.isPresent());
        assertEquals(2001L, result.get().getUserId());
        assertEquals(OPEN_ID, result.get().getFeishuOpenId());
        verify(userAccountMapper, times(1)).selectList(any());
        verify(userAccountMapper, times(1)).update(isNull(), any());
        verify(rLock).unlock();
    }

    @Test
    @DisplayName("手机号未匹配到时自动降级按邮箱匹配并绑定")
    void resolveOrBind_phoneMissFallsBackToEmail_bindsSuccessfully() throws Exception {
        UserAccount candidate = activeAccount(2002L, null);
        when(userAccountMapper.selectOne(any())).thenReturn(null).thenReturn(null);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(userAccountMapper.selectList(any())).thenReturn(List.of(), List.of(candidate));
        when(userAccountMapper.update(isNull(), any())).thenReturn(1);

        Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(
                OPEN_ID, () -> new FeishuContactInfo("+8613800138000", "emp@company.com"));

        assertTrue(result.isPresent());
        assertEquals(2002L, result.get().getUserId());
        assertEquals(OPEN_ID, result.get().getFeishuOpenId());
        verify(userAccountMapper, times(2)).selectList(any());
        verify(rLock).unlock();
    }

    @Test
    @DisplayName("飞书通讯录回调返回 null 时安全返回 empty 并释放锁")
    void resolveOrBind_nullContact_returnsEmptySafely() throws Exception {
        when(userAccountMapper.selectOne(any())).thenReturn(null).thenReturn(null);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);

        Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(OPEN_ID, () -> null);

        assertTrue(result.isEmpty());
        verify(userAccountMapper, never()).selectList(any());
        verify(rLock).unlock();
    }

    @Test
    @DisplayName("更新触发 DuplicateKeyException 时兜底回查库中已绑定的启用账号")
    void resolveOrBind_duplicateKeyException_fallsBackToFindActiveByOpenId() throws Exception {
        UserAccount candidate = activeAccount(2003L, null);
        UserAccount boundByConcurrent = activeAccount(2003L, OPEN_ID);
        when(userAccountMapper.selectOne(any())).thenReturn(null).thenReturn(null).thenReturn(boundByConcurrent);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(userAccountMapper.selectList(any())).thenReturn(List.of(candidate));
        when(userAccountMapper.update(isNull(), any()))
                .thenThrow(new DuplicateKeyException("uk_feishu_open_id"));

        Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(
                OPEN_ID, () -> new FeishuContactInfo("13800138000", null));

        assertTrue(result.isPresent());
        assertEquals(2003L, result.get().getUserId());
        assertEquals(OPEN_ID, result.get().getFeishuOpenId());
        verify(rLock).unlock();
    }

    @Test
    @DisplayName("CAS 更新影响 0 行时不误判成功，兜底再查确认最终状态")
    void resolveOrBind_updateReturnsZero_fallsBackToDbState() throws Exception {
        UserAccount candidate = activeAccount(2004L, null);
        when(userAccountMapper.selectOne(any())).thenReturn(null).thenReturn(null).thenReturn(null);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(userAccountMapper.selectList(any())).thenReturn(List.of(candidate));
        when(userAccountMapper.update(isNull(), any())).thenReturn(0);

        Optional<UserAccount> result = userAccountService.resolveOrBindFeishuUser(
                OPEN_ID, () -> new FeishuContactInfo("13800138000", null));

        assertTrue(result.isEmpty());
        verify(userAccountMapper, times(3)).selectOne(any());
        verify(rLock).unlock();
    }

    @Test
    @DisplayName("匹配到多条重复未绑定账号时抛出异常，且 finally 仍释放锁")
    void resolveOrBind_multipleCandidates_throwsAndStillUnlocks() throws Exception {
        UserAccount a1 = activeAccount(3001L, null);
        UserAccount a2 = activeAccount(3002L, null);
        when(userAccountMapper.selectOne(any())).thenReturn(null).thenReturn(null);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(userAccountMapper.selectList(any())).thenReturn(List.of(a1, a2));

        assertThrows(RuntimeException.class, () ->
                userAccountService.resolveOrBindFeishuUser(
                        OPEN_ID, () -> new FeishuContactInfo("13800138000", null)));

        verify(userAccountMapper, never()).update(any(), any());
        verify(rLock).unlock();
    }

    private static UserAccount activeAccount(Long userId, String openId) {
        return UserAccount.builder()
                .userId(userId)
                .empNo("E" + userId)
                .name("员工" + userId)
                .phone("13800138000")
                .email("emp@company.com")
                .feishuOpenId(openId)
                .status(UserAgentStatus.STATUS_ENABLED.getValue())
                .build();
    }
}
