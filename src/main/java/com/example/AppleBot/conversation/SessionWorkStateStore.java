package com.example.AppleBot.conversation;

import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.fasterxml.jackson.core.JsonProcessingException;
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

import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static com.example.AppleBot.conversation.SessionWorkState.KEY_ONGOING_TASKS;
import static com.example.AppleBot.conversation.SessionWorkState.KEY_ORDER_NO;

@Slf4j
@Component
@RequiredArgsConstructor
public class SessionWorkStateStore {
    static final String DIRTY_KEY = "_dirty";
    private static final String DIRTY_FLAG = "1";
    private static final String SNAPSHOT = "work_state_json";

    private final RedissonClient redissonClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public void mergeFromContext(RuntimeContext ctx, Map<String, String> patch) {
        ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
        if (turn != null) {
            merge(turn.sessionId(), patch);
        }
    }

    public void merge(String sessionId, Map<String, String> patch) {
        if (!StringUtils.hasText(sessionId) || patch == null || patch.isEmpty()) {
            return;
        }
        String tasks = SessionWorkState.clean(patch.get(KEY_ONGOING_TASKS));
        if (tasks != null) {
            try {
                var map = workStateMap(sessionId);
                map.putAll(Map.of(KEY_ONGOING_TASKS, tasks));
                map.expire(FeishuRedisKey.STM_WORK_STATE.getTtl());
            } catch (Exception e) {
                log.warn("写入会话任务失败, sessionId={}, err={}", sessionId, e.getMessage());
            }
        }
        // 业务工具必须明确指定所属差旅单，不能将无主数据并入碰巧活跃的另一单。
        String orderNo = patch.get(KEY_ORDER_NO);
        if (SessionWorkState.validId(orderNo)) {
            update(sessionId, state -> state.merge(orderNo, patch));
        }
    }

    public boolean activateOrder(String sessionId, String orderNo) {
        return StringUtils.hasText(sessionId) && SessionWorkState.validId(orderNo)
                && update(sessionId, state -> state.orders().containsKey(orderNo)
                        ? state.merge(orderNo, Map.of()) : null);
    }

    public void removeBooking(RuntimeContext ctx, String orderNo, String bookingNo) {
        ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
        if (turn != null && StringUtils.hasText(turn.sessionId())
                && SessionWorkState.validId(orderNo) && SessionWorkState.validId(bookingNo)) {
            update(turn.sessionId(), state -> state.cancel(orderNo, bookingNo));
        }
    }

    public void clearOngoingTasks(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return;
        }
        try {
            workStateMap(sessionId).remove(KEY_ONGOING_TASKS);
        } catch (Exception e) {
            log.warn("清理会话任务失败, sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    private boolean update(String sessionId, UnaryOperator<SessionWorkState> change) {
        try {
            var map = workStateMap(sessionId);
            // 子工具可能并行更新不同订单。读改写与冷启动回填使用同一把会话锁。
            var lock = map.getLock(KEY_ORDER_NO);
            lock.lock();
            try {
                SessionWorkState previous = read(map.readAllMap());
                SessionWorkState next = change.apply(previous);
                if (next == null) {
                    return false;
                }
                if (next != previous) {
                    map.putAll(Map.of(SNAPSHOT, objectMapper.writeValueAsString(next), DIRTY_KEY, DIRTY_FLAG));
                    map.expire(FeishuRedisKey.STM_WORK_STATE.getTtl());
                }
                return true;
            } finally {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("更新会话订单失败, sessionId={}, err={}", sessionId, e.getMessage());
            return false;
        }
    }

    public Optional<String> peekDirtySnapshotJson(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return Optional.empty();
        }
        try {
            Map<String, String> raw = workStateMap(sessionId).readAllMap();
            if (!DIRTY_FLAG.equals(raw.get(DIRTY_KEY))) {
                return Optional.empty();
            }
            String json = raw.get(SNAPSHOT);
            return Optional.of(json != null ? json : objectMapper.writeValueAsString(SessionWorkState.fromMap(raw)));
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

    public boolean hydrateIfAbsent(String sessionId, String workStateJson) {
        if (!StringUtils.hasText(sessionId) || !StringUtils.hasText(workStateJson)) {
            return false;
        }
        try {
            var map = workStateMap(sessionId);
            if (hasLocalState(map)) {
                return false;
            }
            var root = objectMapper.readTree(workStateJson);
            SessionWorkState restored = root.has("orders")
                    ? objectMapper.treeToValue(root, SessionWorkState.class)
                    : SessionWorkState.fromMap(objectMapper.convertValue(root, new TypeReference<Map<String, String>>() {}));
            if (restored.orders().isEmpty() || restored.activeOrder() == null) {
                return false;
            }
            var lock = map.getLock(KEY_ORDER_NO);
            lock.lock();
            try {
                if (hasLocalState(map)) {
                    return false;
                }
                // 只恢复业务快照，不覆盖 Redis 中尚未完成的会话任务。
                map.putAll(Map.of(SNAPSHOT, objectMapper.writeValueAsString(restored)));
                map.expire(FeishuRedisKey.STM_WORK_STATE.getTtl());
                return true;
            } finally {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("回填会话黑板失败, sessionId={}, err={}", sessionId, e.getMessage());
            return false;
        }
    }

    private static boolean hasLocalState(RMap<String, String> map) {
        return map.containsKey(SNAPSHOT) || map.containsKey(DIRTY_KEY) || map.containsKey(KEY_ORDER_NO);
    }

    public SessionWorkState load(String sessionId) {
        if (StringUtils.hasText(sessionId)) {
            try {
                return read(workStateMap(sessionId).readAllMap());
            } catch (Exception e) {
                log.warn("读取会话黑板失败，降级为空状态, sessionId={}, err={}", sessionId, e.getMessage());
            }
        }
        return SessionWorkState.fromMap(Map.of());
    }

    private SessionWorkState read(Map<String, String> raw) throws JsonProcessingException {
        String json = raw.get(SNAPSHOT);
        if (json == null) {
            return SessionWorkState.fromMap(raw);
        }
        var saved = objectMapper.readValue(json, SessionWorkState.class);
        return new SessionWorkState(saved.activeOrderNo(), saved.orders(), raw.get(KEY_ONGOING_TASKS));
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
}
