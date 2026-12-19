package com.example.AppleBot.conversation;

import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.tools.middleware.travelHook.PromptInjectionGuardMiddleware;
import io.agentscope.core.agent.RuntimeContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class SessionWorkStateStore {
    private static final int MAX_FIELD_CHARS = 300;
    private final RedissonClient redissonClient;

    public void mergeFromContext(RuntimeContext ctx , Map<String,String> patch){
        ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
        if(turn != null && StringUtils.hasText(turn.sessionId())){
            merge(turn.sessionId(),patch);
        }
    }
    public void merge(String sessionId, Map<String,String> patch){
        if (!StringUtils.hasText(sessionId) || patch == null || patch.isEmpty()) {
            return;
        }
        Map<String, String> clean = new LinkedHashMap<>();
        patch.forEach((k, v) -> {
            if (StringUtils.hasText(k) && StringUtils.hasText(v)) {
                String safe = PromptInjectionGuardMiddleware.escapeControlTags(v.trim());
                clean.put(k, safe.length() > MAX_FIELD_CHARS ? safe.substring(0, MAX_FIELD_CHARS) : safe);
            }
        });
        if (clean.isEmpty()) {
            return;
        }
        try {
            RMap<String, String> map = redissonClient.getMap(
                    FeishuRedisKey.STM_WORK_STATE.key(sessionId), StringCodec.INSTANCE);
            map.putAll(clean);
            map.expire(FeishuRedisKey.STM_WORK_STATE.getTtl());
        } catch (Exception e) {
            log.warn("写入会话黑板失败, sessionId={}, err={}", sessionId, e.getMessage());
        }
    }
    public void removeField(String sessionId, String fieldKey) {
        if (!StringUtils.hasText(sessionId) || !StringUtils.hasText(fieldKey)) {
            return;
        }
        try {
            redissonClient.getMap(FeishuRedisKey.STM_WORK_STATE.key(sessionId), StringCodec.INSTANCE)
                    .remove(fieldKey);
        } catch (Exception e) {
            log.warn("清理会话黑板字段失败, sessionId={}, field={}", sessionId, fieldKey);
        }
    }

    public void removeFieldsFromContext(RuntimeContext ctx, String... fieldKeys) {
        ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
        if (turn != null && StringUtils.hasText(turn.sessionId())) {
            removeFields(turn.sessionId(), fieldKeys);
        }
    }

    public void removeFields(String sessionId, String... fieldKeys) {
        if (!StringUtils.hasText(sessionId) || fieldKeys == null || fieldKeys.length == 0) {
            return;
        }
        String[] valid = Arrays.stream(fieldKeys)
                .filter(StringUtils::hasText)
                .toArray(String[]::new);
        if (valid.length == 0) {
            return;
        }
        try {
            redissonClient.getMap(FeishuRedisKey.STM_WORK_STATE.key(sessionId), StringCodec.INSTANCE)
                    .fastRemove(valid);
        } catch (Exception e) {
            log.warn("批量清理会话黑板字段失败, sessionId={}, fields={}, err={}",
                    sessionId, Arrays.toString(valid), e.getMessage());
        }
    }

    public void removeFieldIfEquals(RuntimeContext ctx, String fieldKey, String expectedValue) {
        ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
        if (turn == null || !StringUtils.hasText(turn.sessionId())
                || !StringUtils.hasText(fieldKey) || !StringUtils.hasText(expectedValue)) {
            return;
        }
        try {
            redissonClient.getMap(FeishuRedisKey.STM_WORK_STATE.key(turn.sessionId()), StringCodec.INSTANCE)
                    .remove(fieldKey, expectedValue.trim());
        } catch (Exception e) {
            log.warn("按值清理会话黑板字段失败, sessionId={}, field={}, err={}",
                    turn.sessionId(), fieldKey, e.getMessage());
        }
    }

    public SessionWorkState loadFromContext(RuntimeContext ctx) {
        ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
        if (turn == null || !StringUtils.hasText(turn.sessionId())) {
            return SessionWorkState.fromMap(Map.of());
        }
        return load(turn.sessionId());
    }

    public SessionWorkState load(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return SessionWorkState.fromMap(Map.of());
        }
        try {
            RMap<String, String> map = redissonClient.getMap(
                    FeishuRedisKey.STM_WORK_STATE.key(sessionId), StringCodec.INSTANCE);
            return SessionWorkState.fromMap(map.readAllMap());
        } catch (Exception e) {
            log.warn("读取会话黑板失败，降级为空状态, sessionId={}, err={}", sessionId, e.getMessage());
            return SessionWorkState.fromMap(Map.of());
        }
    }

    public void clear(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return;
        }
        try {
            redissonClient.getMap(FeishuRedisKey.STM_WORK_STATE.key(sessionId), StringCodec.INSTANCE).delete();
        } catch (Exception e) {
            log.warn("清理会话黑板失败, sessionId={}, err={}", sessionId, e.getMessage());
        }
    }
}
