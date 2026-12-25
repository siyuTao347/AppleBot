package com.example.AppleBot.config;

import com.example.AppleBot.evaluation.TraceMiddleware;
import com.example.AppleBot.conversation.ContextBudgetMiddleware;
import com.example.AppleBot.conversation.SessionSummaryService;
import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.memory.UserPreferenceMiddleware;
import com.example.AppleBot.service.impl.TravelOrderServiceImpl;
import com.example.AppleBot.tools.*;
import com.example.AppleBot.tools.middleware.travelHook.*;
import com.example.AppleBot.tools.spi.BookingProviderGateway;
import com.example.AppleBot.tools.spi.SubagentToolkitPlugin;
import com.example.AppleBot.tools.spi.TravelPolicyProvider;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.tools.ToolsConfig;
import io.agentscope.spring.boot.dashscope.DashScopeProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.List;

import static com.example.AppleBot.config.AgentGatewayConfig.SUBAGENT_SECURITY_GUARD;


@Configuration
public class SubAgentConfig {
    @Autowired(required = false)
    private TraceMiddleware traceMiddleware;

    @Autowired
    private ConfigurableEnvironment environment;

    @Autowired(required = false)
    private ConversationProperties conversationProperties;

    @Autowired(required = false)
    private DashScopeProperties dashScopeProperties;

    private final Model model;
    private final AgentStateStore agentStateStore;
    private final TravelOrderGuardMiddleware travelOrderGuardMiddleware;
    private final TrainQueryGuardMiddleware trainQueryGuardMiddleware;
    private final FlightQueryGuardMiddleware flightQueryGuardMiddleware;
    private final StaysQueryGuardMiddleware staysQueryGuardMiddleware;
    private final List<SubagentToolkitPlugin> toolkitPlugins;
    private final AskUserTool askUserTool;
    private final PromptInjectionGuardMiddleware promptInjectionGuardMiddleware;
    private final UserPreferenceMiddleware userPreferenceMiddleware;
    private final SessionWorkStateMiddleware sessionWorkStateMiddleware;
    private final EpisodicMemoryTools episodicMemoryTools;

    public SubAgentConfig(
            Model model,
            AgentStateStore agentStateStore,
            TravelOrderGuardMiddleware travelOrderGuardMiddleware,
            List<SubagentToolkitPlugin> toolkitPlugins,
            PromptInjectionGuardMiddleware promptInjectionGuardMiddleware) {
        this(model, agentStateStore, travelOrderGuardMiddleware, null, null, null, toolkitPlugins, null, promptInjectionGuardMiddleware, null, null);
    }

    public SubAgentConfig(
            Model model,
            AgentStateStore agentStateStore,
            TravelOrderGuardMiddleware travelOrderGuardMiddleware,
            TrainQueryGuardMiddleware trainQueryGuardMiddleware,
            FlightQueryGuardMiddleware flightQueryGuardMiddleware,
            StaysQueryGuardMiddleware staysQueryGuardMiddleware,
            List<SubagentToolkitPlugin> toolkitPlugins, PromptInjectionGuardMiddleware promptInjectionGuardMiddleware) {
        this(model, agentStateStore, travelOrderGuardMiddleware,
                trainQueryGuardMiddleware, flightQueryGuardMiddleware, staysQueryGuardMiddleware,
                toolkitPlugins, null, promptInjectionGuardMiddleware, null, null);
    }

    public SubAgentConfig(
            Model model,
            AgentStateStore agentStateStore,
            TravelOrderGuardMiddleware travelOrderGuardMiddleware,
            TrainQueryGuardMiddleware trainQueryGuardMiddleware,
            FlightQueryGuardMiddleware flightQueryGuardMiddleware,
            StaysQueryGuardMiddleware staysQueryGuardMiddleware,
            List<SubagentToolkitPlugin> toolkitPlugins,
            AskUserTool askUserTool,
            PromptInjectionGuardMiddleware promptInjectionGuardMiddleware) {
        this(model, agentStateStore, travelOrderGuardMiddleware,
                trainQueryGuardMiddleware, flightQueryGuardMiddleware, staysQueryGuardMiddleware,
                toolkitPlugins, askUserTool, promptInjectionGuardMiddleware, null, null);
    }

