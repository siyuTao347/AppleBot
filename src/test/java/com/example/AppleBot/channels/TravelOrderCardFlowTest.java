package com.example.AppleBot.channels;

import com.example.AppleBot.config.AppleBotProperties;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.record.ActiveTurn;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.FeishuCardAction;
import com.example.AppleBot.enums.FeishuReplyText;
import com.example.AppleBot.enums.FeishuToastType;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.service.UserAccountService;
import com.lark.oapi.event.cardcallback.model.CallBackAction;
import com.lark.oapi.event.cardcallback.model.CallBackContext;
import com.lark.oapi.event.cardcallback.model.CallBackOperator;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerData;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerResponse;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;

@ExtendWith(MockitoExtension.class)
class TravelOrderCardFlowTest {

    private static final String ORDER_NO = "TRV-20261128-ABCD1234";
    private static final String OPEN_ID = "ou_test_001";

    @Mock
    private UserAccountService userAccountService;

    @Mock
    private TravelOrderService travelOrderService;

    private FeiShuChannel channel;

    @BeforeEach
    void setUp() {
        channel = new FeiShuChannel(new AppleBotProperties());
        ReflectionTestUtils.setField(channel, "userAccountService", userAccountService);
        ReflectionTestUtils.setField(channel, "travelOrderService", travelOrderService);
    }

    @Test
    @DisplayName("确认卡片结构包含 2.0 schema、独立确认按钮及反馈表单")
    @SuppressWarnings("unchecked")
    void buildConfirmCard_containsConfirmButtonAndFeedbackForm() {
        TravelOrderRespVO draft = sampleOrder(TravelOrderStatus.DRAFT.getCode());
        Map<String, Object> card = TravelOrderCardBuilder.buildConfirmCard(draft);

        assertEquals("2.0", card.get("schema"));
        Map<String, Object> body = (Map<String, Object>) card.get("body");
        List<Map<String, Object>> elements = (List<Map<String, Object>>) body.get("elements");

        assertTrue(elements.stream().anyMatch(e -> "button".equals(e.get("tag"))));
        assertTrue(elements.stream().anyMatch(e -> "form".equals(e.get("tag"))
                && FeishuCardAction.FEEDBACK_FORM_NAME.equals(e.get("name"))));
    }

    @Test
    @DisplayName("用户点击确认按钮后，草稿单转为 PENDING_APPROVAL 并原地刷新为只读卡片")
    void onCardAction_confirmTravelOrder_submitsAndRefreshesCard() {
        UserAccount account = UserAccount.builder().userId(1L).empNo("E0001").build();
        TravelOrderRespVO pending = sampleOrder(TravelOrderStatus.PENDING_APPROVAL.getCode());
        when(userAccountService.resolveOrBindFeishuUser(eq(OPEN_ID), any())).thenReturn(Optional.of(account));
        when(travelOrderService.submitForApproval("1", ORDER_NO)).thenReturn(pending);

        P2CardActionTrigger trigger = buildTrigger(
                FeishuCardAction.CONFIRM_TRAVEL_ORDER.getCode(), ORDER_NO, null, null, null);
        P2CardActionTriggerResponse resp = channel.onCardAction(trigger);

        verify(travelOrderService).submitForApproval("1", ORDER_NO);
        assertEquals(FeishuToastType.SUCCESS.getValue(), resp.getToast().getType());
        assertEquals(FeishuReplyText.TRAVEL_ORDER_CONFIRMED.getText(), resp.getToast().getContent());
        assertNotNull(resp.getCard());
        assertEquals(TravelOrderCardBuilder.CALLBACK_CARD_TYPE_RAW, resp.getCard().getType());
    }

    @Test
    @DisplayName("用户提交空白反馈时拒绝并保留卡片；有效反馈后立即更新卡片并提示处理中")
    void onCardAction_feedbackTravelOrder_validatesAndResponds() {
        P2CardActionTrigger emptyTrigger = buildTrigger(
                FeishuCardAction.FEEDBACK_TRAVEL_ORDER.getCode(), ORDER_NO,
                Map.of(FeishuCardAction.FEEDBACK_INPUT_NAME, "   "), null, null);
        P2CardActionTriggerResponse emptyResp = channel.onCardAction(emptyTrigger);
        assertEquals(FeishuToastType.WARNING.getValue(), emptyResp.getToast().getType());
        assertEquals(FeishuReplyText.TRAVEL_ORDER_FEEDBACK_EMPTY.getText(), emptyResp.getToast().getContent());
        assertNull(emptyResp.getCard());
        verifyNoInteractions(travelOrderService);

        UserAccount account = UserAccount.builder().userId(1L).empNo("E0001").build();
        TravelOrderRespVO draft = sampleOrder(TravelOrderStatus.DRAFT.getCode());
        when(userAccountService.resolveOrBindFeishuUser(eq(OPEN_ID), any())).thenReturn(Optional.of(account));
        when(travelOrderService.findByOrderNo("1", ORDER_NO)).thenReturn(Optional.of(draft));

        // chatId / messageId 留空，验证同步回调分支不触发真实飞书网络调用
        P2CardActionTrigger validTrigger = buildTrigger(
                FeishuCardAction.FEEDBACK_TRAVEL_ORDER.getCode(), ORDER_NO,
                Map.of(FeishuCardAction.FEEDBACK_INPUT_NAME, "出发日期改为 2026-12-06"), null, null);
        P2CardActionTriggerResponse resp = channel.onCardAction(validTrigger);

        assertEquals(FeishuToastType.INFO.getValue(), resp.getToast().getType());
        assertEquals(FeishuReplyText.TRAVEL_ORDER_FEEDBACK_RECEIVED.getText(), resp.getToast().getContent());
        assertNotNull(resp.getCard());
        assertEquals(TravelOrderCardBuilder.CALLBACK_CARD_TYPE_RAW, resp.getCard().getType());
    }

