package com.example.AppleBot.conversation;

import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.tools.middleware.travelHook.PromptInjectionGuardMiddleware;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Optional;

@Slf4j
@Component
@RequiredArgsConstructor
public class SessionWorkStateStore {
    private static final int MAX_FIELD_CHARS = 300;
    static final String DIRTY_KEY = "_dirty";
    private static final String DIRTY_FLAG = "1";
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {};

    private final RedissonClient redissonClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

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
        boolean touchedPersistent = false;
        for (Map.Entry<String, String> entry : patch.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (StringUtils.hasText(k) && StringUtils.hasText(v) && !DIRTY_KEY.equals(k)) {
                clean.put(k, sanitizeValue(v));
                if (SessionWorkState.isPersistentKey(k)) {
                    touchedPersistent = true;
                }
            }
        }
        if (clean.isEmpty()) {
            return;
        }
        if (touchedPersistent) {
            clean.put(DIRTY_KEY, DIRTY_FLAG);
        }
        try {
            RMap<String, String> map = workStateMap(sessionId);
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
            RMap<String, String> map = workStateMap(sessionId);
            String removed = map.remove(fieldKey);
            if (removed != null && SessionWorkState.isPersistentKey(fieldKey)) {
                markDirty(map);
            }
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
                .filter(k -> !DIRTY_KEY.equals(k))
                .toArray(String[]::new);
        if (valid.length == 0) {
            return;
        }
        try {
            RMap<String, String> map = workStateMap(sessionId);
            long removed = map.fastRemove(valid);
            if (removed > 0 && Arrays.stream(valid).anyMatch(SessionWorkState::isPersistentKey)) {
                markDirty(map);
            }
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
            RMap<String, String> map = workStateMap(turn.sessionId());
            boolean removed = map.remove(fieldKey, expectedValue.trim());
            if (removed && SessionWorkState.isPersistentKey(fieldKey)) {
                markDirty(map);
            }
        } catch (Exception e) {
            log.warn("按值清理会话黑板字段失败, sessionId={}, field={}, err={}",
                    turn.sessionId(), fieldKey, e.getMessage());
        }
    }

    /** 若本轮有业务槽位变更，返回待捎带落库的 JSON 快照（不含 ongoing_tasks 与 _dirty）。 */
    public Optional<String> peekDirtySnapshotJson(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return Optional.empty();
        }
        try {
            Map<String, String> raw = workStateMap(sessionId).readAllMap();
            if (raw == null || !DIRTY_FLAG.equals(raw.get(DIRTY_KEY))) {
                return Optional.empty();
            }
            Map<String, String> persistent = SessionWorkState.fromMap(raw).toPersistentMap();
            return Optional.of(objectMapper.writeValueAsString(persistent));
        } catch (Exception e) {
            log.warn("读取会话黑板脏快照失败, sessionId={}, err={}", sessionId, e.getMessage());
            return Optional.empty();
        }
    }

    public void clearDirtyFlag(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return;
        }
        try {
            workStateMap(sessionId).fastRemove(DIRTY_KEY);
        } catch (Exception e) {
            log.warn("清理会话黑板脏标记失败, sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    /** 冷启动/Redis 过期回源：仅当 Redis 无业务槽位且无未刷盘脏标时，从 MySQL JSON 回填热缓存。 */
    public boolean hydrateIfAbsent(String sessionId, String workStateJson) {
        if (!StringUtils.hasText(sessionId) || !StringUtils.hasText(workStateJson)) {
            return false;
        }
        Map<String, String> clean = parsePersistentJson(workStateJson);
        if (clean.isEmpty()) {
            return false;
        }
        try {
            RMap<String, String> map = workStateMap(sessionId);
            Map<String, String> current = map.readAllMap();
            if (current != null && (DIRTY_FLAG.equals(current.get(DIRTY_KEY))
                    || !SessionWorkState.fromMap(current).toPersistentMap().isEmpty())) {
                return false;
            }
            map.putAll(clean);
            map.expire(FeishuRedisKey.STM_WORK_STATE.getTtl());
            return true;
        } catch (Exception e) {
            log.warn("回填会话黑板失败, sessionId={}, err={}", sessionId, e.getMessage());
            return false;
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
            return SessionWorkState.fromMap(workStateMap(sessionId).readAllMap());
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
            workStateMap(sessionId).delete();
        } catch (Exception e) {
            log.warn("清理会话黑板失败, sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    private RMap<String, String> workStateMap(String sessionId) {
        return redissonClient.getMap(FeishuRedisKey.STM_WORK_STATE.key(sessionId), StringCodec.INSTANCE);
    }

    private void markDirty(RMap<String, String> map) {
        map.put(DIRTY_KEY, DIRTY_FLAG);
        map.expire(FeishuRedisKey.STM_WORK_STATE.getTtl());
    }

    private Map<String, String> parsePersistentJson(String json) {
        try {
            Map<String, String> raw = objectMapper.readValue(json, STRING_MAP_TYPE);
            if (raw == null || raw.isEmpty()) {
                return Map.of();
            }
            Map<String, String> clean = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : raw.entrySet()) {
                if (SessionWorkState.isPersistentKey(entry.getKey()) && StringUtils.hasText(entry.getValue())) {
                    clean.put(entry.getKey(), sanitizeValue(entry.getValue()));
                }
            }
            return clean;
        } catch (Exception e) {
            log.warn("解析持久化会话黑板 JSON 失败，已忽略: err={}", e.getMessage());
            return Map.of();
        }
    }

    private static String sanitizeValue(String raw) {
        String safe = PromptInjectionGuardMiddleware.escapeControlTags(raw.trim());
        return safe.length() > MAX_FIELD_CHARS ? safe.substring(0, MAX_FIELD_CHARS) : safe;
    }
}
