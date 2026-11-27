package com.example.AppleBot.channels;

import com.example.AppleBot.enums.BotAgentEnum;
import com.example.AppleBot.enums.FeishuCardStatus;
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
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
