package com.example.AppleBot.memory;

import com.example.AppleBot.config.AppleMemoryProperties;
import com.example.AppleBot.entity.pojo.UserGoldenProfile;
import com.example.AppleBot.entity.pojo.UserMemoryDreamLog;
import com.example.AppleBot.entity.pojo.UserMemoryNote;
import com.example.AppleBot.mapper.UserGoldenProfileMapper;
import com.example.AppleBot.mapper.UserMemoryDreamLogMapper;
import com.example.AppleBot.mapper.UserMemoryNoteMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.spring.boot.dashscope.DashScopeProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 离线做梦
 */
@Slf4j
@Component
public class MemoryDreamingService {
    private static final int BATCH_SIZE = 50;
    private static final int ACTIVE_LEDGER_LIMIT = 50;

    public record ConsolidateOutcome(UserGoldenProfile profile, boolean hasMorePending) {}

    private final UserMemoryNoteMapper noteMapper;
    private final UserGoldenProfileMapper profileMapper;
    private final UserMemoryDreamLogMapper dreamLogMapper;
    private final GoldenProfileCache goldenCache;
    private final MemorySafetyFilter safetyFilter;
    private final TransactionTemplate transactionTemplate; // 绑定 MySQL 主库事务管理器
    private final AppleMemoryProperties props;
    private final Model dreamModel;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public MemoryDreamingService(
            UserMemoryNoteMapper noteMapper,
            UserGoldenProfileMapper profileMapper,
            UserMemoryDreamLogMapper dreamLogMapper,
            GoldenProfileCache goldenCache,
            MemorySafetyFilter safetyFilter,
            TransactionTemplate transactionTemplate,
            Model primaryModel,
            AppleMemoryProperties props,
            @Autowired(required = false) DashScopeProperties dashScopeProps) {
        this.noteMapper = noteMapper;
        this.profileMapper = profileMapper;
        this.dreamLogMapper = dreamLogMapper;
        this.goldenCache = goldenCache;
        this.safetyFilter = safetyFilter;
        this.transactionTemplate = transactionTemplate;
        this.props = props;
        this.dreamModel = resolveDreamModel(primaryModel, props, dashScopeProps);
    }
    private Model resolveDreamModel(Model primaryModel, AppleMemoryProperties props, DashScopeProperties dsProps) {
        if (StringUtils.hasText(props.getDreamModel()) && dsProps != null && StringUtils.hasText(dsProps.getApiKey())) {
            DashScopeChatModel.Builder builder = DashScopeChatModel.builder()
                    .apiKey(dsProps.getApiKey())
                    .modelName(props.getDreamModel().trim())
                    .enableThinking(Boolean.FALSE);
            if (StringUtils.hasText(dsProps.getBaseUrl())) {
                builder.baseUrl(dsProps.getBaseUrl());
            }
            return builder.build();
        }
        return primaryModel;
    }

