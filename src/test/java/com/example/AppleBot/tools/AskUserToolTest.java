package com.example.AppleBot.tools;

import com.example.AppleBot.enums.AskUserUiType;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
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
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolSuspendException;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskUserToolTest {

    private final AskUserTool tool = new AskUserTool();

    @Test
    @DisplayName("AskUserUiType 解析、大小写匹配与默认值回退行为正确")
    void askUserUiType_parsesAndMatchesCorrectly() {
        assertEquals(AskUserUiType.DATE, AskUserUiType.fromCode(" DATE ").orElseThrow());
        assertTrue(AskUserUiType.fromCode("slider").isEmpty());
        assertEquals(AskUserUiType.TEXT, AskUserUiType.resolveOrDefault(null));
        assertEquals(AskUserUiType.TEXT, AskUserUiType.resolveOrDefault("unknown"));
        assertTrue(AskUserUiType.NUMBER.matches(" Number "));
        assertFalse(AskUserUiType.FORM.matches(null));
        assertTrue(AskUserUiType.SELECT.isChoiceType());
        assertTrue(AskUserUiType.MULTI_SELECT.isChoiceType());
        assertFalse(AskUserUiType.TEXT.isChoiceType());
        assertTrue(AskUserUiType.supportedCodesText().contains("multi_select"));
    }

    @Test
    @DisplayName("入参校验失败时直接返回纠错提示，不抛出 ToolSuspendException")
    void askUser_returnsPromptOnInvalidInput() {
        assertTrue(tool.askUser("   ", null, null, null).contains("question"));
        assertTrue(tool.askUser("请问去哪？", "slider", null, null).contains("text"));
        assertTrue(tool.askUser("请选择舱位", "select", List.of("  "), null).contains("options"));
        assertTrue(tool.askUser("请选择偏好", "multi_select", null, null).contains("options"));
        assertTrue(tool.askUser("请填写出差信息", "form", null, List.of()).contains("fields"));
    }

    @Test
    @DisplayName("7 种合法 ui_type 校验通过时均抛出带 trimmed question 的 ToolSuspendException")
    void askUser_throwsToolSuspendExceptionAcrossValidUiTypes() {
        ToolSuspendException defaultEx = assertThrows(ToolSuspendException.class,
                () -> tool.askUser("  请问出发日期？ ", null, null, null));
        assertEquals("请问出发日期？", defaultEx.getReason());

        for (String uiType : List.of("text", "number", "confirm", "date")) {
            ToolSuspendException ex = assertThrows(ToolSuspendException.class,
                    () -> tool.askUser("请确认：" + uiType, " " + uiType.toUpperCase() + " ", null, null));
            assertEquals("请确认：" + uiType, ex.getReason());
        }

        ToolSuspendException selectEx = assertThrows(ToolSuspendException.class,
                () -> tool.askUser("请选择航班", "SELECT", List.of("MU5101", "CA1501"), null));
        assertEquals("请选择航班", selectEx.getReason());

        ToolSuspendException multiEx = assertThrows(ToolSuspendException.class,
                () -> tool.askUser("请选择偏好", "multi_select", List.of("靠窗", "直飞"), null));
        assertEquals("请选择偏好", multiEx.getReason());

        ToolSuspendException formEx = assertThrows(ToolSuspendException.class,
                () -> tool.askUser("请补全信息", "FORM", null, List.of(
                        new AskUserTool.FormField("start_city", "出发城市", "text", true),
                        new AskUserTool.FormField("days", "出差天数", "number", false))));
        assertEquals("请补全信息", formEx.getReason());
    }

    @Test
    @DisplayName("Toolkit 注册后可生成含 FormField 的 Schema 并在调用时转换参数与挂起")
    @SuppressWarnings("unchecked")
    void askUser_registersWithToolkitAndConvertsSuspendedResult() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);

        List<ToolSchema> schemas = toolkit.getToolSchemas();
        assertEquals(1, schemas.size());
        ToolSchema schema = schemas.get(0);
        assertEquals(AskUserTool.ASK_USER, schema.getName());
        Map<String, Object> properties = (Map<String, Object>) schema.getParameters().get("properties");
        assertTrue(properties.containsKey("question"));
        assertTrue(properties.containsKey("ui_type"));
        assertTrue(properties.containsKey("options"));
        assertTrue(properties.containsKey("fields"));

        Map<String, Object> fieldsSchema = (Map<String, Object>) properties.get("fields");
        Map<String, Object> fieldItemProps = (Map<String, Object>)
                ((Map<String, Object>) fieldsSchema.get("items")).get("properties");
        assertTrue(fieldItemProps.keySet().containsAll(List.of("name", "label", "type", "required")));

        ToolUseBlock invalidCall = new ToolUseBlock(
                "call_ask_invalid",
                AskUserTool.ASK_USER,
                Map.of("question", "请填写", "ui_type", "form", "fields", List.of()),
                "{\"question\":\"请填写\",\"ui_type\":\"form\",\"fields\":[]}",
                null);
        ToolResultBlock invalidResult = toolkit.callTool(ToolCallParam.builder()
                .toolUseBlock(invalidCall)
                .input(invalidCall.getInput())
                .build()).block();
        assertNotNull(invalidResult);
        assertFalse(invalidResult.isSuspended());
        String invalidText = ((TextBlock) invalidResult.getOutput().get(0)).getText();
        assertTrue(invalidText.contains("fields"), "actual invalidText=" + invalidText);

        ToolUseBlock validCall = new ToolUseBlock(
                "call_ask_form",
                AskUserTool.ASK_USER,
                Map.of(
                        "question", "  请补充表单信息  ",
                        "ui_type", "form",
                        "fields", List.of(Map.of(
                                "name", "end_city",
                                "label", "目的城市",
                                "type", "text",
                                "required", true))),
                "{\"question\":\"  请补充表单信息  \",\"ui_type\":\"form\",\"fields\":[{\"name\":\"end_city\",\"label\":\"目的城市\",\"type\":\"text\",\"required\":true}]}",
                null);
        ToolResultBlock suspendedResult = toolkit.callTool(ToolCallParam.builder()
                .toolUseBlock(validCall)
                .input(validCall.getInput())
                .build()).block();
        assertNotNull(suspendedResult);
        assertTrue(suspendedResult.isSuspended());
        String suspendText = ((TextBlock) suspendedResult.getOutput().get(0)).getText();
        assertTrue(suspendText.contains("请补充表单信息"));
    }

    @Test
    @DisplayName("HarnessAgent 调用 ask_user 后停在 TOOL_SUSPENDED，并支持携同 id 的 ToolResultBlock 续跑")
    void askUser_suspendsHarnessAgentAndResumesWithToolResult() {
        Model stubModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                boolean hasAnswer = messages.stream().anyMatch(m -> m.getContent().stream()
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .anyMatch(tr -> AskUserTool.ASK_USER.equals(tr.getName())));
                if (!hasAnswer) {
                    return Flux.just(ChatResponse.builder()
                            .id("ask-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_ask_date_1",
                                    AskUserTool.ASK_USER,
                                    Map.of("question", "请选择出发日期", "ui_type", "date"),
                                    "{\"question\":\"请选择出发日期\",\"ui_type\":\"date\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("ask-1")
                        .content(List.of(TextBlock.builder().text("已收到出发日期 2026-12-20").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-ask-user";
            }
        };

        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);
        HarnessAgent agent = HarnessAgent.builder()
                .agentId("ask-test-agent")
                .name("ask-test-agent")
                .sysPrompt("测试提问助手")
                .model(stubModel)
                .toolkit(toolkit)
                .stateStore(new InMemoryAgentStateStore())
                .disableShellTool()
                .disableFilesystemTools()
                .disableSubagents()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableTranscript()
                .disableWorkspaceContext()
                .enablePendingToolRecovery(true)
                .build();

        RuntimeContext rc = RuntimeContext.builder().userId("1").sessionId("s-ask-1").build();
        List<AgentEvent> firstEvents = agent.streamEvents(
                Msg.builder().role(MsgRole.USER).textContent("帮我申请去上海的差旅").build(), rc)
                .collectList()
                .block();
        assertNotNull(firstEvents);

        RequireExternalExecutionEvent extEvent = firstEvents.stream()
                .filter(RequireExternalExecutionEvent.class::isInstance)
                .map(RequireExternalExecutionEvent.class::cast)
                .findFirst()
                .orElseThrow();
        ToolUseBlock askCall = extEvent.getToolCalls().get(0);
        assertEquals(AskUserTool.ASK_USER, askCall.getName());
        assertEquals("date", askCall.getInput().get("ui_type"));

        Msg firstResult = firstEvents.stream()
                .filter(AgentResultEvent.class::isInstance)
                .map(AgentResultEvent.class::cast)
                .reduce((a, b) -> b)
                .orElseThrow()
                .getResult();
        assertEquals(GenerateReason.TOOL_SUSPENDED, firstResult.getGenerateReason());

        Msg resumeMsg = Msg.builder()
                .role(MsgRole.TOOL)
                .content(new ToolResultBlock(
                        askCall.getId(),
                        askCall.getName(),
                        List.of(TextBlock.builder().text("2026-12-20").build())))
                .build();
        Msg finalResult = agent.call(resumeMsg, rc).block();
        assertNotNull(finalResult);
        assertEquals(GenerateReason.MODEL_STOP, finalResult.getGenerateReason());
        assertEquals("已收到出发日期 2026-12-20", finalResult.getTextContent());
    }
}
