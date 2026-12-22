package com.example.AppleBot.tools.middleware.travelHook;

import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.enums.agentEnums.UserAgentStatus;
import com.example.AppleBot.service.UserAccountService;
import com.example.AppleBot.tools.ItineraryPlanTools;
import com.example.AppleBot.tools.TravelBookingTools;
import com.example.AppleBot.tools.TravelOrderTools;
import com.example.AppleBot.tools.TravelPolicyTools;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.state.AgentState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TravelOrderGuardMiddlewareTest {

    private static final long USER_ID = 1L;
    private static final String SESSION_ID = "guard-test-session";
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(5);

    @Mock
    private UserAccountService userAccountService;
    @Mock
    private Agent agent;
    @Mock
    private Function<ActingInput, Flux<AgentEvent>> next;

    private TravelOrderGuardMiddleware middleware;
    private AgentState state;
    private RuntimeContext context;

    @BeforeEach
    void setUp() {
        middleware = new TravelOrderGuardMiddleware();
        ReflectionTestUtils.setField(middleware, "userAccountService", userAccountService);
        state = AgentState.builder().sessionId(SESSION_ID).build();
        context = RuntimeContext.builder()
                .userId(Long.toString(USER_ID))
                .sessionId(SESSION_ID)
                .agentState(state)
                .build();
    }

    @Test
    @DisplayName("创建缺少出发地：不进入执行链，返回补问结果并写入模型上下文")
    void applyWithoutStartCity_isDeniedWithoutCallingNext() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        Map<String, Object> arguments = completeApplyArguments();
        arguments.remove("start_city");
        ToolUseBlock call = toolCall("apply-missing-city", TravelOrderTools.APPLY_TRIP, arguments);

        assertDenied(call, "出发城市");

        verifyNoInteractions(next);
        verify(userAccountService).getById(USER_ID);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("出发地为 null、空字符串或空白时，同样要求补问")
    void applyWithBlankStartCity_isDenied(String startCity) {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        Map<String, Object> arguments = completeApplyArguments();
        arguments.put("start_city", startCity);

        assertDenied(toolCall("apply-blank-city", TravelOrderTools.APPLY_TRIP, arguments), "出发城市");

        verifyNoInteractions(next);
    }

    @Test
    @DisplayName("创建必填项齐全：可选项未传也正常放行，并订阅后续执行流")
    void completeApply_isPassedThrough() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        ToolUseBlock call = toolCall("apply-complete", TravelOrderTools.APPLY_TRIP, completeApplyArguments());
        ActingInput input = new ActingInput(List.of(call));
        AgentEvent downstreamEvent = new ToolResultEndEvent(
                state.getReplyId(), call.getId(), call.getName(), ToolResultState.SUCCESS);
        when(next.apply(input)).thenReturn(Flux.defer(() -> Flux.just(downstreamEvent)));

        List<AgentEvent> events = run(input);

        assertEquals(List.of(downstreamEvent), events);
        verify(next).apply(input);
        assertTrue(state.contextMutable().isEmpty());
    }

    @Test
    @DisplayName("修改仅检查自己的必填项：缺单号时拒绝")
    void updateWithoutOrderNumber_isDenied() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        ToolUseBlock call = toolCall("update-missing-order", TravelOrderTools.UPDATE_TRIP,
                Map.of("end_city", "杭州"));

        assertDenied(call, "差旅单号");

        verifyNoInteractions(next);
    }

    @Test
    @DisplayName("修改只提供单号和一个修改字段即可放行，无需创建工具的必填项")
    void updateWithOrderNumberAndOneChange_isPassedThrough() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        ActingInput input = new ActingInput(List.of(toolCall("update-destination", TravelOrderTools.UPDATE_TRIP,
                Map.of("order_no", "TRV-20261201-ABCD1234", "end_city", "杭州"))));
        when(next.apply(input)).thenReturn(Flux.empty());

        assertTrue(run(input).isEmpty());

        verify(next).apply(input);
        assertTrue(state.contextMutable().isEmpty());
    }

    @Test
    @DisplayName("查询没有用户必填参数：正常账号直接放行")
    void queryWithoutArguments_isPassedThrough() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        ActingInput input = new ActingInput(List.of(toolCall("query", TravelOrderTools.QUERY_MY_TRIP, Map.of())));
        when(next.apply(input)).thenReturn(Flux.empty());

        assertTrue(run(input).isEmpty());

        verify(next).apply(input);
        verify(userAccountService).getById(USER_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {TravelOrderTools.APPLY_TRIP, TravelOrderTools.UPDATE_TRIP, TravelOrderTools.QUERY_MY_TRIP})
    @DisplayName("账号停用时三个工具均拒绝执行，账号拒绝优先于缺参提示")
    void disabledAccount_isDeniedForEveryTravelTool(String toolName) {
        stubAccount(UserAgentStatus.STATUS_DISABLED);

        assertDenied(toolCall("disabled-account", toolName, Map.of()), "账号已停用");

        verifyNoInteractions(next);
    }

    @Test
    @DisplayName("混合调用：缺参创建被拒绝，仅查询进入后续执行，账号只查询一次")
    void mixedCalls_onlyPassValidCallsToNext() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        when(agent.getName()).thenReturn("travelOrderAgent");
        when(next.apply(any(ActingInput.class))).thenReturn(Flux.empty());
        ToolUseBlock apply = toolCall("apply-incomplete", TravelOrderTools.APPLY_TRIP,
                Map.of("end_city", "上海", "start_date", "2026-12-14"));
        ToolUseBlock query = toolCall("query-valid", TravelOrderTools.QUERY_MY_TRIP, Map.of());

        List<AgentEvent> events = run(new ActingInput(List.of(apply, query)));

        assertRejectionResult(events, apply, "出发城市");
        ArgumentCaptor<ActingInput> captor = ArgumentCaptor.forClass(ActingInput.class);
        verify(next).apply(captor.capture());
        assertEquals(List.of(query), captor.getValue().toolCalls());
        verifyNoMoreInteractions(next);
        verify(userAccountService).getById(USER_ID);
        verifyNoMoreInteractions(userAccountService);
    }

    @Test
    @DisplayName("行程规划保存缺少预估费用时在 onActing 被拒绝，必填齐全则放行")
    void itineraryPlanTools_missingRequiredIsDeniedAndCompletePassesThrough() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        ToolUseBlock incompleteSave = toolCall("save-missing-amount", ItineraryPlanTools.SAVE_ITINERARY_PLAN,
                Map.of("order_no", "TRV-20261205-0001", "plan_summary", "高铁G1次 + 酒店"));

        assertDenied(incompleteSave, "预估总费用");
        verifyNoInteractions(next);

        ToolUseBlock completeSave = toolCall("save-complete", ItineraryPlanTools.SAVE_ITINERARY_PLAN,
                Map.of("order_no", "TRV-20261205-0001",
                        "plan_summary", "高铁G1次 + 酒店",
                        "estimated_amount", "1800"));
        ActingInput input = new ActingInput(List.of(completeSave));
        when(next.apply(input)).thenReturn(Flux.empty());

        assertTrue(run(input).isEmpty());
        verify(next).apply(input);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ItineraryPlanTools.PLAN_ITINERARY_OPTIONS,
            ItineraryPlanTools.SAVE_ITINERARY_PLAN,
            ItineraryPlanTools.REVIEW_ITINERARY,
            ItineraryPlanTools.SELECT_ITINERARY_PLAN,
            ItineraryPlanTools.QUERY_ITINERARY_PLANS
    })
    @DisplayName("账号停用时行程规划五个工具均拒绝执行")
    void disabledAccount_isDeniedForEveryItineraryPlanTool(String toolName) {
        stubAccount(UserAgentStatus.STATUS_DISABLED);

        assertDenied(toolCall("disabled-plan-account", toolName, Map.of()), "账号已停用");

        verifyNoInteractions(next);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            TravelBookingTools.LOAD_SELECTED_PLAN,
            TravelBookingTools.BOOK_TRAVEL,
            TravelBookingTools.CANCEL_BOOKING,
            TravelBookingTools.QUERY_MY_BOOKINGS,
            TravelPolicyTools.QUERY_TRAVEL_POLICY
    })
    @DisplayName("账号停用时预订与政策工具均拒绝执行")
    void disabledAccount_isDeniedForBookingAndPolicyTools(String toolName) {
        stubAccount(UserAgentStatus.STATUS_DISABLED);

        assertDenied(toolCall("disabled-ext-account", toolName, Map.of()), "账号已停用");

        verifyNoInteractions(next);
    }

    @Test
    @DisplayName("预订下单缺少金额或政策查询缺少主题时在 onActing 拦截，可选项缺省放行")
    void bookingAndPolicyTools_requiredParamsCheckedAndOptionalAllowed() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        ToolUseBlock incompleteBook = toolCall("book-missing-amount", TravelBookingTools.BOOK_TRAVEL,
                Map.of("order_no", "TRV-1", "booking_type", "FLIGHT", "item_title", "MU5101"));
        assertDenied(incompleteBook, "订单金额");
        state.contextMutable().clear();

        ToolUseBlock incompletePolicy = toolCall("policy-missing-topic", TravelPolicyTools.QUERY_TRAVEL_POLICY,
                Map.of("city", "北京"));
        assertDenied(incompletePolicy, "咨询主题");
        verifyNoInteractions(next);

        ToolUseBlock queryBookingsWithoutOrder = toolCall("query-all-bookings", TravelBookingTools.QUERY_MY_BOOKINGS,
                Map.of());
        ActingInput input = new ActingInput(List.of(queryBookingsWithoutOrder));
        when(next.apply(input)).thenReturn(Flux.empty());

        assertTrue(run(input).isEmpty());
        verify(next).apply(input);
    }

    @Test
    @DisplayName("确定性规划主入口仅传 order_no 即可放行（可选参数不强制），缺 order_no 拦截")
    void planItineraryOptionsTool_allowsOptionalParamsOmittedAndRejectsMissingOrderNo() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        ToolUseBlock missingOrder = toolCall("plan-no-order", ItineraryPlanTools.PLAN_ITINERARY_OPTIONS,
                Map.of("transport_pref", "TRAIN"));
        assertDenied(missingOrder, "关联差旅单号");
        verifyNoInteractions(next);

        ToolUseBlock validPlanCall = toolCall("plan-ok", ItineraryPlanTools.PLAN_ITINERARY_OPTIONS,
                Map.of("order_no", "TRV-20261205-0001"));
        ActingInput input = new ActingInput(List.of(validPlanCall));
        when(next.apply(input)).thenReturn(Flux.empty());

        assertTrue(run(input).isEmpty());
        verify(next).apply(input);
    }

    @Test
    @DisplayName("预订读取已选方案工具仅传 order_no 即可放行（plan_no 可选），缺 order_no 拦截")
    void loadSelectedItineraryPlanTool_allowsOptionalPlanNoAndRejectsMissingOrderNo() {
        stubAccount(UserAgentStatus.STATUS_ENABLED);
        ToolUseBlock missingOrder = toolCall("load-no-order", TravelBookingTools.LOAD_SELECTED_PLAN,
                Map.of("plan_no", "PLN-1"));
        assertDenied(missingOrder, "关联差旅单号");
        verifyNoInteractions(next);

        ToolUseBlock validLoadCall = toolCall("load-ok", TravelBookingTools.LOAD_SELECTED_PLAN,
                Map.of("order_no", "TRV-20261205-0001"));
        ActingInput input = new ActingInput(List.of(validLoadCall));
        when(next.apply(input)).thenReturn(Flux.empty());

        assertTrue(run(input).isEmpty());
        verify(next).apply(input);
    }

    @Test
    @DisplayName("非差旅工具原样放行，不查询员工账号")
    void unrelatedTool_doesNotQueryAccount() {
        ActingInput input = new ActingInput(List.of(toolCall("other", "unrelated_tool", Map.of())));
        when(next.apply(input)).thenReturn(Flux.empty());

        assertTrue(run(input).isEmpty());

        verify(next).apply(input);
        verifyNoInteractions(userAccountService);
    }

    private void assertDenied(ToolUseBlock call, String expectedMessage) {
        when(agent.getName()).thenReturn("travelOrderAgent");
        assertRejectionResult(run(new ActingInput(List.of(call))), call, expectedMessage);
    }

    private void assertRejectionResult(List<AgentEvent> events, ToolUseBlock call, String expectedMessage) {
        assertEquals(3, events.size());
        ToolResultStartEvent start = assertInstanceOf(ToolResultStartEvent.class, events.get(0));
        ToolResultTextDeltaEvent text = assertInstanceOf(ToolResultTextDeltaEvent.class, events.get(1));
        ToolResultEndEvent end = assertInstanceOf(ToolResultEndEvent.class, events.get(2));
        assertEquals(call.getId(), start.getToolCallId());
        assertEquals(call.getId(), text.getToolCallId());
        assertEquals(call.getId(), end.getToolCallId());
        assertEquals(call.getName(), end.getToolCallName());
        assertEquals(ToolResultState.DENIED, end.getState());
        assertTrue(text.getDelta().contains(expectedMessage), text.getDelta());

        assertEquals(1, state.contextMutable().size());
        List<ToolResultBlock> results = state.contextMutable().getFirst().getContentBlocks(ToolResultBlock.class);
        assertEquals(1, results.size());
        ToolResultBlock result = results.getFirst();
        assertEquals(call.getId(), result.getId());
        assertEquals(call.getName(), result.getName());
        assertEquals(ToolResultState.DENIED, result.getState());
        assertEquals(1, result.getOutput().size());
        TextBlock storedText = assertInstanceOf(TextBlock.class, result.getOutput().getFirst());
        assertEquals(text.getDelta(), storedText.getText());
    }

    private List<AgentEvent> run(ActingInput input) {
        List<AgentEvent> events = middleware.onActing(agent, context, input, next)
                .collectList().block(TEST_TIMEOUT);
        assertNotNull(events);
        return events;
    }

    private void stubAccount(UserAgentStatus status) {
        when(userAccountService.getById(USER_ID)).thenReturn(UserAccount.builder()
                .userId(USER_ID).status(status.getValue()).build());
    }

    private ToolUseBlock toolCall(String id, String name, Map<String, Object> arguments) {
        return ToolUseBlock.builder().id(id).name(name).input(arguments).build();
    }

    private Map<String, Object> completeApplyArguments() {
        return new HashMap<>(Map.of(
                "start_city", "北京",
                "end_city", "上海",
                "start_date", "2026-12-14"));
    }
}