    @Test
    @SuppressWarnings("unchecked")
    void stopCannotInterruptAnotherUsersTurn() {
        HarnessGateway gateway = mock(HarnessGateway.class);
        channel.init(gateway);
        Map<String, ActiveTurn> active = (Map<String, ActiveTurn>) ReflectionTestUtils.getField(channel, "activeTurnMap");
        active.put("t1", new ActiveTurn("masterAgent", "2", "gw-s2"));
        when(userAccountService.resolveOrBindFeishuUser(eq(OPEN_ID), any()))
                .thenReturn(Optional.of(UserAccount.builder().userId(1L).build()));
        P2CardActionTrigger trigger = buildTrigger(FeishuCardAction.STOP.getCode(), ORDER_NO, null, null, null);
        trigger.getEvent().getAction().setValue(Map.of(FeishuCardAction.ACTION_KEY,
                FeishuCardAction.STOP.getCode(), FeishuCardAction.TURN_ID_KEY, "t1"));
        assertEquals(FeishuToastType.WARNING.getValue(), channel.onCardAction(trigger).getToast().getType());
        verifyNoInteractions(gateway);
    }

    @Test
    @SuppressWarnings("unchecked")
    void stopUsesTheOwnersRuntimeSession() {
        HarnessGateway gateway = mock(HarnessGateway.class);
        HarnessAgent master = mock(HarnessAgent.class);
        channel.init(gateway);
        when(gateway.findAgent("masterAgent")).thenReturn(master);
        Map<String, ActiveTurn> active = (Map<String, ActiveTurn>) ReflectionTestUtils.getField(channel, "activeTurnMap");
        active.put("t1", new ActiveTurn("masterAgent", "1", "gw-s1"));
        when(userAccountService.resolveOrBindFeishuUser(eq(OPEN_ID), any()))
                .thenReturn(Optional.of(UserAccount.builder().userId(1L).build()));
        P2CardActionTrigger trigger = buildTrigger(FeishuCardAction.STOP.getCode(), ORDER_NO, null, null, null);
        trigger.getEvent().getAction().setValue(Map.of(FeishuCardAction.ACTION_KEY,
                FeishuCardAction.STOP.getCode(), FeishuCardAction.TURN_ID_KEY, "t1"));
        channel.onCardAction(trigger);
        verify(master).interrupt("1", "gw-s1");
    }

    private P2CardActionTrigger buildTrigger(String actionCode,
                                             String orderNo,
                                             Map<String, Object> formValue,
                                             String chatId,
                                             String messageId) {
        CallBackAction action = new CallBackAction();
        action.setValue(Map.of(
                FeishuCardAction.ACTION_KEY, actionCode,
                FeishuCardAction.ORDER_NO_KEY, orderNo));
        action.setFormValue(formValue);

        CallBackOperator operator = new CallBackOperator();
        operator.setOpenId(OPEN_ID);

        CallBackContext context = new CallBackContext();
        context.setOpenChatId(chatId);
        context.setOpenMessageId(messageId);

        P2CardActionTriggerData data = new P2CardActionTriggerData();
        data.setAction(action);
        data.setOperator(operator);
        data.setContext(context);

        P2CardActionTrigger trigger = new P2CardActionTrigger();
        trigger.setEvent(data);
        return trigger;
    }

    private TravelOrderRespVO sampleOrder(String status) {
        return TravelOrderRespVO.builder()
                .orderNo(ORDER_NO)
                .userId(1L)
                .empNo("E0001")
                .originCity("北京")
                .destCity("上海")
                .startDate(LocalDate.of(2026, 12, 5))
                .endDate(LocalDate.of(2026, 12, 7))
                .reason("客户交流")
                .status(status)
                .build();
    }
}
