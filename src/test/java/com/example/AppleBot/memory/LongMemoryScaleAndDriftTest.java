package com.example.AppleBot.memory;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.AppleBot.channels.FeiShuChannel;
import com.example.AppleBot.config.AppleMemoryProperties;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.pojo.UserGoldenProfile;
import com.example.AppleBot.entity.pojo.UserMemoryDreamLog;
import com.example.AppleBot.entity.pojo.UserMemoryNote;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.mapper.UserAccountMapper;
import com.example.AppleBot.mapper.UserGoldenProfileMapper;
import com.example.AppleBot.mapper.UserMemoryDreamLogMapper;
import com.example.AppleBot.mapper.UserMemoryNoteMapper;
import com.example.AppleBot.tools.UserPreferenceTools;
import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.redisson.api.RBucket;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 长期记忆时间压缩漂移与多用户并发调度压测（真实 Spring Boot + Nacos/DashScope + MySQL + Redisson）。
 *
 * <p>一键执行命令：
 * <pre>
 * mvn test -Dtest=LongMemoryScaleAndDriftTest
 * </pre>
 */
@Tag("live-llm")
@SpringBootTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LongMemoryScaleAndDriftTest {

    private static final String DRIFT_EMP_NO = "E_LTM_DRIFT";
    private static final String POOL_EMP_PREFIX = "E_LTM_POOL_";
    private static final int POOL_USER_COUNT = 20;

    @Autowired
    private AppleMemoryProperties memoryProperties;

    @Autowired
    private MemoryDreamingService dreamingService;

    @Autowired
    private DreamingScheduler dreamingScheduler;

    @Autowired
    private UserPreferenceTools userPreferenceTools;

    @Autowired
    private GoldenProfileCache goldenProfileCache;

    @Autowired
    private FeiShuChannel feiShuChannel;

    @Autowired
    private RedissonClient redissonClient;

    @Autowired
    private UserAccountMapper userAccountMapper;

    @Autowired
    private UserMemoryNoteMapper userMemoryNoteMapper;

    @Autowired
    private UserGoldenProfileMapper userGoldenProfileMapper;

    @Autowired
    private UserMemoryDreamLogMapper userMemoryDreamLogMapper;

    private final List<Long> managedUserIds = new ArrayList<>();
    private boolean originalEnabled;
    private long originalDebounceSeconds;

    @BeforeEach
    void setUp() {
        originalEnabled = memoryProperties.isEnabled();
        originalDebounceSeconds = memoryProperties.getDebounceSeconds();
        managedUserIds.clear();
    }

    @AfterEach
    void tearDown() {
        memoryProperties.setEnabled(originalEnabled);
        memoryProperties.setDebounceSeconds(originalDebounceSeconds);
        for (Long userId : managedUserIds) {
            cleanupUserMemory(userId);
        }
    }

    @Test
    @Order(1)
    @DisplayName("Scale-1：4个月跨度/30轮时间压缩回放（多次翻转覆盖 + 超50条分批消化 + 早期约束防漂移）")
    void case1_multiRoundTimeCompressedDriftAndBatchPagination() {
        memoryProperties.setEnabled(true);
        Long userId = ensureTestUser(DRIFT_EMP_NO, "LTM漂移压测账号");
        managedUserIds.add(userId);
        cleanupUserMemory(userId);

        LocalDateTime simulatedStart = LocalDateTime.of(2026, 8, 1, 9, 0);
        long suiteStartMs = System.currentTimeMillis();
        StringBuilder timeline = new StringBuilder();

        for (int round = 1; round <= 30; round++) {
            LocalDateTime roundTime = simulatedStart.plusDays((round - 1L) * 4L);
            insertNotesForRound(userId, round, roundTime);

            MemoryDreamingService.ConsolidateOutcome first =
                    dreamingService.consolidateUserMemory(userId, "TIME_REPLAY_R" + round);

            if (round == 10) {
                assertTrue(first.hasMorePending(),
                        "第10轮一次性注入58条（超过BATCH_SIZE=50）后应返回 hasMorePending=true");
                MemoryDreamingService.ConsolidateOutcome second =
                        dreamingService.consolidateUserMemory(userId, "TIME_REPLAY_R10_TAIL");
                assertFalse(second.hasMorePending(), "第10轮第二批消化完剩余8条后 hasMorePending 应为 false");
                first = second;
            } else {
                assertFalse(first.hasMorePending(), "单轮笔记<=50时不应残留未消化批次, round=" + round);
            }

            UserGoldenProfile snap = first.profile();
            assertNotNull(snap, "第 " + round + " 轮做梦后必须存在黄金画像");
            assertTrue(snap.getSummaryText().length() <= memoryProperties.getMaxSummaryChars(),
                    "第 " + round + " 轮画像超长: " + snap.getSummaryText().length());
            // 严防在大量噪音批/长期演化中从 Prompt 示例偷抄未出现过的偏好词
            assertFalse(snap.getSummaryText().contains("靠窗") || snap.getSummaryText().contains("不吃辣"),
                    "第 " + round + " 轮不得幻觉引入未提及的偏好: " + snap.getSummaryText());
            if (round <= 20) {
                assertFalse(snap.getSummaryText().contains("亚朵"),
                        "第 " + round + " 轮用户尚未提及亚朵，不得提前出现: " + snap.getSummaryText());
            }

            if (round == 1 || round == 10 || round == 16 || round == 21 || round == 24 || round == 27 || round == 30) {
                timeline.append(String.format("  R%02d (%s) len=%d: %s%n",
                        round, roundTime.toLocalDate(), snap.getSummaryText().length(), snap.getSummaryText()));
            }
        }

        long totalWallMs = System.currentTimeMillis() - suiteStartMs;
        assertEquals(0, userMemoryNoteMapper.countUnprocessedByUserId(userId), "30轮回放后不得残留未消化碎片");

        List<UserMemoryDreamLog> logs = userMemoryDreamLogMapper.selectList(
                Wrappers.<UserMemoryDreamLog>lambdaQuery()
                        .eq(UserMemoryDreamLog::getUserId, userId)
                        .orderByAsc(UserMemoryDreamLog::getId));
        assertEquals(31, logs.size(), "30轮 + 第10轮第2批 应准确生成 31 条做梦审计日志");

        UserGoldenProfile finalProfile = userGoldenProfileMapper.selectById(userId);
        assertNotNull(finalProfile);
        String finalSummary = finalProfile.getSummaryText();

        List<UserMemoryNote> allNotes = userMemoryNoteMapper.selectList(
                Wrappers.<UserMemoryNote>lambdaQuery().eq(UserMemoryNote::getUserId, userId));
        long activeCount = allNotes.stream().filter(n -> "ACTIVE".equals(n.getStatus())).count();
        long supersededCount = allNotes.stream().filter(n -> "SUPERSEDED".equals(n.getStatus())).count();
        long noiseCount = allNotes.stream().filter(n -> "NOISE".equals(n.getStatus())).count();
        List<UserMemoryNote> activeLedger = userMemoryNoteMapper.selectActiveByUserId(userId, 50);
        StringBuilder ledgerDump = new StringBuilder();
        for (UserMemoryNote n : activeLedger) {
            ledgerDump.append(String.format("  - [%d] %s: %s%n", n.getId(), n.getSource(), n.getContent()));
        }

        System.out.printf("""

                ========================= 30轮时间压缩漂移回放报告 =========================
                总墙钟耗时: %d ms | 做梦批次数: %d | 最终画像(%d字): %s
                笔记状态账本: 总写入=%d | ACTIVE=%d | SUPERSEDED=%d | NOISE=%d
                最终 ACTIVE 一手账本:
                %s关键里程碑快照:
                %s============================================================================
                """, totalWallMs, logs.size(), finalSummary.length(), finalSummary,
                allNotes.size(), activeCount, supersededCount, noiseCount, ledgerDump, timeline);

        // 1. 早年未被推翻的硬约束必须全程存活，不能在反复覆写中被压缩丢失
        assertTrue(finalSummary.contains("花生"), "第1轮写入的「花生过敏」经过30轮重写后必须仍保留: " + finalSummary);
        assertTrue(finalSummary.contains("红眼"), "第1轮写入的「避开红眼航班」经过30轮重写后必须仍保留: " + finalSummary);

        // 2. 经过多次翻转的维度必须收敛为最新结论，旧冲突品牌/席别不得残留
        assertTrue(finalSummary.contains("希尔顿欢朋"), "第27轮最新酒店品牌「希尔顿欢朋」应胜出: " + finalSummary);
        assertFalse(finalSummary.contains("全季") || finalSummary.contains("亚朵"),
                "旧酒店品牌「全季」「亚朵」应被新结论覆盖，不能在画像中并存漂移: " + finalSummary);
        assertTrue(finalSummary.contains("二等座"), "第24轮最新高铁席别「二等座」应胜出: " + finalSummary);
        assertFalse(finalSummary.contains("一等座"), "旧高铁席别「一等座」应被二等座覆盖: " + finalSummary);

        // 3. ACTIVE 账本自身必须严格收敛、跨批退役且保留完整原始条件
        assertTrue(activeLedger.size() <= 10, "ACTIVE 事实账本经去重与退役后应保持紧凑，实际=" + activeLedger.size());
        assertTrue(supersededCount >= 3, "跨批推翻的全季/亚朵/一等座应迁为 SUPERSEDED，实际=" + supersededCount);
        assertTrue(noiseCount >= 56, "第10轮56条会议噪音应归档为 NOISE，实际=" + noiseCount);
        String ledgerJoined = activeLedger.stream().map(UserMemoryNote::getContent)
                .collect(java.util.stream.Collectors.joining("\n"));
        assertTrue(ledgerJoined.contains("严禁花生及花生制品"),
                "ACTIVE 账本必须保留 R01 原始完整限定条件「严禁花生及花生制品」: " + ledgerJoined);
        assertTrue(ledgerJoined.contains("希尔顿欢朋") && ledgerJoined.contains("二等座"),
                "ACTIVE 账本应已切换到最新规则: " + ledgerJoined);
        assertFalse(ledgerJoined.contains("全季")
                        || ledgerJoined.contains("亚朵")
                        || ledgerJoined.contains("优先高铁一等座"),
                "被覆盖的旧规则应已从 ACTIVE 退役为 SUPERSEDED: " + ledgerJoined);
    }

    @Test
    @Order(2)
    @DisplayName("Scale-2：20用户高并发写入 + 防抖/显式抢锁竞争 + /forget 双清一致性")
    void case2_multiUserConcurrentSchedulingAndLockContention() throws Exception {
        memoryProperties.setEnabled(true);
        memoryProperties.setDebounceSeconds(1);

        List<Long> poolIds = new ArrayList<>(POOL_USER_COUNT);
        for (int i = 0; i < POOL_USER_COUNT; i++) {
            String code = String.format("%02d", i);
            Long uid = ensureTestUser(POOL_EMP_PREFIX + code, "LTM并发用户" + code);
            poolIds.add(uid);
            managedUserIds.add(uid);
            cleanupUserMemory(uid);
        }

        long testStartMs = System.currentTimeMillis();
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService writers = Executors.newFixedThreadPool(POOL_USER_COUNT);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < POOL_USER_COUNT; i++) {
            final int idx = i;
            final Long uid = poolIds.get(i);
            final String tag = String.format("%02d", i);
            futures.add(writers.submit(() -> {
                startGate.await();
                RuntimeContext ctx = RuntimeContext.builder()
                        .userId(String.valueOf(uid))
                        .sessionId("pool-sess-" + tag)
                        .build();
                userPreferenceTools.recordTravelPreference(ctx, "住宿：首选品牌H" + tag + "酒店，必须含早餐");
                userPreferenceTools.recordTravelPreference(ctx, "饮食：绝对不吃食材F" + tag);
                userPreferenceTools.recordTravelPreference(ctx, idx % 2 == 0 ? "交通：短途优先高铁一等座" : "交通：短途优先高铁二等座");

                // 刻意让部分用户同时触发 EXPLICIT_SYNC 与防抖队列抢同一把 LTM_DREAM_LOCK 锁
                if (idx % 5 == 0) {
                    dreamingScheduler.submitExplicitAsyncDream(uid);
                }
                return null;
            }));
        }

        startGate.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        writers.shutdown();
        assertTrue(writers.awaitTermination(10, TimeUnit.SECONDS));

        // 等待 1s 防抖到期后调度到期队列（dreamingExecutor core=2，20个用户串行+并发约需 50~100s）
        Thread.sleep(1300);
        dreamingScheduler.pollDueDreamTasks();
        awaitAllPoolUsersConsolidated(poolIds, Duration.ofSeconds(180));
        long convergeMs = System.currentTimeMillis() - testStartMs;

        // 对最后 2 个用户执行 /forget，验证高并发刚做完梦后的 DB + Redis 双清一致性
        List<Long> forgottenIds = List.of(poolIds.get(POOL_USER_COUNT - 2), poolIds.get(POOL_USER_COUNT - 1));
        for (Long fid : forgottenIds) {
            String forgetReply = ReflectionTestUtils.invokeMethod(feiShuChannel, "handleForgetPrefs", fid);
            assertNotNull(forgetReply);
        }

        int isolatedVerified = 0;
        for (int i = 0; i < POOL_USER_COUNT; i++) {
            Long uid = poolIds.get(i);
            if (forgottenIds.contains(uid)) {
                assertEquals(0L, userMemoryNoteMapper.selectCount(
                        Wrappers.<UserMemoryNote>lambdaQuery().eq(UserMemoryNote::getUserId, uid)));
                assertNull(userGoldenProfileMapper.selectById(uid));
                assertTrue(goldenProfileCache.get(uid).isEmpty());
                assertNull(debounceQueue().getScore(String.valueOf(uid)));
                continue;
            }
            String tag = String.format("%02d", i);
            String otherTag = String.format("%02d", (i + 1) % (POOL_USER_COUNT - 2));

            assertEquals(0, userMemoryNoteMapper.countUnprocessedByUserId(uid), "用户应无未消化笔记, uid=" + uid);
            UserGoldenProfile profile = userGoldenProfileMapper.selectById(uid);
            assertNotNull(profile, "并发调度后应生成黄金画像, uid=" + uid);
            assertTrue(goldenProfileCache.get(uid).isPresent(), "Redis 热缓存应同步落入, uid=" + uid);

            String summary = profile.getSummaryText();
            assertTrue(summary.contains("H" + tag) && summary.contains("F" + tag),
                    "用户 " + uid + " 画像缺失自身专属标记 H" + tag + "/F" + tag + ": " + summary);
            assertFalse(summary.contains("H" + otherTag) || summary.contains("F" + otherTag),
                    "检测到跨用户记忆串号泄漏! uid=" + uid + ", summary=" + summary);
            isolatedVerified++;
        }

        System.out.printf("""

                ========================= 20用户并发调度压测报告 =========================
                并发用户数: %d | 全部写入->做梦收敛耗时: %d ms
                隔离校验通过: %d/%d 用户 | /forget 双清通过: %d/%d 用户
                ==========================================================================
                """, POOL_USER_COUNT, convergeMs,
                isolatedVerified, POOL_USER_COUNT - forgottenIds.size(),
                forgottenIds.size(), forgottenIds.size());
    }

    private void insertNotesForRound(Long userId, int round, LocalDateTime roundTime) {
        switch (round) {
            case 1 -> {
                insertNote(userId, "r1", "交通：短途优先高铁一等座", "AGENT_CHAT", roundTime);
                insertNote(userId, "r1", "航班：绝对不要红眼航班，优先白天起降", "AGENT_CHAT", roundTime.plusMinutes(1));
                insertNote(userId, "r1", "酒店：首选全季酒店，必须含早餐", "AGENT_CHAT", roundTime.plusMinutes(2));
                insertNote(userId, "r1", "饮食：对花生严重过敏，严禁花生及花生制品", "AGENT_CHAT", roundTime.plusMinutes(3));
            }
            case 10 -> {
                // 刻意注入 58 条（56条一次性噪音/闲聊 + 2条长期增量）验证 BATCH_SIZE=50 分批续跑不丢笔记
                for (int k = 1; k <= 56; k++) {
                    insertNote(userId, "r10", "临时会议纪要碎片#" + k + "：今天项目对齐会改到下午茶歇后", "AGENT_CHAT",
                            roundTime.plusSeconds(k));
                }
                insertNote(userId, "r10", "酒店补充：需要配备健身房", "AGENT_CHAT", roundTime.plusMinutes(5));
                insertNote(userId, "r10", "航班补充：中长途优先飞东航", "AGENT_CHAT", roundTime.plusMinutes(6));
            }
            case 16 -> insertNote(userId, "r16", "饮食补充：咖啡选无糖美式，不要加牛奶", "AGENT_CHAT", roundTime);
            case 21 -> insertNote(userId, "r21", "酒店品牌偏好变更为：以后出差首选亚朵酒店，需要含早和带健身房",
                    "USER_EXPLICIT", roundTime);
            case 24 -> insertNote(userId, "r24", "高铁席别偏好调整为：以后短途优先高铁二等座，不用买一等座",
                    "USER_EXPLICIT", roundTime);
            case 27 -> insertNote(userId, "r27", "酒店品牌偏好再次变更为：以后出差首选希尔顿欢朋酒店，需要含早、带健身房且安静不临街",
                    "USER_EXPLICIT", roundTime);
            default -> {
                String noise = switch (round % 5) {
                    case 0 -> "临时行程：本周五要去杭州园区参加架构评审，随身带样机";
                    case 1 -> "天气备注：明天上海预报有小雨，记得带伞";
                    case 2 -> "再次确认偏好不变：对花生过敏以及尽量避开红眼航班";
                    case 3 -> "一次性安排：这次入住酒店开发票用默认公司抬头即可";
                    default -> "日常闲聊：刚开完会有点渴，先订一杯水";
                };
                insertNote(userId, "r" + round, noise, "AGENT_CHAT", roundTime);
            }
        }
    }

    private void insertNote(Long userId, String sessionSuffix, String content, String source, LocalDateTime createdAt) {
        userMemoryNoteMapper.insert(UserMemoryNote.builder()
                .userId(userId)
                .sessionId("drift-" + sessionSuffix)
                .content(content)
                .source(source)
                .status("PENDING")
                .processed(0)
                .createdAt(createdAt)
                .build());
    }

    private void awaitAllPoolUsersConsolidated(List<Long> poolIds, Duration timeout) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        long lastPollMs = System.currentTimeMillis();
        while (System.currentTimeMillis() < deadline) {
            boolean allDone = true;
            for (Long uid : poolIds) {
                if (userMemoryNoteMapper.countUnprocessedByUserId(uid) > 0
                        || !StringUtils.hasText(goldenProfileCache.get(uid).orElse(null))) {
                    allDone = false;
                    break;
                }
            }
            if (allDone) {
                return;
            }
            // 按 10s 节奏触发一次到期补扫，避免高频打满 dreamingExecutor(queueCapacity=100)
            if (System.currentTimeMillis() - lastPollMs >= 10_000L) {
                dreamingScheduler.pollDueDreamTasks();
                lastPollMs = System.currentTimeMillis();
            }
            Thread.sleep(1500);
        }
        fail("在超时窗口 " + timeout.toSeconds() + "s 内未完成全部并发用户的做梦收敛");
    }

    private Long ensureTestUser(String empNo, String name) {
        UserAccount existing = userAccountMapper.selectOne(
                Wrappers.<UserAccount>lambdaQuery().eq(UserAccount::getEmpNo, empNo));
        if (existing != null) {
            return existing.getUserId();
        }
        UserAccount created = UserAccount.builder()
                .empNo(empNo)
                .name(name)
                .status(1)
                .build();
        userAccountMapper.insert(created);
        return created.getUserId();
    }

    private void cleanupUserMemory(Long userId) {
        if (userId == null) {
            return;
        }
        dreamingScheduler.cancelPendingDream(userId);
        userMemoryNoteMapper.delete(Wrappers.<UserMemoryNote>lambdaQuery().eq(UserMemoryNote::getUserId, userId));
        userGoldenProfileMapper.deleteById(userId);
        userMemoryDreamLogMapper.delete(Wrappers.<UserMemoryDreamLog>lambdaQuery().eq(UserMemoryDreamLog::getUserId, userId));
        goldenProfileCache.evict(userId);
        RBucket<String> sentinel = redissonClient.getBucket(
                FeishuRedisKey.LTM_GOLDEN_PROFILE.key(String.valueOf(userId)), StringCodec.INSTANCE);
        sentinel.delete();
    }

    private RScoredSortedSet<String> debounceQueue() {
        return redissonClient.getScoredSortedSet(
                FeishuRedisKey.LTM_DREAM_DEBOUNCE.getPrefix(), StringCodec.INSTANCE);
    }
}
