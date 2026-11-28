package com.example.AppleBot.poc;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.ToolSuspendException;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.ChannelRouter;
import io.agentscope.harness.agent.gateway.channel.DmScope;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.Peer;
import io.agentscope.harness.agent.gateway.channel.RouteResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 1 POC 验证：验证 2.0.3 框架真实运行时行为，不消耗真实大模型 Token。
 */
class Phase1PocTest {

    static class SuspendTools {
        @Tool(name = "ask_user", description = "向用户提问")
        public String askUser(@ToolParam(name = "question") String question) {
            throw new ToolSuspendException("等待用户补充：" + question);
        }

        @Tool(name = "book_ticket", description = "出票预订")
        public String bookTicket(@ToolParam(name = "flight") String flight) {
            return "已出票:" + flight;
        }
    }

    @Test
    @DisplayName("POC-1: 验证子智能体 ToolSuspendException / Permission ASK 在 Master 流中的暴露与 preferredAgentId 直连续跑")
    void poc1_subagentSuspendAndPermissionAsk() {
        Model masterModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                Msg last = messages.get(messages.size() - 1);
                if (last.getTextContent() != null && last.getTextContent().contains("Memory Flush")) {
                    return Flux.just(ChatResponse.builder()
                            .id("m-bg")
                            .content(List.of(TextBlock.builder().text("ok").build()))
                            .build());
                }
                boolean alreadySpawned = messages.stream()
                        .anyMatch(m -> m.getContent().stream().anyMatch(ToolResultBlock.class::isInstance));
                if (!alreadySpawned) {
                    return Flux.just(ChatResponse.builder()
                            .id("m-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_spawn_1",
                                    "agent_spawn",
                                    Map.of("agent_id", "booking", "task", "帮我订航班"),
                                    "{\"agent_id\":\"booking\",\"task\":\"帮我订航班\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("m-1")
                        .content(List.of(TextBlock.builder().text("Master收到子智能体返回并结束").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "mock-master";
            }
        };

        Model childModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                Msg last = messages.get(messages.size() - 1);
                if (last.getTextContent() != null && last.getTextContent().contains("Memory Flush")) {
                    return Flux.just(ChatResponse.builder()
                            .id("c-bg")
                            .content(List.of(TextBlock.builder().text("ok").build()))
                            .build());
                }
                boolean hasBookResult = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> "book_ticket".equals(tr.getName())));
                if (hasBookResult) {
                    return Flux.just(ChatResponse.builder()
                            .id("c-2")
                            .content(List.of(TextBlock.builder().text("子智能体已完成出票").build()))
                            .build());
                }
                boolean hasAskResult = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> "ask_user".equals(tr.getName())));
                if (hasAskResult) {
                    return Flux.just(ChatResponse.builder()
                            .id("c-1")
                            .content(List.of(new ToolUseBlock(
                                    "call_book_1",
                                    "book_ticket",
                                    Map.of("flight", "MU5101"),
                                    "{\"flight\":\"MU5101\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("c-0")
                        .content(List.of(new ToolUseBlock(
                                "call_ask_1",
                                "ask_user",
                                Map.of("question", "请问出发日期？"),
                                "{\"question\":\"请问出发日期？\"}",
                                null)))
                        .build());
            }

            @Override
            public String getModelName() {
                return "mock-child";
            }
        };

        Toolkit childToolkit = new Toolkit();
        childToolkit.registerTool(new SuspendTools());
        PermissionContextState perms = PermissionContextState.builder()
                .addAllowRule("ask_user",
                        new PermissionRule("ask_user", null, PermissionBehavior.ALLOW, "poc"))
                .addAskRule("book_ticket",
                        new PermissionRule("book_ticket", null, PermissionBehavior.ASK, "poc"))
                .build();
        InMemoryAgentStateStore sharedStore = new InMemoryAgentStateStore();

        HarnessAgent bookingAgent = HarnessAgent.builder()
                .agentId("booking")
                .name("booking")
                .sysPrompt("你是预订子智能体")
                .model(childModel)
                .toolkit(childToolkit)
                .permissionContext(perms)
                .stateStore(sharedStore)
                .build();

        HarnessAgent master = HarnessAgent.builder()
                .agentId("masterAgent")
                .name("masterAgent")
                .sysPrompt("你是主控")
                .model(masterModel)
                .stateStore(sharedStore)
                .subagentFactory("booking", "预订智能体", sessionId -> ReActAgent.builder()
                        .name("booking")
                        .sysPrompt("你是预订子智能体")
                        .model(childModel)
                        .toolkit(childToolkit)
                        .permissionContext(perms)
                        .stateStore(sharedStore)
                        .build())
                .build();

        GatewayBootstrap bootstrap = GatewayBootstrap.builder()
                .agent("masterAgent", master)
                .agent("booking", bookingAgent)
                .mainAgent("masterAgent")
                .build();

        ChannelConfig cfg = ChannelConfig.builder("feishu")
                .defaultAgentId("masterAgent")
                .dmScope(DmScope.PER_PEER)
                .build();
        ChannelRouter router = new ChannelRouter("masterAgent");

        // 1) 通过 Master 触发子智能体 ask_user (ToolSuspendException)
        InboundMessage msgToMaster = InboundMessage.builder(
                        "feishu", Peer.direct("chat_poc:0"),
                        List.of(Msg.builder().role(MsgRole.USER).textContent("订机票").build()))
                .senderId("1001")
                .build();
        RouteResult masterRoute = router.resolveRoute(cfg, msgToMaster);
        List<AgentEvent> masterEvents = bootstrap.gateway()
                .runStream(masterRoute.context(), msgToMaster.messages(), masterRoute.outboundAddress())
                .collectList()
                .block();

        assertNotNull(masterEvents);
        boolean sawChildExternalEvent = masterEvents.stream()
                .anyMatch(e -> e instanceof RequireExternalExecutionEvent && e.getSource() != null);
        AgentResultEvent masterEndResult = masterEvents.stream()
                .filter(e -> e instanceof AgentResultEvent)
                .map(AgentResultEvent.class::cast)
                .reduce((a, b) -> b)
                .orElseThrow();

        // 结论点 1：Master 事件流确实能实时透传子智能体的 RequireExternalExecutionEvent（带 source），
        // 但 Master 本身不会因 subagent 挂起而返回 TOOL_SUSPENDED，它会把 agent_spawn 当普通字符串继续跑完。
        assertTrue(sawChildExternalEvent);
        assertEquals(GenerateReason.MODEL_STOP, masterEndResult.getResult().getGenerateReason());

        // 2) 验证方案 B：Gateway 注册子智能体 + preferredAgentId 直连子智能体并完成挂起/Permission ASK 续跑
        InboundMessage directToChild = InboundMessage.builder(
                        "feishu", Peer.direct("chat_poc:0"),
                        List.of(Msg.builder().role(MsgRole.USER).textContent("帮我订航班").build()))
                .senderId("1001")
                .preferredAgentId("booking")
                .build();
        RouteResult childRoute = router.resolveRoute(cfg, directToChild);
        List<AgentEvent> firstChildEvents = bootstrap.gateway()
                .runStream(childRoute.context(), directToChild.messages(), childRoute.outboundAddress())
                .collectList()
                .block();
        assertNotNull(firstChildEvents);
        RequireExternalExecutionEvent extEvt = firstChildEvents.stream()
                .filter(RequireExternalExecutionEvent.class::isInstance)
                .map(RequireExternalExecutionEvent.class::cast)
                .findFirst()
                .orElseThrow();
        Msg firstChildResult = firstChildEvents.stream()
                .filter(AgentResultEvent.class::isInstance)
                .map(AgentResultEvent.class::cast)
                .reduce((a, b) -> b)
                .orElseThrow()
                .getResult();
        assertEquals(GenerateReason.TOOL_SUSPENDED, firstChildResult.getGenerateReason());

        // 2a) 回传 ToolResultBlock 续跑 → 接着触发 Permission ASK (book_ticket)
        ToolUseBlock askCall = extEvt.getToolCalls().get(0);
        Msg resumeAsk = Msg.builder()
                .role(MsgRole.TOOL)
                .content(new ToolResultBlock(askCall.getId(), askCall.getName(),
                        List.of(TextBlock.builder().text("2026-12-01").build())))
                .build();
        InboundMessage resumeAskMsg = InboundMessage.builder(
                        "feishu", Peer.direct("chat_poc:0"), List.of(resumeAsk))
                .senderId("1001")
                .preferredAgentId("booking")
                .build();
        RouteResult r2 = router.resolveRoute(cfg, resumeAskMsg);
        List<AgentEvent> secondChildEvents = bootstrap.gateway()
                .runStream(r2.context(), resumeAskMsg.messages(), r2.outboundAddress())
                .collectList()
                .block();
        assertNotNull(secondChildEvents);
        RequireUserConfirmEvent confirmEvt = secondChildEvents.stream()
                .filter(RequireUserConfirmEvent.class::isInstance)
                .map(RequireUserConfirmEvent.class::cast)
                .findFirst()
                .orElseThrow();
        Msg secondChildResult = secondChildEvents.stream()
                .filter(AgentResultEvent.class::isInstance)
                .map(AgentResultEvent.class::cast)
                .reduce((a, b) -> b)
                .orElseThrow()
                .getResult();
        assertEquals(GenerateReason.PERMISSION_ASKING, secondChildResult.getGenerateReason());

        // 2b) 回传 ConfirmResult(true, toolUseBlock) 续跑 → 工具真实执行并完成
        ToolUseBlock bookCall = confirmEvt.getToolCalls().get(0);
        Msg confirmMsg = Msg.builder()
                .role(MsgRole.USER)
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS,
                        List.of(new ConfirmResult(true, bookCall))))
                .build();
        InboundMessage confirmInbound = InboundMessage.builder(
                        "feishu", Peer.direct("chat_poc:0"), List.of(confirmMsg))
                .senderId("1001")
                .preferredAgentId("booking")
                .build();
        RouteResult r3 = router.resolveRoute(cfg, confirmInbound);
        Msg finalChildMsg = bootstrap.gateway()
                .runStream(r3.context(), confirmInbound.messages(), r3.outboundAddress())
                .filter(AgentResultEvent.class::isInstance)
                .map(e -> ((AgentResultEvent) e).getResult())
                .blockLast();
        assertNotNull(finalChildMsg);
        assertEquals(GenerateReason.MODEL_STOP, finalChildMsg.getGenerateReason());
        assertTrue(finalChildMsg.getTextContent().contains("子智能体已完成出票"));
    }

    @Test
    @DisplayName("POC-2: 验证 Gateway.runStream 下默认 LocalSessionTurnGate 对同会话并发呈串行排队（不拒绝）")
    void poc2_sessionTurnGateQueuesSameSessionSerially() throws Exception {
        AtomicInteger concurrentRunning = new AtomicInteger(0);
        AtomicInteger maxConcurrent = new AtomicInteger(0);
        List<String> executionLog = new CopyOnWriteArrayList<>();

        Model slowModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                String prompt = messages.get(messages.size() - 1).getTextContent();
                if (!"T1".equals(prompt) && !"T2".equals(prompt)) {
                    return Flux.just(ChatResponse.builder()
                            .id("bg")
                            .content(List.of(TextBlock.builder().text("ok").build()))
                            .build());
                }
                return Flux.defer(() -> {
                    int now = concurrentRunning.incrementAndGet();
                    maxConcurrent.accumulateAndGet(now, Math::max);
                    executionLog.add("start:" + prompt);
                    return Flux.just(ChatResponse.builder()
                                    .id("slow")
                                    .content(List.of(TextBlock.builder().text("reply:" + prompt).build()))
                                    .build())
                            .delayElements(Duration.ofMillis(150))
                            .doFinally(sig -> {
                                executionLog.add("end:" + prompt);
                                concurrentRunning.decrementAndGet();
                            });
                });
            }

            @Override
            public String getModelName() {
                return "mock-slow";
            }
        };

        HarnessAgent master = HarnessAgent.builder()
                .agentId("masterAgent")
                .name("masterAgent")
                .sysPrompt("test")
                .model(slowModel)
                .stateStore(new InMemoryAgentStateStore())
                .build();

        GatewayBootstrap bootstrap = GatewayBootstrap.builder()
                .agent("masterAgent", master)
                .build();
        ChannelConfig cfg = ChannelConfig.builder("feishu")
                .defaultAgentId("masterAgent")
                .dmScope(DmScope.PER_PEER)
                .build();
        ChannelRouter router = new ChannelRouter("masterAgent");

        InboundMessage m1 = InboundMessage.builder(
                        "feishu", Peer.direct("chat_turn:0"),
                        List.of(Msg.builder().role(MsgRole.USER).textContent("T1").build()))
                .senderId("1001")
                .build();
        InboundMessage m2 = InboundMessage.builder(
                        "feishu", Peer.direct("chat_turn:0"),
                        List.of(Msg.builder().role(MsgRole.USER).textContent("T2").build()))
                .senderId("1001")
                .build();

        RouteResult r1 = router.resolveRoute(cfg, m1);
        RouteResult r2 = router.resolveRoute(cfg, m2);

        CountDownLatch t1Started = new CountDownLatch(1);
        CountDownLatch latch = new CountDownLatch(2);
        List<Throwable> errors = new ArrayList<>();
        Thread.ofVirtual().start(() -> {
            try {
                bootstrap.gateway().runStream(r1.context(), m1.messages(), r1.outboundAddress())
                        .doOnSubscribe(s -> t1Started.countDown())
                        .blockLast();
            } catch (Throwable t) {
                errors.add(t);
            } finally {
                latch.countDown();
            }
        });
        assertTrue(t1Started.await(2, TimeUnit.SECONDS));
        Thread.sleep(30); // 确保 T1 已获取 Gate 再发起 T2
        Thread.ofVirtual().start(() -> {
            try {
                bootstrap.gateway().runStream(r2.context(), m2.messages(), r2.outboundAddress()).blockLast();
            } catch (Throwable t) {
                errors.add(t);
            } finally {
                latch.countDown();
            }
        });

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertTrue(errors.isEmpty(), "不应抛出 TurnBusyException 等错误");
        assertEquals(1, maxConcurrent.get(), "同会话并发最大同时执行数必须为 1");
        assertEquals(List.of("start:T1", "end:T1", "start:T2", "end:T2"), executionLog);
        assertFalse(executionLog.isEmpty());
    }
}
