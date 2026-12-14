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

        //获取当前笔记
        UserGoldenProfile current = profileMapper.selectById(userId);
        String beforeSummary = current !=null ? current.getSummaryText() : "";
        int expectedVersion = current != null ? current.getVersion() : 0;

        // 提纯
        String userPrompt = DreamPromptBuilder.buildUserPrompt(beforeSummary, pendingNotes);
        DreamResult result = callDreamModel(DreamPromptBuilder.SYSTEM_PROMPT,userPrompt);

        //安全净化
        String cleanSummary = safetyFilter.sanitizeSummaryForStorage(result.summaryText(), props.getMaxSummaryChars());
        //MySQL 本地事务原子提交：乐观锁更新画像 + 标记笔记状态 + 写审计日志
        UserGoldenProfile saved = transactionTemplate.execute(status -> {
            UserGoldenProfile updated = upsertProfileWithOptimisticLock(userId, cleanSummary, expectedVersion);

            Set<Long> activeIds = Set.copyOf(result.activeNoteIds());
            Set<Long> noiseIds = Set.copyOf(result.noiseNoteIds());
            LocalDateTime now = LocalDateTime.now();
            for (UserMemoryNote note : pendingNotes) {
                String finalStatus = noiseIds.contains(note.getId()) ? "NOISE"
                        : (activeIds.contains(note.getId()) ? "ACTIVE" : "SUPERSEDED");
                noteMapper.markProcessed(note.getId(), finalStatus, now);
            }

            dreamLogMapper.insert(UserMemoryDreamLog.builder()
                    .userId(userId)
                    .triggerType(triggerType)
                    .consumedNoteIds(writeJson(pendingNotes.stream().map(UserMemoryNote::getId).toList()))
                    .beforeSummary(beforeSummary)
                    .afterSummary(cleanSummary)
                    .conflictNotes(writeJson(result.conflictResolutions()))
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
        log.info("[Dreaming] 完成 userId={}, trigger={}, 消化={}条, 耗时={}ms, hasMore={}",
                userId, triggerType, pendingNotes.size(), System.currentTimeMillis() - startMs, hasMore);
        return new ConsolidateOutcome(saved, hasMore);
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
                .timeout(Duration.ofSeconds(20))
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
