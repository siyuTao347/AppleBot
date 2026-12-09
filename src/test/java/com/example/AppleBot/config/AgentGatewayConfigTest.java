package com.example.AppleBot.config;

import com.example.AppleBot.conversation.RedisAgentStateStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RKeys;
import org.redisson.api.RList;
import org.redisson.api.RSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.context.annotation.Bean;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentGatewayConfigTest {

    @Test
    @DisplayName("agentStateStore 使用 RedisAgentStateStore 且不关闭共享 RedissonClient")
    void agentStateStore_usesRedisStoreWithoutClosingSharedClient() throws Exception {
        Method method = AgentGatewayConfig.class.getDeclaredMethod("agentStateStore", RedissonClient.class);
        Bean bean = method.getAnnotation(Bean.class);
        assertEquals("", bean.destroyMethod());

        RedissonClient redisson = mock(RedissonClient.class);
        AgentGatewayConfig config = new AgentGatewayConfig();
        AgentStateStore store = config.agentStateStore(redisson);
        assertInstanceOf(RedisAgentStateStore.class, store);

        store.close();
        verify(redisson, never()).shutdown();
    }

    @Test
    @DisplayName("RedisAgentStateStore 支持跨节点存取单个状态、列表状态、会话列举与删除")
    @SuppressWarnings("unchecked")
    void redisAgentStateStore_roundTripsSingleAndListStatesAcrossNodes() {
        Map<String, String> buckets = new HashMap<>();
        Map<String, List<String>> lists = new HashMap<>();
        Map<String, Set<String>> sets = new HashMap<>();

        RedissonClient redisson = mock(RedissonClient.class);
        RKeys keys = mock(RKeys.class);
        when(redisson.getKeys()).thenReturn(keys);
        when(redisson.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenAnswer(inv -> {
            String k = inv.getArgument(0);
            RBucket<String> bucket = mock(RBucket.class);
            doAnswer(a -> {
                buckets.put(k, a.getArgument(0));
                return null;
            }).when(bucket).set(anyString(), any(Duration.class));
            when(bucket.get()).thenAnswer(a -> buckets.get(k));
            return bucket;
        });
        when(redisson.getList(anyString(), eq(StringCodec.INSTANCE))).thenAnswer(inv -> {
            String k = inv.getArgument(0);
            RList<String> list = mock(RList.class);
            doAnswer(a -> {
                lists.remove(k);
                return null;
            }).when(list).clear();
            when(list.addAll(anyCollection())).thenAnswer(a -> {
                Collection<String> items = a.getArgument(0);
                return lists.computeIfAbsent(k, ignored -> new ArrayList<>()).addAll(items);
            });
            when(list.readAll()).thenAnswer(a -> lists.getOrDefault(k, List.of()));
            return list;
        });
        when(redisson.getSet(anyString(), eq(StringCodec.INSTANCE))).thenAnswer(inv -> {
            String k = inv.getArgument(0);
            RSet<String> set = mock(RSet.class);
            when(set.isExists()).thenAnswer(a -> sets.containsKey(k));
            when(set.isEmpty()).thenAnswer(a -> sets.getOrDefault(k, Set.of()).isEmpty());
            when(set.add(anyString())).thenAnswer(a -> sets.computeIfAbsent(k, ignored -> new HashSet<>())
                    .add(a.getArgument(0)));
            when(set.remove(anyString())).thenAnswer(a -> sets.getOrDefault(k, Set.of()).remove(a.getArgument(0)));
            when(set.readAll()).thenAnswer(a -> new HashSet<>(sets.getOrDefault(k, Set.of())));
            return set;
        });
        when(keys.delete(any(String[].class))).thenAnswer(inv -> {
            long removed = 0;
            for (Object arg : inv.getArguments()) {
                String k = String.valueOf(arg);
                if (buckets.remove(k) != null) {
                    removed++;
                }
                if (lists.remove(k) != null) {
                    removed++;
                }
                if (sets.remove(k) != null) {
                    removed++;
                }
            }
            return removed;
        });
        when(keys.getKeysByPattern(anyString())).thenAnswer(inv -> {
            String pattern = inv.getArgument(0);
            String prefix = pattern.substring(0, pattern.indexOf('*'));
            String suffix = pattern.substring(pattern.indexOf('*') + 1);
            return sets.keySet().stream()
                    .filter(k -> k.startsWith(prefix) && k.endsWith(suffix))
                    .toList();
        });

        AgentStateStore writerNode = new AgentGatewayConfig().agentStateStore(redisson);
        AgentStateStore readerNode = new AgentGatewayConfig().agentStateStore(redisson);

        AgentState state = AgentState.builder()
                .userId("u:1")
                .sessionId("s:1")
                .context(List.of(Msg.builder().role(MsgRole.USER).textContent("查明天北京到上海").build()))
                .build();
        writerNode.save("u:1", "s:1", "agent_state", state);
        writerNode.save("u:1", "s:1", "agent_history", List.of(state));

        assertTrue(readerNode.exists("u:1", "s:1"));
        assertEquals(Set.of("s:1"), readerNode.listSessionIds("u:1"));

        Optional<AgentState> loaded = readerNode.get("u:1", "s:1", "agent_state", AgentState.class);
        assertTrue(loaded.isPresent());
        assertEquals("u:1", loaded.get().getUserId());
        assertEquals("查明天北京到上海", loaded.get().getContext().getFirst().getTextContent());

        List<AgentState> loadedList = readerNode.getList("u:1", "s:1", "agent_history", AgentState.class);
        assertEquals(1, loadedList.size());
        assertEquals("s:1", loadedList.getFirst().getSessionId());

        readerNode.delete("u:1", "s:1");
        assertFalse(writerNode.exists("u:1", "s:1"));
        assertTrue(writerNode.get("u:1", "s:1", "agent_state", AgentState.class).isEmpty());
        assertTrue(writerNode.getList("u:1", "s:1", "agent_history", AgentState.class).isEmpty());
    }
}
