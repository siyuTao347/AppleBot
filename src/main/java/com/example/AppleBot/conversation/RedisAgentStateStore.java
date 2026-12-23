package com.example.AppleBot.conversation;

import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.util.JsonUtils;
import org.redisson.api.RBucket;
import org.redisson.api.RList;
import org.redisson.api.RSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 基于项目现有 Redisson 3.52.0 客户端实现的跨节点 AgentStateStore。
 * 规避 agentscope-core 内置 RedissonAgentStateStore 依赖旧版 RScript$ReturnType.LONG 的二进制兼容问题，
 * 并统一为运行态键设置 TTL 防止 Redis 无限膨胀。
 */
public class RedisAgentStateStore implements AgentStateStore {

    private static final String DEFAULT_KEY_PREFIX = "applebot:agent:state:";
    private static final String KEYS_INDEX_SUFFIX = ":_keys";
    private static final int MAX_STATE_BYTES = 512 * 1024;
    private static final Duration DEFAULT_TTL = Duration.ofHours(24);

    private final RedissonClient redissonClient;
    private final String keyPrefix;
    private final Duration ttl;

    public RedisAgentStateStore(RedissonClient redissonClient) {
        this(redissonClient, DEFAULT_KEY_PREFIX, DEFAULT_TTL);
    }

    public RedisAgentStateStore(RedissonClient redissonClient, String keyPrefix, Duration ttl) {
        Assert.notNull(redissonClient, "redissonClient 不能为空");
        Assert.hasText(keyPrefix, "keyPrefix 不能为空");
        Assert.notNull(ttl, "ttl 不能为空");
        this.redissonClient = redissonClient;
        this.keyPrefix = keyPrefix;
        this.ttl = ttl;
    }

    @Override
    public void save(String userId, String sessionId, String stateKey, State state) {
        Assert.hasText(stateKey, "stateKey 不能为空");
        if (state == null) {
            delete(userId, sessionId, stateKey);
            return;
        }
        String slot = slotPrefix(userId, sessionId);
        String singleKey = stateBucketKey(slot, stateKey);
        String json = JsonUtils.getJsonCodec().toJson(state);
        if (state instanceof AgentState && json.getBytes(StandardCharsets.UTF_8).length > MAX_STATE_BYTES) {
            // 异常退出也可能直接保存状态，裁剪副本，不能改动执行中的工具断点。
            AgentState copy = JsonUtils.getJsonCodec().fromJson(json, AgentState.class);
            ContextBudgetMiddleware.boundToolResults(copy.contextMutable(), 16_000);
            ConversationHistoryMiddleware.trimContextByUserTurns(copy.contextMutable(), 1);
            json = JsonUtils.getJsonCodec().toJson(copy);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_STATE_BYTES) {
                throw new IllegalStateException("当前轮运行态超过 512 KiB，保留原有断点");
            }
        }

