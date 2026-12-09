package com.example.AppleBot.channels;

import com.example.AppleBot.entity.record.PendingHitlPrompt;
import com.example.AppleBot.entity.record.PendingInteraction;
import com.example.AppleBot.enums.FeishuCardAction;
import com.example.AppleBot.tools.AskUserTool;
import com.example.AppleBot.tools.TravelBookingTools;
import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HitlCardBuilderTest {

    @Test
    @DisplayName("Permission ASK 确认卡展示中文参数与确认/拒绝回调按钮")
    @SuppressWarnings("unchecked")
    void buildPermissionConfirmCard_rendersDetailsAndButtons() {
        ToolUseBlock bookCall = new ToolUseBlock(
                "call_book_1",
                TravelBookingTools.BOOK_TRAVEL,
                Map.of(
                        "order_no", "TRV-20261209-001",
                        "booking_type", "FLIGHT",
                        "item_title", "MU5101 北京-上海",
                        "amount", "980"),
                null);
        PendingInteraction interaction = new PendingInteraction(
                "int-confirm-1",
                PendingHitlPrompt.Kind.CONFIRM,
                "1",
                "sess-1",
                "chat-1",
                "bookingAgent",
                "sub-99",
                null,
                bookCall);

        Map<String, Object> card = HitlCardBuilder.buildPermissionConfirmCard(interaction);
        assertEquals("2.0", card.get("schema"));
        Map<String, Object> header = (Map<String, Object>) card.get("header");
        assertEquals(HitlCardBuilder.TEMPLATE_ORANGE, header.get("template"));

        List<Map<String, Object>> elements = (List<Map<String, Object>>)
                ((Map<String, Object>) card.get("body")).get("elements");
        String markdown = (String) elements.get(0).get("content");
        assertTrue(markdown.contains("办理机票/火车票/酒店预订"));
        assertTrue(markdown.contains("关联差旅单号"));
        assertTrue(markdown.contains("TRV-20261209-001"));
        assertTrue(markdown.contains("订单金额（元）"));
        assertTrue(markdown.contains("980"));

        Map<String, Object> columnSet = elements.stream()
                .filter(e -> "column_set".equals(e.get("tag")))
                .findFirst()
                .orElseThrow();
        List<Map<String, Object>> columns = (List<Map<String, Object>>) columnSet.get("columns");
        assertEquals(2, columns.size());

        Map<String, Object> confirmBtn = ((List<Map<String, Object>>) columns.get(0).get("elements")).get(0);
        Map<String, Object> rejectBtn = ((List<Map<String, Object>>) columns.get(1).get("elements")).get(0);
        Map<String, Object> confirmVal = (Map<String, Object>)
                ((List<Map<String, Object>>) confirmBtn.get("behaviors")).get(0).get("value");
        Map<String, Object> rejectVal = (Map<String, Object>)
                ((List<Map<String, Object>>) rejectBtn.get("behaviors")).get(0).get("value");
        assertEquals(FeishuCardAction.CONFIRM_TOOL.getCode(), confirmVal.get(FeishuCardAction.ACTION_KEY));
        assertEquals("int-confirm-1", confirmVal.get(FeishuCardAction.INTERACTION_ID_KEY));
        assertEquals(FeishuCardAction.REJECT_TOOL.getCode(), rejectVal.get(FeishuCardAction.ACTION_KEY));
        assertEquals("int-confirm-1", rejectVal.get(FeishuCardAction.INTERACTION_ID_KEY));
    }

    @Test
    @DisplayName("ask_user 七种 ui_type 均渲染出对应的飞书 Card 2.0 组件")
    @SuppressWarnings("unchecked")
    void buildAskUserCard_supportsAllSevenUiTypes() {
        // 1. select <= 4 项：按钮组
        Map<String, Object> smallSelect = HitlCardBuilder.buildAskUserCard(askInteraction(
                "select",
                Map.of("question", "请选择方案", "ui_type", "select", "options", List.of("方案A", "方案B"))));
        List<Map<String, Object>> smallEls = bodyElements(smallSelect);
        assertEquals(2L, smallEls.stream().filter(e -> "button".equals(e.get("tag"))).count());

        // 2. select > 4 项：form + select_static
        Map<String, Object> bigSelect = HitlCardBuilder.buildAskUserCard(askInteraction(
                "select",
                Map.of("question", "请选择城市", "ui_type", "select",
                        "options", List.of("北京", "上海", "广州", "深圳", "杭州"))));
        List<Map<String, Object>> bigFormEls = formElements(bigSelect);
        assertTrue(bigFormEls.stream().anyMatch(e -> "select_static".equals(e.get("tag"))));

        // 3. multi_select：form + multi_select_static
        Map<String, Object> multiCard = HitlCardBuilder.buildAskUserCard(askInteraction(
                "multi_select",
                Map.of("question", "请选择偏好", "ui_type", "multi_select", "options", List.of("靠窗", "直飞"))));
        assertTrue(formElements(multiCard).stream().anyMatch(e -> "multi_select_static".equals(e.get("tag"))));

        // 4. confirm：column_set 含确认/取消按钮
        Map<String, Object> confirmCard = HitlCardBuilder.buildAskUserCard(askInteraction(
                "confirm",
                Map.of("question", "是否需要接机？", "ui_type", "confirm")));
        assertTrue(bodyElements(confirmCard).stream().anyMatch(e -> "column_set".equals(e.get("tag"))));

        // 5. date：form + date_picker
        Map<String, Object> dateCard = HitlCardBuilder.buildAskUserCard(askInteraction(
                "date",
                Map.of("question", "请选择出发日期", "ui_type", "date")));
        assertTrue(formElements(dateCard).stream().anyMatch(e -> "date_picker".equals(e.get("tag"))));

        // 6 & 7. text / number：form + input
        Map<String, Object> numberCard = HitlCardBuilder.buildAskUserCard(askInteraction(
                "number",
                Map.of("question", "请输入预算上限", "ui_type", "number")));
        assertTrue(formElements(numberCard).stream().anyMatch(e -> "input".equals(e.get("tag"))));

        Map<String, Object> textCard = HitlCardBuilder.buildAskUserCard(askInteraction(
                "text",
                Map.of("question", "请补充出差事由", "ui_type", "text")));
        assertTrue(formElements(textCard).stream().anyMatch(e -> "input".equals(e.get("tag"))));

        // 8. form：多字段（含 input + date_picker）
        Map<String, Object> multiFieldCard = HitlCardBuilder.buildAskUserCard(askInteraction(
                "form",
                Map.of(
                        "question", "请完善差旅信息",
                        "ui_type", "form",
                        "fields", List.of(
                                Map.of("name", "end_city", "label", "目的城市", "type", "text", "required", true),
                                Map.of("name", "start_date", "label", "出发日期", "type", "date", "required", true)))));
        List<Map<String, Object>> multiFormEls = formElements(multiFieldCard);
        assertTrue(multiFormEls.stream().anyMatch(e -> "input".equals(e.get("tag")) && "end_city".equals(e.get("name"))));
        assertTrue(multiFormEls.stream().anyMatch(e -> "date_picker".equals(e.get("tag")) && "start_date".equals(e.get("name"))));
    }

    @Test
    @DisplayName("只读状态卡不包含任何交互按钮或表单")
    void buildReadonlyStatusCard_containsNoInteractiveElements() {
        Map<String, Object> card = HitlCardBuilder.buildReadonlyStatusCard(
                "操作已确认", "已提交确认结果", HitlCardBuilder.TEMPLATE_GREEN);
        List<Map<String, Object>> elements = bodyElements(card);
        assertFalse(elements.stream().anyMatch(e ->
                "button".equals(e.get("tag")) || "form".equals(e.get("tag")) || "column_set".equals(e.get("tag"))));
    }

    private static PendingInteraction askInteraction(String uiType, Map<String, Object> input) {
        return new PendingInteraction(
                "int-ask-1",
                PendingHitlPrompt.Kind.ASK_USER,
                "1",
                "sess-1",
                "chat-1",
                "masterAgent",
                "gw-1",
                uiType,
                new ToolUseBlock("call_ask_1", AskUserTool.ASK_USER, input, null));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> bodyElements(Map<String, Object> card) {
        return (List<Map<String, Object>>) ((Map<String, Object>) card.get("body")).get("elements");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> formElements(Map<String, Object> card) {
        Map<String, Object> form = bodyElements(card).stream()
                .filter(e -> "form".equals(e.get("tag")))
                .findFirst()
                .orElseThrow();
        return (List<Map<String, Object>>) form.get("elements");
    }
}
