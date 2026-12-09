package com.example.AppleBot.channels;

import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.enums.FeishuCardElement;
import com.example.AppleBot.enums.FeishuCardStatus;
import com.example.AppleBot.enums.ChatTurnStatus;
import com.example.AppleBot.entity.record.PendingHitlPrompt;
import com.example.AppleBot.entity.record.RenderedReply;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.Client;
import com.lark.oapi.service.cardkit.CardkitService;
import com.lark.oapi.service.cardkit.v1.model.ContentCardElementReq;
import com.lark.oapi.service.cardkit.v1.model.ContentCardElementResp;
import com.lark.oapi.service.cardkit.v1.model.CreateCardReq;
import com.lark.oapi.service.cardkit.v1.model.CreateCardResp;
import com.lark.oapi.service.cardkit.v1.model.CreateCardRespBody;
import com.lark.oapi.service.cardkit.v1.model.SettingsCardReq;
import com.lark.oapi.service.cardkit.v1.model.SettingsCardResp;
import com.lark.oapi.service.cardkit.v1.resource.Card;
import com.lark.oapi.service.cardkit.v1.resource.CardElement;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import com.lark.oapi.service.im.v1.resource.Message;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FeishuCardRendererTest {

    @Test
    void renderStream_handlesNullSourceAndNullToolNameWithoutNpe() throws Exception {
        Client client = mock(Client.class);
        CardkitService cardkitService = mock(CardkitService.class);
        com.lark.oapi.service.cardkit.v1.V1 cardkitV1 = mock(com.lark.oapi.service.cardkit.v1.V1.class);
        Card cardResource = mock(Card.class);
        CardElement cardElementResource = mock(CardElement.class);
        ImService imService = mock(ImService.class);
        com.lark.oapi.service.im.v1.V1 imV1 = mock(com.lark.oapi.service.im.v1.V1.class);
        Message messageResource = mock(Message.class);

        when(client.cardkit()).thenReturn(cardkitService);
        when(cardkitService.v1()).thenReturn(cardkitV1);
        when(cardkitV1.card()).thenReturn(cardResource);
        when(cardkitV1.cardElement()).thenReturn(cardElementResource);

        when(client.im()).thenReturn(imService);
        when(imService.v1()).thenReturn(imV1);
        when(imV1.message()).thenReturn(messageResource);

        CreateCardRespBody cardRespBody = new CreateCardRespBody();
        cardRespBody.setCardId("card_123");
        CreateCardResp createCardResp = mock(CreateCardResp.class);
        when(createCardResp.success()).thenReturn(true);
        when(createCardResp.getData()).thenReturn(cardRespBody);
        when(cardResource.create(any(CreateCardReq.class))).thenReturn(createCardResp);

        ReplyMessageResp replyResp = mock(ReplyMessageResp.class);
        when(replyResp.success()).thenReturn(true);
        when(messageResource.reply(any(ReplyMessageReq.class))).thenReturn(replyResp);

        ContentCardElementResp elementResp = mock(ContentCardElementResp.class);
        when(elementResp.success()).thenReturn(true);
        when(cardElementResource.content(any(ContentCardElementReq.class))).thenReturn(elementResp);

        SettingsCardResp settingsResp = mock(SettingsCardResp.class);
        when(settingsResp.success()).thenReturn(true);
        when(cardResource.settings(any(SettingsCardReq.class))).thenReturn(settingsResp);

        // AgentStartEvent default source is null; ToolCallStartEvent with null tool name should be skipped safely.
        AgentStartEvent startWithoutSource = new AgentStartEvent("s1", "r1", "masterAgent");
        ToolCallStartEvent toolWithNullName = new ToolCallStartEvent("r1", "tc1", null);
        TextBlockDeltaEvent delta = new TextBlockDeltaEvent("r1", "b1", "你好");

        FeishuCardRenderer renderer = new FeishuCardRenderer(client, new ObjectMapper());
        renderer.renderStream("msg_1", Flux.just(startWithoutSource, toolWithNullName, delta));

        ArgumentCaptor<ContentCardElementReq> captor = ArgumentCaptor.forClass(ContentCardElementReq.class);
        verify(cardElementResource, times(3)).content(captor.capture());

        List<ContentCardElementReq> requests = captor.getAllValues();
        assertEquals(FeishuCardStatus.PROCESSING.withDetail(BotAgentEnum.MASTER.getAgentId()),
                requests.get(0).getContentCardElementReqBody().getContent());
        assertEquals("你好", requests.get(1).getContentCardElementReqBody().getContent());
        assertEquals(FeishuCardStatus.COMPLETED.getText(), requests.get(2).getContentCardElementReqBody().getContent());
        verify(cardResource, times(1)).settings(any(SettingsCardReq.class));
    }

    @Test
    void renderStream_collectsDraftOrderNoFromApplyTripToolAndSkipsSubagentText() throws Exception {
        Client client = mock(Client.class);
        CardkitService cardkitService = mock(CardkitService.class);
        com.lark.oapi.service.cardkit.v1.V1 cardkitV1 = mock(com.lark.oapi.service.cardkit.v1.V1.class);
        Card cardResource = mock(Card.class);
        CardElement cardElementResource = mock(CardElement.class);
        ImService imService = mock(ImService.class);
        com.lark.oapi.service.im.v1.V1 imV1 = mock(com.lark.oapi.service.im.v1.V1.class);
        Message messageResource = mock(Message.class);

        when(client.cardkit()).thenReturn(cardkitService);
        when(cardkitService.v1()).thenReturn(cardkitV1);
        when(cardkitV1.card()).thenReturn(cardResource);
        when(cardkitV1.cardElement()).thenReturn(cardElementResource);
        when(client.im()).thenReturn(imService);
        when(imService.v1()).thenReturn(imV1);
        when(imV1.message()).thenReturn(messageResource);

        CreateCardRespBody cardRespBody = new CreateCardRespBody();
        cardRespBody.setCardId("card_456");
        CreateCardResp createCardResp = mock(CreateCardResp.class);
        when(createCardResp.success()).thenReturn(true);
        when(createCardResp.getData()).thenReturn(cardRespBody);
        when(cardResource.create(any(CreateCardReq.class))).thenReturn(createCardResp);

        ReplyMessageResp replyResp = mock(ReplyMessageResp.class);
        when(replyResp.success()).thenReturn(true);
        when(messageResource.reply(any(ReplyMessageReq.class))).thenReturn(replyResp);

        ContentCardElementResp elementResp = mock(ContentCardElementResp.class);
        when(elementResp.success()).thenReturn(true);
        when(cardElementResource.content(any(ContentCardElementReq.class))).thenReturn(elementResp);

        SettingsCardResp settingsResp = mock(SettingsCardResp.class);
        when(settingsResp.success()).thenReturn(true);
        when(cardResource.settings(any(SettingsCardReq.class))).thenReturn(settingsResp);

        ToolResultTextDeltaEvent toolResult = (ToolResultTextDeltaEvent) new ToolResultTextDeltaEvent(
                "r1", "tc1", "apply_trip_tool",
                "差旅申请单草稿已创建：单号 TRV-20261128-ABCD1234，状态：DRAFT")
                .withSource("gw-abc/travelOrderAgent");
        TextBlockDeltaEvent subagentText = (TextBlockDeltaEvent) new TextBlockDeltaEvent("r1", "b1", "子智能体内部回复")
                .withSource("gw-abc/travelOrderAgent");
        TextBlockDeltaEvent masterText = new TextBlockDeltaEvent("r2", "b2", "已为您创建差旅草稿，请在卡片中确认。");

        FeishuCardRenderer renderer = new FeishuCardRenderer(client, new ObjectMapper());
        RenderedReply reply = renderer.renderStream("msg_2", Flux.just(toolResult, subagentText, masterText));

        assertEquals(List.of("TRV-20261128-ABCD1234"), reply.draftOrderNos());
        assertEquals("已为您创建差旅草稿，请在卡片中确认。", reply.text());
        assertEquals(ChatTurnStatus.COMPLETED, reply.status());
        ArgumentCaptor<ContentCardElementReq> captor = ArgumentCaptor.forClass(ContentCardElementReq.class);
        verify(cardElementResource, times(2)).content(captor.capture());
        assertEquals("已为您创建差旅草稿，请在卡片中确认。",
                captor.getAllValues().get(0).getContentCardElementReqBody().getContent());
        assertTrue(captor.getAllValues().stream()
                .noneMatch(r -> r.getContentCardElementReqBody().getContent().contains("子智能体内部回复")));
    }

    @Test
    void renderStream_updatesTaskListFromCustomEventAndTodoWriteToolResult() throws Exception {
        CardElement cardElementResource = mock(CardElement.class);
        Client client = mockFeishuClient("card_789", cardElementResource);

        CustomEvent initialPlan = new CustomEvent(
                IntentRoutingMiddleWare.TASK_LIST_UPDATE_EVENT,
                Map.of("content", "- [~] 委派 travelOrderAgent 办理差旅单\n- [ ] 委派 itineraryPlanAgent 规划行程"));
        ToolCallStartEvent todoStart = new ToolCallStartEvent("r1", "tc_todo_1", "todo_write");
        ToolResultTextDeltaEvent todoPart1 = new ToolResultTextDeltaEvent(
                "r1", "tc_todo_1", "todo_write", "1 open todo(s):\n- [x] 委派 travelOrderAgent 办理差旅单\n");
        ToolResultTextDeltaEvent todoPart2 = new ToolResultTextDeltaEvent(
                "r1", "tc_todo_1", "todo_write", "- [~] 委派 itineraryPlanAgent 规划行程");
        ToolResultEndEvent todoEnd = new ToolResultEndEvent(
                "r1", "tc_todo_1", "todo_write", ToolResultState.SUCCESS);
        TextBlockDeltaEvent finalText = new TextBlockDeltaEvent("r2", "b1", "已为你按顺序完成任务。");

        FeishuCardRenderer renderer = new FeishuCardRenderer(client, new ObjectMapper());
        renderer.renderStream("msg_3", Flux.just(initialPlan, todoStart, todoPart1, todoPart2, todoEnd, finalText));

        ArgumentCaptor<ContentCardElementReq> captor = ArgumentCaptor.forClass(ContentCardElementReq.class);
        verify(cardElementResource, times(5)).content(captor.capture());

        List<ContentCardElementReq> updates = captor.getAllValues();
        assertEquals(FeishuCardElement.TASK_LIST.getElementId(), updates.get(0).getElementId());
        assertEquals("**任务进度**\n⏳ 委派 travelOrderAgent 办理差旅单\n⬜ 委派 itineraryPlanAgent 规划行程",
                updates.get(0).getContentCardElementReqBody().getContent());

        assertEquals(FeishuCardElement.STATUS.getElementId(), updates.get(1).getElementId());
        assertEquals(FeishuCardStatus.UPDATING_TASKS.getText(),
                updates.get(1).getContentCardElementReqBody().getContent());

        assertEquals(FeishuCardElement.TASK_LIST.getElementId(), updates.get(2).getElementId());
        assertEquals("**任务进度**\n✅ 委派 travelOrderAgent 办理差旅单\n⏳ 委派 itineraryPlanAgent 规划行程",
                updates.get(2).getContentCardElementReqBody().getContent());
    }

    @Test
    void formatTodoChecklist_ignoresToolErrorTextWithoutTodoMarkers() {
        assertEquals("", FeishuCardRenderer.formatTodoChecklist(
                "Error: at most one task may be in_progress at a time"));
    }

    @Test
    void renderStream_createsCardWithUniqueElementIds() throws Exception {
        CardElement cardElementResource = mock(CardElement.class);
        Client client = mockFeishuClient("card_unique", cardElementResource);

        new FeishuCardRenderer(client, new ObjectMapper()).renderStream("msg_unique", Flux.empty());

        ArgumentCaptor<CreateCardReq> cardCaptor = ArgumentCaptor.forClass(CreateCardReq.class);
        verify(client.cardkit().v1().card()).create(cardCaptor.capture());
        var elements = new ObjectMapper().readTree(cardCaptor.getValue().getCreateCardReqBody().getData())
                .path("body").path("elements");
        List<String> elementIds = new ArrayList<>();
        elements.forEach(el -> elementIds.add(el.path("element_id").asText()));
        assertEquals(List.of(
                FeishuCardElement.STATUS.getElementId(),
                FeishuCardElement.TASK_LIST.getElementId(),
                FeishuCardElement.CONTENT.getElementId(),
                FeishuCardElement.STOP_BUTTON.getElementId()), elementIds);
    }

    @Test
    void renderStream_capturesSubagentConfirmAndStopsMasterStreamAtChildEnd() throws Exception {
        CardElement cardElementResource = mock(CardElement.class);
        Client client = mockFeishuClient("card_confirm", cardElementResource);

        String sourcePath = "gw-s1/bookingAgent";
        AgentStartEvent childStart = (AgentStartEvent) new AgentStartEvent("sub-book-99", "r_sub", "bookingAgent")
                .withSource(sourcePath);
        ToolUseBlock bookCall = new ToolUseBlock(
                "call_book_1",
                "book_travel_tool",
                Map.of("order_no", "TRV-1", "amount", "980"),
                null);
        RequireUserConfirmEvent confirmEvent = (RequireUserConfirmEvent) new RequireUserConfirmEvent(
                "r_sub", List.of(bookCall)).withSource(sourcePath);
        AgentEndEvent childEnd = (AgentEndEvent) new AgentEndEvent("r_sub").withSource(sourcePath);

        AtomicBoolean masterContinuedAfterPause = new AtomicBoolean(false);
        Flux<AgentEvent> events = Flux.concat(
                Flux.just(childStart, confirmEvent, childEnd),
                Flux.defer(() -> {
                    masterContinuedAfterPause.set(true);
                    return Flux.just(new TextBlockDeltaEvent("r_master", "b1", "主控不应继续生成这段内容"));
                }));

        RenderedReply reply = new FeishuCardRenderer(client, new ObjectMapper()).renderStream("msg_confirm", events);

        assertFalse(masterContinuedAfterPause.get());
        assertEquals(ChatTurnStatus.SUSPENDED, reply.status());
        assertNotNull(reply.pendingHitl());
        assertEquals(PendingHitlPrompt.Kind.CONFIRM, reply.pendingHitl().kind());
        assertEquals("bookingAgent", reply.pendingHitl().targetAgentId());
        assertEquals("sub-book-99", reply.pendingHitl().targetSessionId());
        assertEquals("call_book_1", reply.pendingHitl().toolCall().getId());

        ArgumentCaptor<ContentCardElementReq> captor = ArgumentCaptor.forClass(ContentCardElementReq.class);
        verify(cardElementResource, org.mockito.Mockito.atLeastOnce()).content(captor.capture());
        List<ContentCardElementReq> updates = captor.getAllValues();
        assertEquals(FeishuCardStatus.WAITING_CONFIRM.getText(),
                updates.getLast().getContentCardElementReqBody().getContent());
        assertTrue(updates.stream().noneMatch(r ->
                FeishuCardStatus.SUMMARIZING.getText().equals(r.getContentCardElementReqBody().getContent())));
    }

    @Test
    void renderStream_capturesRootAskUserAndSetsWaitingInputStatus() throws Exception {
        CardElement cardElementResource = mock(CardElement.class);
        Client client = mockFeishuClient("card_ask", cardElementResource);

        ToolUseBlock askCall = new ToolUseBlock(
                "call_ask_1",
                "ask_user",
                Map.of("question", "请选择出发日期", "ui_type", "date"),
                null);
        RequireExternalExecutionEvent externalEvent = new RequireExternalExecutionEvent("r1", List.of(askCall));
        AgentResultEvent resultEvent = new AgentResultEvent(Msg.builder()
                .role(MsgRole.ASSISTANT)
                .generateReason(GenerateReason.TOOL_SUSPENDED)
                .content(askCall)
                .build());

        RenderedReply reply = new FeishuCardRenderer(client, new ObjectMapper())
                .renderStream("msg_ask", Flux.just(externalEvent, resultEvent));

        assertEquals(ChatTurnStatus.SUSPENDED, reply.status());
        assertEquals("需要您补充信息：请选择出发日期", reply.text());
        assertNotNull(reply.pendingHitl());
        assertEquals(PendingHitlPrompt.Kind.ASK_USER, reply.pendingHitl().kind());
        assertNull(reply.pendingHitl().targetAgentId());
        assertNull(reply.pendingHitl().targetSessionId());
        assertEquals("call_ask_1", reply.pendingHitl().toolCall().getId());

        ArgumentCaptor<ContentCardElementReq> captor = ArgumentCaptor.forClass(ContentCardElementReq.class);
        verify(cardElementResource, times(2)).content(captor.capture());
        assertEquals(FeishuCardStatus.WAITING_INPUT.getText(),
                captor.getAllValues().getLast().getContentCardElementReqBody().getContent());
    }

    private Client mockFeishuClient(String cardId, CardElement cardElementResource) throws Exception {
        Client client = mock(Client.class);
        CardkitService cardkitService = mock(CardkitService.class);
        com.lark.oapi.service.cardkit.v1.V1 cardkitV1 = mock(com.lark.oapi.service.cardkit.v1.V1.class);
        Card cardResource = mock(Card.class);
        ImService imService = mock(ImService.class);
        com.lark.oapi.service.im.v1.V1 imV1 = mock(com.lark.oapi.service.im.v1.V1.class);
        Message messageResource = mock(Message.class);

        when(client.cardkit()).thenReturn(cardkitService);
        when(cardkitService.v1()).thenReturn(cardkitV1);
        when(cardkitV1.card()).thenReturn(cardResource);
        when(cardkitV1.cardElement()).thenReturn(cardElementResource);
        when(client.im()).thenReturn(imService);
        when(imService.v1()).thenReturn(imV1);
        when(imV1.message()).thenReturn(messageResource);

        CreateCardRespBody cardRespBody = new CreateCardRespBody();
        cardRespBody.setCardId(cardId);
        CreateCardResp createCardResp = mock(CreateCardResp.class);
        when(createCardResp.success()).thenReturn(true);
        when(createCardResp.getData()).thenReturn(cardRespBody);
        when(cardResource.create(any(CreateCardReq.class))).thenReturn(createCardResp);

        ReplyMessageResp replyResp = mock(ReplyMessageResp.class);
        when(replyResp.success()).thenReturn(true);
        when(messageResource.reply(any(ReplyMessageReq.class))).thenReturn(replyResp);

        ContentCardElementResp elementResp = mock(ContentCardElementResp.class);
        when(elementResp.success()).thenReturn(true);
        when(cardElementResource.content(any(ContentCardElementReq.class))).thenReturn(elementResp);

        SettingsCardResp settingsResp = mock(SettingsCardResp.class);
        when(settingsResp.success()).thenReturn(true);
        when(cardResource.settings(any(SettingsCardReq.class))).thenReturn(settingsResp);
        return client;
    }
}