    public ConsolidateOutcome consolidateUserMemory(Long userId, String triggerType) {
        long startMs = System.currentTimeMillis();
        //按时间获取新的笔记
        List<UserMemoryNote> pendingNotes = noteMapper.selectUnprocessedByUserId(userId, BATCH_SIZE);
        if(pendingNotes.isEmpty()){
            return new ConsolidateOutcome(profileMapper.selectById(userId), false);
        }

        // 获取历史黄金画像与当前仍生效的 ACTIVE 一手原始笔记账本
        UserGoldenProfile current = profileMapper.selectById(userId);
        String beforeSummary = current != null ? current.getSummaryText() : "";
        int expectedVersion = current != null ? current.getVersion() : 0;
        List<UserMemoryNote> existingActiveNotes = noteMapper.selectActiveByUserId(userId, ACTIVE_LEDGER_LIMIT);
        List<UserMemoryNote> safeActiveNotes = existingActiveNotes != null ? existingActiveNotes : List.of();

        // 基于 ACTIVE 原始账本 + 新增 PENDING 碎片提纯渲染（含一次对账自检纠偏）
        String userPrompt = DreamPromptBuilder.buildUserPrompt(safeActiveNotes, beforeSummary, pendingNotes);
        DreamResult initialResult = callDreamModel(DreamPromptBuilder.SYSTEM_PROMPT, userPrompt);
        List<String> anomalies = findLedgerAnomalies(safeActiveNotes, pendingNotes, initialResult);
        DreamResult result;
        if (!anomalies.isEmpty()) {
            log.warn("[Dreaming] 首次对账检测到异常，发起纠偏重试 userId={}, issues={}", userId, anomalies);
            String retryPrompt = userPrompt + "\n【系统对账校验纠偏（务必修正以下遗漏或误淘汰后重新输出完整 JSON）】\n- "
                    + String.join("\n- ", anomalies);
            result = callDreamModel(DreamPromptBuilder.SYSTEM_PROMPT, retryPrompt);
        } else {
            result = initialResult;
        }
        final DreamResult finalResult = result;

        // 安全净化
        Set<Long> activeIds = Set.copyOf(result.activeNoteIds());
        Set<Long> supersededIds = Set.copyOf(result.supersededNoteIds());
        Set<Long> noiseIds = Set.copyOf(result.noiseNoteIds());
        boolean hasNewActive = pendingNotes.stream()
                .anyMatch(n -> activeIds.contains(n.getId()) && !noiseIds.contains(n.getId()));
        List<UserMemoryNote> newActivePending = hasNewActive
                ? pendingNotes.stream().filter(n -> activeIds.contains(n.getId()) && !noiseIds.contains(n.getId())).toList()
                : List.of();
        List<DreamResult.ConflictResolution> conflicts = result.conflictResolutions();
        // 纯噪音/无新增有效偏好批次冻结守卫：避免无冲突的闲聊批误改既有 summary 或误退役老 ACTIVE 笔记
        String cleanSummary = (!hasNewActive && StringUtils.hasText(beforeSummary))
                ? beforeSummary
                : safetyFilter.sanitizeSummaryForStorage(result.summaryText(), props.getMaxSummaryChars());
        int[] retiredCount = {0};

        UserGoldenProfile saved = transactionTemplate.execute(status -> {
            UserGoldenProfile updated = (!hasNewActive && current != null && StringUtils.hasText(beforeSummary))
                    ? current
                    : upsertProfileWithOptimisticLock(userId, cleanSummary, expectedVersion);

            LocalDateTime now = LocalDateTime.now();
            for (UserMemoryNote note : pendingNotes) {
                String finalStatus = resolvePendingStatus(note.getId(), activeIds, supersededIds, noiseIds);
                noteMapper.markProcessed(note.getId(), finalStatus, now);
            }
            if (hasNewActive) {
                for (UserMemoryNote prevActive : safeActiveNotes) {
                    String nextStatus = resolveExistingActiveStatus(
                            prevActive, activeIds, supersededIds, noiseIds, newActivePending, conflicts);
                    if (!"ACTIVE".equals(nextStatus)) {
                        noteMapper.updateProcessedStatus(prevActive.getId(), nextStatus);
                        retiredCount[0]++;
                    }
                }
            } else if (!supersededIds.isEmpty()) {
                log.info("[Dreaming] 本批无新增 ACTIVE 偏好，冻结既有活跃账本({}条)与摘要不变", safeActiveNotes.size());
            }

            dreamLogMapper.insert(UserMemoryDreamLog.builder()
                    .userId(userId)
                    .triggerType(triggerType)
                    .consumedNoteIds(writeJson(pendingNotes.stream().map(UserMemoryNote::getId).toList()))
                    .beforeSummary(beforeSummary)
                    .afterSummary(cleanSummary)
                    .conflictNotes(writeJson(finalResult.conflictResolutions()))
                    .costMs((int) (System.currentTimeMillis() - startMs))
                    .build());
            return updated;
        });
        if (saved != null) {
            if (noteMapper.countUnprocessedByUserId(userId) > 0) {
                // 提交前若又写入新碎片，失效缓存使读端继续叠加最新 PENDING 笔记，避免旧整理结果掩盖新改口
                goldenCache.evict(userId);
            } else if (StringUtils.hasText(saved.getSummaryText())) {
                goldenCache.put(userId, saved.getSummaryText());
            } else {
                goldenCache.putEmptySentinel(userId);
            }
        }
        boolean hasMore = pendingNotes.size() >= BATCH_SIZE;
        log.info("[Dreaming] 完成 userId={}, trigger={}, 既有活跃={}条, 新增消化={}条, 退役旧活跃={}条, 耗时={}ms, hasMore={}",
                userId, triggerType, safeActiveNotes.size(), pendingNotes.size(), retiredCount[0],
                System.currentTimeMillis() - startMs, hasMore);
        return new ConsolidateOutcome(saved, hasMore);
    }

