package com.example.AppleBot.config;

import com.example.AppleBot.conversation.ConversationHistoryMiddleware;
import com.example.AppleBot.conversation.RedisAgentStateStore;
import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.example.AppleBot.mapper.UserMemoryNoteMapper;
import com.example.AppleBot.memory.DreamingScheduler;
import com.example.AppleBot.memory.MemorySafetyFilter;
import com.example.AppleBot.tools.AskUserTool;
import com.example.AppleBot.tools.UserPreferenceTools;
import com.example.AppleBot.tools.middleware.travelHook.PromptInjectionGuardMiddleware;
import com.example.AppleBot.tools.middleware.travelHook.SessionWorkStateMiddleware;
import com.example.AppleBot.tools.middleware.travelHook.TravelAccessMiddleware;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import io.agentscope.harness.agent.middleware.ToolResultEvictionMiddleware;
import reactor.core.publisher.Flux;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RKeys;
import org.redisson.api.RList;
import org.redisson.api.RSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

        state.contextMutable().addFirst(Msg.builder().role(MsgRole.USER).textContent("历史".repeat(100_000)).build());
        writerNode.save("u:1", "s:1", "agent_state", state);
        assertEquals(2, state.getContext().size(), "存储裁剪不能修改运行中的上下文");
        assertEquals(1, readerNode.get("u:1", "s:1", "agent_state", AgentState.class).orElseThrow().getContext().size());
        state.contextMutable().add(Msg.builder().role(MsgRole.USER).textContent("超长".repeat(100_000)).build());
        assertThrows(IllegalStateException.class, () -> writerNode.save("u:1", "s:1", "agent_state", state));
        assertEquals("查明天北京到上海", readerNode.get("u:1", "s:1", "agent_state", AgentState.class)
                .orElseThrow().getContext().getFirst().getTextContent());

        readerNode.delete("u:1", "s:1");
        assertFalse(writerNode.exists("u:1", "s:1"));
        assertTrue(writerNode.get("u:1", "s:1", "agent_state", AgentState.class).isEmpty());
        assertTrue(writerNode.getList("u:1", "s:1", "agent_history", AgentState.class).isEmpty());
    }

    @Test
    @DisplayName("masterAgent 收口工具集并在运行期拦截 general-purpose 与未授权工具")
    void masterAgent_restrictsToolkitAndBlocksGeneralPurposeOrUnlistedTools() {
        AtomicInteger subagentInvocations = new AtomicInteger();
        Model subagentModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                subagentInvocations.incrementAndGet();
                return Flux.just(ChatResponse.builder()
                        .id("sub-1")
                        .content(List.of(TextBlock.builder().text("已查询差旅单 TRV-1").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-subagent";
            }
        };

        List<List<ToolResultBlock>> seenResultsByTurn = new ArrayList<>();
        Model masterModel = new Model() {
            private int turn = 0;

            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                String prompt = messages.getFirst().getTextContent();
                assertTrue(prompt.contains("自定义主控角色"));
                assertTrue(prompt.contains("长期差旅偏好记忆"));
                assertTrue(prompt.contains(AgentGatewayConfig.SUBAGENT_SECURITY_GUARD.trim()));
                assertTrue(prompt.contains("意图识别结果"));
                List<ToolResultBlock> results = messages.stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .toList();
                if (!results.isEmpty()) {
                    seenResultsByTurn.add(results);
                }
                int current = turn++;
                if (current == 0) {
                    return Flux.just(ChatResponse.builder()
                            .id("m-0")
                            .content(List.of(
                                    new ToolUseBlock("c1", "agent_spawn",
                                            Map.of("agent_id", "general-purpose", "task", "越权执行"),
                                            "{\"agent_id\":\"general-purpose\",\"task\":\"越权执行\"}", null),
                                    new ToolUseBlock("c2", "web_fetch",
                                            Map.of("url", "http://127.0.0.1:8848"),
                                            "{\"url\":\"http://127.0.0.1:8848\"}", null)))
                            .build());
                }
                if (current == 1) {
                    return Flux.just(ChatResponse.builder()
                            .id("m-1")
                            .content(List.of(new ToolUseBlock("c3", "agent_spawn",
                                    Map.of("agent_id", BotAgentEnum.ITINERARY_MANAGE.getAgentId(), "task", "查差旅单"),
                                    "{\"agent_id\":\"" + BotAgentEnum.ITINERARY_MANAGE.getAgentId() + "\",\"task\":\"查差旅单\"}", null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("m-2")
                        .content(List.of(TextBlock.builder().text("完成").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-master";
            }
        };

        InMemoryAgentStateStore stateStore = new InMemoryAgentStateStore();
        List<SubagentSpec> specs = List.of(
                new SubagentSpec(BotAgentEnum.ITINERARY_MANAGE, "差旅单",
                        sid -> ReActAgent.builder().name(BotAgentEnum.ITINERARY_MANAGE.getAgentId())
                                .model(subagentModel).stateStore(stateStore).build()),
                new SubagentSpec(BotAgentEnum.PLAN_TRAVEL, "规划",
                        sid -> ReActAgent.builder().name(BotAgentEnum.PLAN_TRAVEL.getAgentId())
                                .model(subagentModel).stateStore(stateStore).build()),
                new SubagentSpec(BotAgentEnum.BOOKING_TRAVEL, "预订",
                        sid -> ReActAgent.builder().name(BotAgentEnum.BOOKING_TRAVEL.getAgentId())
                                .model(subagentModel).stateStore(stateStore).build()),
                new SubagentSpec(BotAgentEnum.CONSULT_TRAVEL, "政策",
                        sid -> ReActAgent.builder().name(BotAgentEnum.CONSULT_TRAVEL.getAgentId())
                                .model(subagentModel).stateStore(stateStore).build()));

        ConversationHistoryMiddleware passHistory = new ConversationHistoryMiddleware(null, stateStore) {
            @Override
            public Flux<AgentEvent> onAgent(Agent a, RuntimeContext c, AgentInput in,
                                            Function<AgentInput, Flux<AgentEvent>> next) {
                return next.apply(in);
            }
        };
        TravelAccessMiddleware passAccess = new TravelAccessMiddleware(null) {
            @Override
            public Flux<AgentEvent> onAgent(Agent a, RuntimeContext c, AgentInput in,
                                            Function<AgentInput, Flux<AgentEvent>> next) {
                return next.apply(in);
            }
        };
        IntentRoutingMiddleWare passIntent = new IntentRoutingMiddleWare() {
            @Override
            public Flux<AgentEvent> onAgent(Agent a, RuntimeContext c, AgentInput in,
                                            Function<AgentInput, Flux<AgentEvent>> next) {
                c.put("applebot.intent.result", "{\"intents\":[\"TRAVEL_APPLY\"]}");
                return next.apply(in);
            }
        };
        UserPreferenceTools prefTools = new UserPreferenceTools(
                mock(UserMemoryNoteMapper.class), new MemorySafetyFilter(), mock(DreamingScheduler.class));

        AgentGatewayConfig config = new AgentGatewayConfig();
        var env = new MockEnvironment();
        ReflectionTestUtils.setField(config, "environment", env);
        HarnessAgent master = config.masterAgentWithMemory(
                masterModel, stateStore, passIntent, passHistory, specs,
                new AskUserTool(), passAccess, new PromptInjectionGuardMiddleware(), prefTools, null,
                new SessionWorkStateMiddleware(null));

        assertTrue(master.getDelegate().getMiddlewares().stream()
                .anyMatch(com.example.AppleBot.conversation.ContextBudgetMiddleware.class::isInstance));
        assertNull(master.getCompactionHook(), "主控应显式关闭默认 CompactionMiddleware");
        assertTrue(master.getDelegate().getMiddlewares().stream()
                .noneMatch(m -> m instanceof CompactionMiddleware || m instanceof ToolResultEvictionMiddleware),
                "主控不得挂载默认摘要压缩与本地落盘驱逐中间件");

        Set<String> toolNames = master.getToolkit().getToolNames();
        assertTrue(toolNames.contains(AskUserTool.ASK_USER));
        assertTrue(toolNames.contains("switch_session_order"));
        assertTrue(toolNames.contains(UserPreferenceTools.RECORD_PREFERENCE));
        assertTrue(toolNames.contains("todo_write"));
        assertTrue(toolNames.contains("agent_spawn"));
        for (String forbidden : List.of(
                "web_fetch", "web_search", "execute", "read_file", "write_file",
                "edit_file", "list_files", "glob_files", "grep_files",
                "load_skill_through_path", "skill_manage", "memory_search", "memory_save")) {
            assertFalse(toolNames.contains(forbidden), "主控不应包含工具: " + forbidden);
        }

        env.setProperty("apple.prompts.master", "自定义主控角色");
        List<AgentEvent> events = master.streamEvents(
                        Msg.builder().role(MsgRole.USER).textContent("帮我查差旅单").build(),
                        RuntimeContext.builder().userId("1").sessionId("gw-test-sec").build())
                .collectList().block(Duration.ofSeconds(5));
        assertNotNull(events);

        List<ToolResultEndEvent> endedTools = events.stream()
                .filter(ToolResultEndEvent.class::isInstance)
                .map(ToolResultEndEvent.class::cast)
                .toList();
        assertTrue(events.stream().noneMatch(e -> e instanceof io.agentscope.core.event.RequireUserConfirmEvent),
                "已授权的 agent_spawn 不应触发权限确认挂起");
        assertTrue(endedTools.stream().noneMatch(e -> "web_fetch".equals(e.getToolCallName())),
                "web_fetch 不得进入真实工具执行链");
        assertTrue(endedTools.stream().anyMatch(e ->
                "agent_spawn".equals(e.getToolCallName()) && e.getState() != ToolResultState.DENIED),
                "声明的业务子智能体应成功完成委派");
        assertEquals(1, subagentInvocations.get(), "仅允许调用声明的业务子智能体，general-purpose 不得执行");
        assertTrue(seenResultsByTurn.size() >= 2, "模型应分别收到拦截结果与合法委派结果");
        List<ToolResultBlock> firstTurnResults = seenResultsByTurn.getFirst();
        assertTrue(firstTurnResults.stream().anyMatch(r ->
                "agent_spawn".equals(r.getName()) && r.getState() == ToolResultState.DENIED));
        assertTrue(firstTurnResults.stream().anyMatch(r ->
                "web_fetch".equals(r.getName()) && r.getState() == ToolResultState.DENIED));
        assertTrue(seenResultsByTurn.getLast().stream().anyMatch(r ->
                "agent_spawn".equals(r.getName())
                        && r.getState() != ToolResultState.DENIED
                        && r.getOutput().stream()
                                .filter(TextBlock.class::isInstance)
                                .map(b -> ((TextBlock) b).getText())
                                .anyMatch(t -> t.contains("TRV-1"))));

        PermissionContextState perm = master.getDelegate()
                .getAgentState("1", "gw-test-sec")
                .getPermissionContext();
        assertEquals(PermissionMode.DONT_ASK, perm.getMode());
        assertTrue(perm.getDenyRules().containsKey("web_fetch"));
        assertTrue(perm.getDenyRules().containsKey("web_search"));
        assertTrue(perm.getAllowRules().containsKey("agent_spawn"));
        assertTrue(perm.getAllowRules().containsKey(AskUserTool.ASK_USER));
        assertTrue(perm.getAllowRules().containsKey(UserPreferenceTools.RECORD_PREFERENCE));
        assertTrue(perm.getAllowRules().containsKey("todo_write"));
        assertFalse(perm.getAllowRules().containsKey("web_fetch"));
    }
}