    public SubAgentConfig(
            Model model,
            AgentStateStore agentStateStore,
            TravelOrderGuardMiddleware travelOrderGuardMiddleware,
            TrainQueryGuardMiddleware trainQueryGuardMiddleware,
            FlightQueryGuardMiddleware flightQueryGuardMiddleware,
            StaysQueryGuardMiddleware staysQueryGuardMiddleware,
            List<SubagentToolkitPlugin> toolkitPlugins,
            AskUserTool askUserTool,
            PromptInjectionGuardMiddleware promptInjectionGuardMiddleware,
            UserPreferenceMiddleware userPreferenceMiddleware) {
        this(model, agentStateStore, travelOrderGuardMiddleware,
                trainQueryGuardMiddleware, flightQueryGuardMiddleware, staysQueryGuardMiddleware,
                toolkitPlugins, askUserTool, promptInjectionGuardMiddleware, userPreferenceMiddleware, null);
    }

    public SubAgentConfig(
            Model model,
            AgentStateStore agentStateStore,
            TravelOrderGuardMiddleware travelOrderGuardMiddleware,
            TrainQueryGuardMiddleware trainQueryGuardMiddleware,
            FlightQueryGuardMiddleware flightQueryGuardMiddleware,
            StaysQueryGuardMiddleware staysQueryGuardMiddleware,
            List<SubagentToolkitPlugin> toolkitPlugins,
            AskUserTool askUserTool,
            PromptInjectionGuardMiddleware promptInjectionGuardMiddleware,
            UserPreferenceMiddleware userPreferenceMiddleware,
            SessionWorkStateMiddleware sessionWorkStateMiddleware) {
        this(model, agentStateStore, travelOrderGuardMiddleware,
                trainQueryGuardMiddleware, flightQueryGuardMiddleware, staysQueryGuardMiddleware,
                toolkitPlugins, askUserTool, promptInjectionGuardMiddleware,
                userPreferenceMiddleware, sessionWorkStateMiddleware, null);
    }

    @Autowired
    public SubAgentConfig(
            Model model,
            AgentStateStore agentStateStore,
            TravelOrderGuardMiddleware travelOrderGuardMiddleware,
            @Autowired(required = false) TrainQueryGuardMiddleware trainQueryGuardMiddleware,
            @Autowired(required = false) FlightQueryGuardMiddleware flightQueryGuardMiddleware,
            @Autowired(required = false) StaysQueryGuardMiddleware staysQueryGuardMiddleware,
            @Autowired(required = false) List<SubagentToolkitPlugin> toolkitPlugins,
            @Autowired(required = false) AskUserTool askUserTool,
            @Autowired(required = false) PromptInjectionGuardMiddleware promptInjectionGuardMiddleware,
            @Autowired(required = false) UserPreferenceMiddleware userPreferenceMiddleware,
            @Autowired(required = false) SessionWorkStateMiddleware sessionWorkStateMiddleware,
            @Autowired(required = false) EpisodicMemoryTools episodicMemoryTools) {
        this.model = model;
        this.agentStateStore = agentStateStore;
        this.travelOrderGuardMiddleware = travelOrderGuardMiddleware;
        this.trainQueryGuardMiddleware = trainQueryGuardMiddleware;
        this.flightQueryGuardMiddleware = flightQueryGuardMiddleware;
        this.staysQueryGuardMiddleware = staysQueryGuardMiddleware;
        this.toolkitPlugins = toolkitPlugins == null ? List.of() : List.copyOf(toolkitPlugins);
        this.askUserTool = askUserTool;
        this.promptInjectionGuardMiddleware = promptInjectionGuardMiddleware;
        this.userPreferenceMiddleware = userPreferenceMiddleware;
        this.sessionWorkStateMiddleware = sessionWorkStateMiddleware;
        this.episodicMemoryTools = episodicMemoryTools;
    }

