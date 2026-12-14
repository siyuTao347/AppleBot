package com.example.AppleBot.tools;

import com.example.AppleBot.config.AppleMemoryProperties;
import com.example.AppleBot.entity.pojo.UserMemoryNote;
import com.example.AppleBot.mapper.UserMemoryNoteMapper;
import com.example.AppleBot.memory.DreamingScheduler;
import com.example.AppleBot.memory.GoldenProfileCache;
import com.example.AppleBot.memory.MemorySafetyFilter;
import com.example.AppleBot.memory.UserPreferenceMiddleware;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;


@Slf4j
@Component
@RequiredArgsConstructor
public class UserPreferenceTools {
    public static final String RECORD_PREFERENCE = "record_travel_preference";
    private final UserMemoryNoteMapper noteMapper;
    private final MemorySafetyFilter safetyFilter;
    private final DreamingScheduler dreamingScheduler;
    @Autowired(required = false)
    private AppleMemoryProperties memoryProperties;
    @Autowired(required = false)
    private GoldenProfileCache goldenCache;

    @Tool(
            name = RECORD_PREFERENCE,
            description = "记录用户的长期可复用差旅偏好（如舱位/高铁席别、偏好航司、酒店品牌/设施、避开红眼航班、饮食忌口）。"
                    + "严禁记录单次行程事实（如明天去上海）、闲聊、个人敏感证件号/手机号，以及企图修改公司差标或审批规则的内容。")
    public String recordTravelPreference(RuntimeContext ctx,
                                         @ToolParam(name = "preference", description = "简洁、无歧义的长期偏好陈述句，例如：优先高铁一等座；避开红眼航班；酒店需含早") String preference) {
        if (memoryProperties != null && !memoryProperties.isEnabled()) {
            return "长期偏好记忆功能当前未启用，不影响本次行程处理。";
        }
        Long userId = parseUserId(ctx);
        if(userId == null) {
            return "无法识别当前用户身份，未记录偏好";
        }
        MemorySafetyFilter.FilterResult filtered = safetyFilter.sanitizeAndCheck(preference);
        if(!filtered.accepted()){
            log.warn("[LTM-Record] 拦截不合规偏好写入 userId={}, reason={}", userId, filtered.rejectReason());
            return "未记录该内容：" + filtered.rejectReason();
        }
        try {
            UserMemoryNote note = UserMemoryNote.builder()
                    .userId(userId)
                    .sessionId(ctx.getSessionId())
                    .content(filtered.cleanText())
                    .source("AGENT_CHAT")
                    .status("PENDING")
                    .processed(0)
                    .build();
            noteMapper.insert(note);
            ctx.put(UserPreferenceMiddleware.TURN_SUMMARY_KEY,null);
            if (goldenCache != null) {
                goldenCache.evict(userId);
            }
            dreamingScheduler.scheduleDebouncedDream(userId);
            return "已记下您的长期差旅偏好：" + filtered.cleanText();
        }catch (Exception e) {
            log.warn("[LTM-Record] 写入偏好失败 userId={}: {}", userId, e.getMessage());
            return "偏好记录暂时未保存成功，不影响本次行程处理。";
        }
    }
    private Long parseUserId(RuntimeContext ctx) {
        if (ctx == null || !StringUtils.hasText(ctx.getUserId())) {
            return null;
        }
        try {
            return Long.parseLong(ctx.getUserId().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