    private String resolvePendingStatus(Long noteId, Set<Long> activeIds, Set<Long> supersededIds, Set<Long> noiseIds) {
        if (noiseIds.contains(noteId)) {
            return "NOISE";
        }
        if (activeIds.contains(noteId)) {
            return "ACTIVE";
        }
        if (!supersededIds.contains(noteId)) {
            log.warn("[Dreaming] 对账守卫发现未分类新增笔记，按 SUPERSEDED 保底归档 noteId={}", noteId);
        }
        return "SUPERSEDED";
    }

    private String resolveExistingActiveStatus(UserMemoryNote prevActive,
                                             Set<Long> activeIds,
                                             Set<Long> supersededIds,
                                             Set<Long> noiseIds,
                                             List<UserMemoryNote> newActivePending,
                                             List<DreamResult.ConflictResolution> conflicts) {
        Long noteId = prevActive.getId();
        if (supersededIds.contains(noteId)) {
            if (!hasConflictJustification(prevActive, newActivePending, conflicts)) {
                log.warn("[Dreaming] 对账守卫拦截无依据的跨维误淘汰，强制保留为 ACTIVE noteId={}, content={}",
                        noteId, prevActive.getContent());
                return "ACTIVE";
            }
            return "SUPERSEDED";
        }
        if (noiseIds.contains(noteId)) {
            return "NOISE";
        }
        if (!activeIds.contains(noteId)) {
            // 代码级防静默消失守卫：未被明确覆盖或标噪的既有 ACTIVE 笔记必须保留在活跃账本
            log.warn("[Dreaming] 对账守卫拦截历史 ACTIVE 笔记静默遗漏，强制保留为 ACTIVE noteId={}", noteId);
        }
        return "ACTIVE";
    }

    private List<String> findLedgerAnomalies(List<UserMemoryNote> safeActiveNotes,
                                             List<UserMemoryNote> pendingNotes,
                                             DreamResult result) {
        if (safeActiveNotes.isEmpty()) {
            return List.of();
        }
        Set<Long> activeIds = Set.copyOf(result.activeNoteIds());
        Set<Long> supersededIds = Set.copyOf(result.supersededNoteIds());
        Set<Long> noiseIds = Set.copyOf(result.noiseNoteIds());
        List<UserMemoryNote> newActivePending = pendingNotes.stream()
                .filter(n -> activeIds.contains(n.getId()) && !noiseIds.contains(n.getId()))
                .toList();
        if (newActivePending.isEmpty()) {
            return List.of(); // 纯噪音批由冻结守卫直接处理，无需浪费纠偏重调
        }

        List<String> issues = new ArrayList<>();
        List<UserMemoryNote> expectedKept = new ArrayList<>();
        for (UserMemoryNote prev : safeActiveNotes) {
            Long id = prev.getId();
            if (!activeIds.contains(id) && !supersededIds.contains(id) && !noiseIds.contains(id)) {
                issues.add("漏分类既有 ACTIVE 笔记 id=" + id + "（" + prev.getContent() + "）");
                expectedKept.add(prev);
            } else if ((supersededIds.contains(id) || noiseIds.contains(id))
                    && !hasConflictJustification(prev, newActivePending, result.conflictResolutions())) {
                issues.add("误淘汰与本轮无关的既有 ACTIVE 笔记 id=" + id + "（" + prev.getContent() + "），必须改回 active_note_ids");
                expectedKept.add(prev);
            } else if (activeIds.contains(id)) {
                expectedKept.add(prev);
            }
        }
        String summary = result.summaryText() == null ? "" : result.summaryText();
        for (UserMemoryNote kept : expectedKept) {
            String c = kept.getContent() == null ? "" : kept.getContent();
            if ((c.contains("过敏") && !summary.contains("过敏"))
                    || (c.contains("红眼") && !summary.contains("红眼"))) {
                issues.add("summary_text 遗漏了仍生效的高优先级约束（" + c + "）");
            }
        }
        return issues;
    }

