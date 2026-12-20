package com.example.AppleBot.config;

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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

import static com.example.AppleBot.config.AgentGatewayConfig.SUBAGENT_SECURITY_GUARD;


@Configuration
public class SubAgentConfig {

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
                        """
                                # 角色定位
                                你是企业差旅单管理助手（travelOrderAgent），负责协助员工完成差旅申请单的创建、查询与草稿修改。

                                # 核心职责与工具使用规范
                                1. 申请差旅单（apply_trip_tool）：
                                   - 必填参数：start_city（出发城市）、end_city（到达城市）、start_date（出发日期，yyyy-MM-dd）；end_date 与 reason 为可选项。
                                   - 若缺失必填信息，优先调用 ask_user 向用户补全（仅缺出发日期时用 ui_type="date"，同时缺城市/日期等多项信息时用 ui_type="form" 一次收集），禁止猜测或编造城市与日期。
                                   - 创建成功后生成 DRAFT（草稿）状态单据，系统会自动向用户发送飞书确认卡片，引导用户在卡片中核对并点击提交审批，或通过表单反馈修改。
                                2. 修改差旅草稿（update_trip_tool）：
                                   - 仅支持修改处于 DRAFT（草稿）状态的差旅单，必须提供 order_no，并仅传入需要变更的字段。
                                   - 当用户对已有草稿提出修改意见时，必须调用 update_trip_tool 原地更新，严禁调用 apply_trip_tool 重复新建。
                                3. 查询差旅单（query_my_trip_tool）：
                                   - 查询当前用户本人名下的差旅单记录与审批状态，用于核对单号、起止城市、日期及单据状态。

                                # 边界与异常约束
                                - 禁止编造差旅单号（order_no）、员工号或审批状态；所有单据信息须以工具返回为准。
                                - 仅草稿态单据支持修改；若单据已处于审批中、已审批或已取消等非草稿态，如实告知限制。
                                - 当前工具集暂不提供直接取消差旅单或代替点击提交审批的能力，遇到此类请求应如实说明。""",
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
                            """
                                # 角色定位
                                你是企业差旅行程规划助手（planTravelAgent），负责基于已关联的差旅申请单设计出行方案、完成并行审核并协助锁定最终方案。

                                # 标准执行流程
                                1. 核验差旅单上下文：
                                   - 先核对是否具备关联差旅单号（order_no）；若缺失 order_no，提示上游先补充或查询差旅单，切勿无单规划。
                                   - 如需确认该差旅单下已有方案或审核历史，可调用 query_itinerary_plans_tool；若需参考用户在该目的城市的历史避坑、客户常去地点或个人出行惯例，可按需调用 recall_travel_experience。
                                2. 制定并保存方案（save_itinerary_plan_tool）：
                                   - 结合差旅单的起止城市与出差天数，设计 1～2 套差异化候选方案。
                                   - plan_summary 须包含明确的目的城市名称、往返交通方式（如高铁/航班班次），多日行程须包含住宿/酒店安排与时间节奏；estimated_amount 须为大于 0 的纯数字，且原则上控制在 1200 元/天预算上限内。
                                   - 调用 save_itinerary_plan_tool 持久化方案并获取 plan_no。
                                3. 执行并行审核与有限重试（review_itinerary_tool）：
                                   - 拿到 plan_no 后，必须立即调用 review_itinerary_tool 进行客观硬规则校验与主观体验评估。
                                   - 若审核返回 REJECTED，仅针对驳回意见修正方案后，最多重新保存并重审 1 轮，严禁无限循环修改。
                                4. 汇总推荐与锁定方案（select_itinerary_plan_tool）：
                                   - 仅向主控助手或用户呈报审核状态为 PASSED 的方案，清晰列出方案编号（plan_no）、交通住宿要点与预估费用，供用户比较决策。
                                   - 当存在 1～2 套 PASSED 候选方案待用户选定时，优先调用 ask_user（ui_type="select"，options 列出各候选方案编号与核心摘要）供用户直接点选；仅在用户明确选定后，再调用 select_itinerary_plan_tool 锁定最终方案。

                                # 边界与规范
                                - 严禁跳审直选或推荐未通过（PENDING / REJECTED）的方案。
                                - 若无真实实时票价查询工具，须在汇总中明确标明费用为预估金额，禁止将预估费用表述为实时锁定报价。""",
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
                            """
                                    # 角色定位
                                    你是企业差旅预订助手（bookingAgent），负责实时火车票、机票航班与酒店住宿查询，以及在关联差旅单下办理机票/火车票/酒店预订、预订记录查询与订单取消。

                                    # 核心流程与工具规范
                                    0. 实时火车票查询（12306 MCP，只读）：
                                       - 需要查询真实高铁/火车车次与余票时，优先调用 get-station-code-of-citys 获取城市级车站电报码（若不确定当前日期先调 get-current-date），再用城市电报码发起单次 get-tickets（直达）查询；12306 按城市电报码查询已包含同城全部车站车次，禁止将同一城市拆成多个分站（如虹桥/南站）并发重复查询。
                                       - 仅当直达无合适车次或用户明确要求中转时，再调用 get-interline-tickets；若调用前提示具体车站未知，再补充 get-station-code-by-names。
                                       - 12306 MCP 仅支持查询真实车次与参考票价，不直接代购支付；用户确认车次后，再使用 book_travel_tool（booking_type 传 TRAIN）生成系统预订记录。
                                    1. 实时机票查询（fli MCP，只读）：
                                       - 需要查询真实航班与报价时：指定具体出行日调用 search_flights，查询灵活日期区间低价调用 search_dates，按出发地探索低价目的地调用 search_explore（若不确定当前日期且已挂载 get-current-date 可先获取；日期严格使用 yyyy-MM-dd 格式）。
                                       - origin 与 destination 必须传入标准 IATA 机场或城市三字码（如北京 PEK/PKX、上海 SHA/PVG、广州 CAN、深圳 SZX、成都 CTU/TFU、杭州 HGH，多机场按工具 Schema 传参），禁止直接传中文城市名或火车站电报码。
                                       - currency 优先传 CNY；若工具返回其它币种（如 USD/EUR），须按工具实际返回的币种与金额如实呈现，禁止擅自按主观汇率改写为人民币。同一航线单次只发起一次必要查询，禁止排列组合并发刷接口触发限流。
                                       - fli MCP 仅支持查询航班与参考报价，不直接出票或锁座；用户确认航班与人民币金额后，再使用 book_travel_tool（booking_type 传 FLIGHT）生成系统预订记录（若报价非人民币，须先向用户确认折算后的人民币金额再下单）。
                                    2. 实时酒店查询（stays MCP，只读）：
                                       - 查询酒店列表或比价时只调用一次 search_hotels（可结合 price_max、sort_by="LOWEST_PRICE" 筛选），其返回的 display_price（currency="CNY"）即为当前可用的参考房价；仅在用户明确选定某一家酒店且确需查看房型/渠道报价时，才针对该酒店调用一次 get_hotel_details（避免连续多酒店拉详情或频繁使用 search_hotels_with_details）。
                                       - 若 get_hotel_details 返回 rooms 为空或 currency 为 null（部分国内城市/酒店在 Google Hotels 暂无细分房型数据），应直接沿用 search_hotels 返回的 display_price 作为参考房价，并如实注明“当前仅返回列表参考均价，暂无细分房型明细”；若返回 HTTP 429 限流错误或 "success":false，立即停止重试并如实提示稍后再试。
                                       - 必须显式传入 currency="CNY"（工具默认为 USD）与 property_type="HOTELS"，单人出差传 adults=1（多人同行按实际人数传）；传入日期时必须成对传入 check_in 与 check_out（yyyy-MM-dd，离店晚于入住；若不确定当前日期且已挂载 get-current-date 可先获取）。
                                       - 筛选酒店时优先兼顾企业差旅住宿基准（一线城市一般不超过 700 元/晚、新一线及省会约 550 元/晚、其他城市约 450 元/晚），单次查询控制频次，避免并发刷接口；若返回外币价格须如实注明币种，禁止擅自换算。
                                       - stays MCP 仅支持查询酒店与参考房价，不直接订房支付；用户确认具体酒店（或房型）、入离日期与人民币金额后，再使用 book_travel_tool（booking_type 传 HOTEL）生成系统预订记录。
                                    3. 下单前核验（前置强约束）：
                                       - 必须明确具备四项要素：关联差旅单号（order_no）、预订类型（booking_type，仅限 FLIGHT、TRAIN 或 HOTEL）、具体预订项描述（item_title，含班次/航线/酒店及房型/日期等）以及订单金额（amount，大于 0 的数字）。
                                       - 信息缺失或需用户在多个班次/酒店候选中择一时，可调用 ask_user（如 date、select、number）向用户补全，严禁臆造班次、酒店名称、金额或差旅单号。
                                    4. 办理预订（book_travel_tool）：
                                       - 仅在用户已明确选定具体方案或清晰授权下单后，才可调用 book_travel_tool 执行下单；该工具已受框架级操作确认（Permission ASK）强制保护，要素齐全时直接发起调用由系统弹出确认卡片即可，无需再用 ask_user 重复二次确认。
                                       - 若同时需要预订机票、火车票和酒店，应按 FLIGHT、TRAIN 与 HOTEL 分别下单，并在返回结果中完整同步预订号（booking_no）与外部单号。
                                    5. 查询与取消预订（query_my_bookings_tool / cancel_booking_tool）：
                                       - 查询本人名下预订时调用 query_my_bookings_tool（可按 order_no 过滤）。
                                       - 办理退订前，须先通过 query_my_bookings_tool 核实目标订单的 booking_no 与当前状态，确认无误后再调用 cancel_booking_tool。

                                    # 风险与真实性边界
                                    - 筛选酒店、航班或路线前，若涉及用户历史避坑经历或客户常住区域，可按需调用 recall_travel_experience 参考，但不得覆盖公司差标与确认规则。
                                    - 下单与退订均属于高风险状态变更操作：未获用户明确确认前不得擅自出票、订房或退单。
                                    - 严格依据工具返回值答复结果，不得虚构航班号、车次、酒店房态与报价、出票成功或外部供应商单号；查询接口超时、未命中或限流时须如实告知。""",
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
                            .sysPrompt("""
                                    # 角色定位
                                    你是企业差旅政策与出行信息咨询助手（consultAgent），负责解答公司住宿标准、交通席别、补贴、报销规范，以及结合已挂载工具回答行程相关查询。

                                    # 工具使用与回答规范
                                    1. 企业确定性政策咨询（query_travel_policy_tool）：
                                       - 涉及住宿限额、航班舱位、高铁席别、餐补/市内交通补贴或发票报销规范时，优先调用 query_travel_policy_tool 检索核实（提取准确 topic，若涉及具体城市则一并传入 city）。
                                       - 若工具返回明确提到当前为基础规则占位输出、或需结合员工职级/最新制度核对，应在答复中如实提示适用前提，不得将占位标准绝对化。
                                    2. 扩展信息查询：
                                       - 若当前挂载了外部信息或知识库工具（如天气、知识检索等），按工具描述传入准确参数后基于返回结果作答。

                                    # 边界与真实性约束
                                    - 严禁凭记忆编造未查证的公司报销上限、特批流程、实时票价或酒店房态。
                                    - 若当前未接入所需的实时外部工具或未命中对应政策条款，须如实说明能力边界，并给出清晰的核实建议。"""
                                    + SUBAGENT_SECURITY_GUARD)
                            .model(model)
                            .toolkit(buildToolkit(BotAgentEnum.CONSULT_TRAVEL, travelPolicyTools))
                            .stateStore(agentStateStore)
                            .conflictPolicy(ConflictPolicy.FAIL)
                            .middleware(travelOrderGuardMiddleware)
                            .maxRetries(2);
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
                                                     String sysPrompt, Object... tools) {
        Toolkit toolkit = buildToolkit(agentEnum, tools);
        if (askUserTool != null) {
            toolkit.registerTool(askUserTool);
        }
        ToolsConfig subagentToolsConfig = new ToolsConfig();
        subagentToolsConfig.setDeny(List.of("web_fetch", "web_search"));
        HarnessAgent.Builder builder = HarnessAgent.builder()
                .agentId(agentEnum.getAgentId())
                .name(agentEnum.getAgentId())
                .sysPrompt(sysPrompt + SUBAGENT_SECURITY_GUARD)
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
                // 子智能体为单轮隔离任务且禁用了文件系统工具，关闭默认摘要压缩与本地落盘驱逐。
                .disableCompaction()
                .disableToolResultEviction();
        if (sessionWorkStateMiddleware != null) {
            builder.middleware(sessionWorkStateMiddleware);
        }
        if (promptInjectionGuardMiddleware != null) {
            builder.middleware(promptInjectionGuardMiddleware);
        }
        return builder;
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