        RBucket<String> bucket = redissonClient.getBucket(singleKey, StringCodec.INSTANCE);
        bucket.set(json, ttl);
        trackKey(slot, singleKey);
    }

    @Override
    public void save(String userId, String sessionId, String stateKey, List<? extends State> states) {
        Assert.hasText(stateKey, "stateKey 不能为空");
        String slot = slotPrefix(userId, sessionId);
        String listKey = stateListKey(slot, stateKey);
        RList<String> list = redissonClient.getList(listKey, StringCodec.INSTANCE);
        list.clear();
        if (states == null || states.isEmpty()) {
            untrackKey(slot, listKey);
            return;
        }
        List<String> serialized = new ArrayList<>(states.size());
        for (State state : states) {
            serialized.add(JsonUtils.getJsonCodec().toJson(state));
        }
        list.addAll(serialized);
        list.expire(ttl);
        trackKey(slot, listKey);
    }

    @Override
    public <T extends State> Optional<T> get(String userId, String sessionId, String stateKey, Class<T> clazz) {
        if (!StringUtils.hasText(stateKey)) {
            return Optional.empty();
        }
        String singleKey = stateBucketKey(slotPrefix(userId, sessionId), stateKey);
        RBucket<String> bucket = redissonClient.getBucket(singleKey, StringCodec.INSTANCE);
        String json = bucket.get();
        if (!StringUtils.hasText(json)) {
            return Optional.empty();
        }
        return Optional.ofNullable(JsonUtils.getJsonCodec().fromJson(json, clazz));
    }

    @Override
    public <T extends State> List<T> getList(String userId, String sessionId, String stateKey, Class<T> clazz) {
        if (!StringUtils.hasText(stateKey)) {
            return List.of();
        }
        String listKey = stateListKey(slotPrefix(userId, sessionId), stateKey);
        RList<String> list = redissonClient.getList(listKey, StringCodec.INSTANCE);
        List<String> rawItems = list.readAll();
        if (rawItems == null || rawItems.isEmpty()) {
            return List.of();
        }
        List<T> result = new ArrayList<>(rawItems.size());
        for (String raw : rawItems) {
            if (StringUtils.hasText(raw)) {
                T parsed = JsonUtils.getJsonCodec().fromJson(raw, clazz);
                if (parsed != null) {
                    result.add(parsed);
                }
            }
        }
        return result;
    }

    @Override
    public boolean exists(String userId, String sessionId) {
        RSet<String> index = redissonClient.getSet(slotPrefix(userId, sessionId) + KEYS_INDEX_SUFFIX,
                StringCodec.INSTANCE);
        return index.isExists() && !index.isEmpty();
    }

    @Override
    public void delete(String userId, String sessionId) {
        String slot = slotPrefix(userId, sessionId);
        String indexKey = slot + KEYS_INDEX_SUFFIX;
        RSet<String> index = redissonClient.getSet(indexKey, StringCodec.INSTANCE);
        Set<String> tracked = index.readAll();
        List<String> keysToDelete = new ArrayList<>();
        if (tracked != null) {
            keysToDelete.addAll(tracked);
        }
        keysToDelete.add(indexKey);
        redissonClient.getKeys().delete(keysToDelete.toArray(String[]::new));
    }

    @Override
    public void delete(String userId, String sessionId, String stateKey) {
        if (!StringUtils.hasText(stateKey)) {
            return;
        }
        String slot = slotPrefix(userId, sessionId);
        String singleKey = stateBucketKey(slot, stateKey);
        String listKey = stateListKey(slot, stateKey);
        redissonClient.getKeys().delete(singleKey, listKey);
        RSet<String> index = redissonClient.getSet(slot + KEYS_INDEX_SUFFIX, StringCodec.INSTANCE);
        if (index.isExists()) {
            index.remove(singleKey);
            index.remove(listKey);
        }
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        String userPrefix = keyPrefix + encodeSegment(userId) + ":";
        Iterable<String> matched = redissonClient.getKeys().getKeysByPattern(userPrefix + "*" + KEYS_INDEX_SUFFIX);
        Set<String> sessions = new HashSet<>();
        if (matched == null) {
            return sessions;
        }
        for (String key : matched) {
            if (key.startsWith(userPrefix) && key.endsWith(KEYS_INDEX_SUFFIX)) {
                String encodedSession = key.substring(userPrefix.length(), key.length() - KEYS_INDEX_SUFFIX.length());
                sessions.add(URLDecoder.decode(encodedSession, StandardCharsets.UTF_8));
            }
        }
        return sessions;
    }

    @Override
    public void close() {
        // RedissonClient 生命周期由 Spring RedissonConfig 托管，此处不主动关闭共享客户端。
    }

    private void trackKey(String slot, String targetKey) {
        RSet<String> index = redissonClient.getSet(slot + KEYS_INDEX_SUFFIX, StringCodec.INSTANCE);
        index.add(targetKey);
        index.expire(ttl);
    }

    private void untrackKey(String slot, String targetKey) {
        RSet<String> index = redissonClient.getSet(slot + KEYS_INDEX_SUFFIX, StringCodec.INSTANCE);
        if (index.isExists()) {
            index.remove(targetKey);
        }
    }

    private String slotPrefix(String userId, String sessionId) {
        return keyPrefix + encodeSegment(userId) + ":" + encodeSegment(sessionId);
    }

    private String stateBucketKey(String slot, String stateKey) {
        return slot + ":s:" + encodeSegment(stateKey);
    }

    private String stateListKey(String slot, String stateKey) {
        return slot + ":l:" + encodeSegment(stateKey);
    }

    private String encodeSegment(String raw) {
        String normalized = Objects.toString(raw, "default").trim();
        if (normalized.isEmpty()) {
            normalized = "default";
        }
        return URLEncoder.encode(normalized, StandardCharsets.UTF_8);
    }
}