    private boolean hasConflictJustification(UserMemoryNote prevActive,
                                             List<UserMemoryNote> newActivePending,
                                             List<DreamResult.ConflictResolution> conflicts) {
        Set<String> candidateTextBigrams = new HashSet<>();
        for (UserMemoryNote n : newActivePending) {
            candidateTextBigrams.addAll(cjkBigrams(n.getContent()));
        }
        if (conflicts != null) {
            for (DreamResult.ConflictResolution c : conflicts) {
                candidateTextBigrams.addAll(cjkBigrams(c.dimension()));
                candidateTextBigrams.addAll(cjkBigrams(c.oldValue()));
                candidateTextBigrams.addAll(cjkBigrams(c.newValue()));
            }
        }
        for (String bg : cjkBigrams(prevActive.getContent())) {
            if (candidateTextBigrams.contains(bg)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> cjkBigrams(String text) {
        Set<String> set = new HashSet<>();
        if (!StringUtils.hasText(text)) {
            return set;
        }
        StringBuilder letters = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN) {
                letters.append(ch);
            }
        }
        for (int i = 0; i + 1 < letters.length(); i++) {
            set.add(letters.substring(i, i + 2));
        }
        return set;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化 JSON 失败", e);
        }
    }

    private UserGoldenProfile upsertProfileWithOptimisticLock(Long userId, String cleanSummary,
            int expectedVersion) {
        LocalDateTime now = LocalDateTime.now();
        if(expectedVersion == 0){
            UserGoldenProfile created = UserGoldenProfile.builder()
                    .userId(userId)
                    .summaryText(cleanSummary)
                    .version(1)
                    .lastDreamAt(now)
                    .build();
            profileMapper.insert(created);
            return created;
        }
        int rows = profileMapper.updateSummaryWithVersion(userId, cleanSummary, expectedVersion, now);
        if(rows == 0){
            throw new IllegalStateException("黄金画像乐观锁冲突 userId=" + userId + ", version=" + expectedVersion);
        }
        return profileMapper.selectById(userId);
    }

    private DreamResult callDreamModel(String systemPrompt, String userPrompt) {
        List<Msg> msgs = List.of(
                Msg.builder().role(MsgRole.SYSTEM).textContent(systemPrompt).build(),
                Msg.builder().role(MsgRole.USER).textContent(userPrompt).build());
        String raw = dreamModel.stream(msgs, List.of(), GenerateOptions.builder().temperature(0.0).build())
                .flatMapIterable(ChatResponse::getContent)
                .filter(TextBlock.class::isInstance)
                .cast(TextBlock.class)
                .mapNotNull(TextBlock::getText)
                .collect(Collectors.joining())
                .timeout(Duration.ofSeconds(45))
                .block();
        return parseDreamResult(raw);
    }

    private DreamResult parseDreamResult(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new IllegalStateException("Dreaming 模型返回空响应");
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalStateException("Dreaming 模型输出不含合法JSON: " + raw);
        }
        try {
            return objectMapper.readValue(raw.substring(start, end + 1),
                    DreamResult.class);
        } catch (Exception e) {
            throw new IllegalStateException("Dreaming JSON 解析失败: " +
                    e.getMessage(), e);
        }
    }

}