    @Bean
    @ConditionalOnMissingBean(BookingProviderGateway.class)
    public BookingProviderGateway defaultBookingProviderGateway() {
        return new BookingProviderGateway() {
            @Override
            public BookingDispatchResult book(BookingCommand command) {
                return new BookingDispatchResult(
                        TravelOrderServiceImpl.generateBizNo("EXT-"),
                        "占位预订网关已记录（未接入外部供应商）");
            }

            @Override
            public BookingDispatchResult cancel(com.example.AppleBot.entity.pojo.TravelBookingOrder booking) {
                return new BookingDispatchResult(
                        booking.getProviderOrderNo(),
                        "占位预订网关已标记取消");
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean(TravelPolicyProvider.class)
    public TravelPolicyProvider defaultTravelPolicyProvider() {
        return (userId, topic, city) -> TravelPolicyTools.defaultBaselinePolicy(topic, city);
    }

    @Bean
    public SubagentSpec travelOrderSubAgent(TravelOrderTools travelOrderTools) {
        return new SubagentSpec(
                BotAgentEnum.ITINERARY_MANAGE,
                "负责企业差旅单申请（创建草稿并触发确认卡片）、个人差旅单查询与草稿态信息修改",
                sessionId -> baseSubagentBuilder(
                        BotAgentEnum.ITINERARY_MANAGE,
                        travelOrderTools
                ).middleware(travelOrderGuardMiddleware).build());
    }

    @Bean
    public SubagentSpec itineraryPlanSubAgent(ItineraryPlanTools itineraryPlanTools) {
        return new SubagentSpec(
                BotAgentEnum.PLAN_TRAVEL,
                "负责基于已有差旅单制定行程规划方案、方案比价、并行审核及最终方案选定",
                sessionId -> {
                    HarnessAgent.Builder builder = baseSubagentBuilder(
                            BotAgentEnum.PLAN_TRAVEL,
                            itineraryPlanTools, episodicMemoryTools
                    ).middleware(travelOrderGuardMiddleware);
                    if (userPreferenceMiddleware != null) {
                        builder.middleware(userPreferenceMiddleware);
                    }
                    return builder.build();
                });
    }

    @Bean
    public SubagentSpec bookingSubAgent(TravelBookingTools travelBookingTools) {
        return new SubagentSpec(
                BotAgentEnum.BOOKING_TRAVEL,
                "负责实时火车票、机票航班与酒店住宿查询，以及已确认方案或明确授权后的机票/火车票/酒店预订、预订记录查询与订单取消",
                sessionId -> {
                    HarnessAgent.Builder builder = baseSubagentBuilder(
                            BotAgentEnum.BOOKING_TRAVEL,
                            travelBookingTools, episodicMemoryTools
                    ).middleware(travelOrderGuardMiddleware)
                     // 12306 等未标 readOnlyHint 的 MCP 工具默认触发 HITL ASKING 暂停，飞书端无确认恢复闭环
                     .permissionContext(PermissionContextState.builder()
                             .mode(PermissionMode.BYPASS)
                             .addAskRule(TravelBookingTools.BOOK_TRAVEL,
                                     new PermissionRule(TravelBookingTools.BOOK_TRAVEL,
                                             null,PermissionBehavior.ASK,
                                             "booking-policy"))
                             .addAskRule(TravelBookingTools.CANCEL_BOOKING,new PermissionRule(TravelBookingTools.CANCEL_BOOKING,null,
                                     PermissionBehavior.ASK,"booking-policy"))
                             .addDenyRule("web_fetch", new PermissionRule("web_fetch", null,
                                     PermissionBehavior.DENY, "booking-policy"))
                             .addDenyRule("web_search", new PermissionRule("web_search", null,
                                     PermissionBehavior.DENY, "booking-policy"))
                             .build());
                    // 挂载 12306、机票与酒店 MCP 分布式校验中间件（参数/差标校验、并发拦截、Redis 防抖限流与熔断）
                    if (trainQueryGuardMiddleware != null) {
                        builder.middleware(trainQueryGuardMiddleware);
                    }
                    if (flightQueryGuardMiddleware != null) {
                        builder.middleware(flightQueryGuardMiddleware);
                    }
                    if (staysQueryGuardMiddleware != null) {
                        builder.middleware(staysQueryGuardMiddleware);
                    }
                    if (userPreferenceMiddleware != null) {
                        builder.middleware(userPreferenceMiddleware);
                    }
                    return builder.build();
                });
    }

    @Bean
    public SubagentSpec infoSubAgent(TravelPolicyTools travelPolicyTools) {
        return new SubagentSpec(
                BotAgentEnum.CONSULT_TRAVEL,
                "负责企业差旅政策、住宿交通标准、补贴与报销规范咨询，以及已挂载的外部信息查询与知识库检索",
                sessionId -> {
                    ReActAgent.Builder builder = ReActAgent.builder()
                            .name(BotAgentEnum.CONSULT_TRAVEL.getAgentId())
                            .sysPrompt(SUBAGENT_SECURITY_GUARD)
                            .middleware(new RolePromptMiddleware(environment, BotAgentEnum.CONSULT_TRAVEL))
                            .model(model)
                            .toolkit(buildToolkit(BotAgentEnum.CONSULT_TRAVEL, travelPolicyTools))
                            .stateStore(agentStateStore)
                            .conflictPolicy(ConflictPolicy.FAIL)
                            .middleware(contextBudgetMiddleware())
                            .middleware(travelOrderGuardMiddleware)
                            .maxRetries(2);
                    if (traceMiddleware != null) builder.middleware(traceMiddleware);
                    if (sessionWorkStateMiddleware != null) {
                        builder.middleware(sessionWorkStateMiddleware);
                    }
                    if (promptInjectionGuardMiddleware != null) {
                        builder.middleware(promptInjectionGuardMiddleware);
                    }
                    return builder.build();
                });
    }

    private HarnessAgent.Builder baseSubagentBuilder(BotAgentEnum agentEnum,
                                                     Object... tools) {
        Toolkit toolkit = buildToolkit(agentEnum, tools);
        if (askUserTool != null) {
            toolkit.registerTool(askUserTool);
        }
        ToolsConfig subagentToolsConfig = new ToolsConfig();
        subagentToolsConfig.setDeny(List.of("web_fetch", "web_search"));
        HarnessAgent.Builder builder = HarnessAgent.builder()
                .agentId(agentEnum.getAgentId())
                .name(agentEnum.getAgentId())
                .sysPrompt(SUBAGENT_SECURITY_GUARD)
                .middleware(new RolePromptMiddleware(environment, agentEnum))
                .model(model)
                .toolkit(toolkit)
                .stateStore(agentStateStore)
                .maxRetries(2)
                .disableShellTool()
                .disableFilesystemTools()
                .disableSubagents()
                .disableMemoryTools()
                .disableMemoryHooks()
                .enablePendingToolRecovery(true)
                .disableWorkspaceContext()
                .disableDynamicSubagents()
                .disableDynamicSkills()
                .disableDefaultWorkspaceSkills()
                .skillsEnabled(false)
                .disableAtPathExpansion()
                .toolsConfig(subagentToolsConfig)
                .disableTranscript()
                // 默认压缩会将临时注入内容写回 AgentState，改在注入前使用同一框架的压缩器（优先轻量无思考模型）。
                .middleware(contextBudgetMiddleware())
                .disableCompaction()
                .disableToolResultEviction();
        if (traceMiddleware != null) builder.middleware(traceMiddleware);
        if (sessionWorkStateMiddleware != null) {
            builder.middleware(sessionWorkStateMiddleware);
        }
        if (promptInjectionGuardMiddleware != null) {
            builder.middleware(promptInjectionGuardMiddleware);
        }
        return builder;
    }

    private ContextBudgetMiddleware contextBudgetMiddleware() {
        Model compactionModel = SessionSummaryService.resolveSummaryModel(
                model, conversationProperties, dashScopeProperties);
        return new ContextBudgetMiddleware(model, compactionModel, conversationProperties);
    }

    private Toolkit buildToolkit(BotAgentEnum agentEnum, Object... tools) {
        Toolkit toolkit = new Toolkit();
        for (Object tool : tools) {
            if (tool != null) {
                toolkit.registerTool(tool);
            }
        }
        for (SubagentToolkitPlugin plugin : toolkitPlugins) {
            if (plugin != null && plugin.targetAgent() == agentEnum) {
                plugin.configure(toolkit);
            }
        }
        return toolkit;
    }
}
