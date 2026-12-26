package com.example.AppleBot.evaluation;

import com.example.AppleBot.channels.FeiShuChannel;
import com.example.AppleBot.config.*;
import com.example.AppleBot.conversation.*;
import com.example.AppleBot.entity.record.PendingInteraction;
import com.example.AppleBot.intention.component.*;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.example.AppleBot.memory.UserPreferenceMiddleware;
import com.example.AppleBot.tools.*;
import com.example.AppleBot.tools.middleware.travelHook.*;
import com.example.AppleBot.tools.planner.ItineraryPlannerEngine;
import com.example.AppleBot.tools.review.ObjectiveReviewEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.lark.oapi.Client;
import com.lark.oapi.event.cardcallback.model.*;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import reactor.core.publisher.Flux;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static com.example.AppleBot.evaluation.EvaluationEnvironment.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.*;

/** Local JSON-lines bridge. Only accessible on the test classpath via a child process. */
public final class EvaluationController implements AutoCloseable {
    private final FeiShuChannel channel = new FeiShuChannel(new AppleBotProperties());
    private final InMemoryAgentStateStore states = new InMemoryAgentStateStore();
    private final EvaluationEnvironment env;
    private final GatewayBootstrap gateway;
    private final ExecutorService callbacks = Executors.newSingleThreadExecutor();
    private final String user;
    private final List<String> drafts = new ArrayList<>();

    private EvaluationController(EvaluationEnvironment env, Model model, Path events) throws Exception {
        this.env = env;
        user = Long.toString(env.uid);
        var trace = new TraceMiddleware(events.toString(),true);
        var access = new TravelAccessService();
        var guard = new TravelOrderGuardMiddleware();
        setField(access,"userAccountService",env.users);
        setField(guard,"userAccountService",env.users);
        var injection = new PromptInjectionGuardMiddleware();
        var work = new SessionWorkStateMiddleware(env.board);
        var ask = new AskUserTool();
        var prefs = new UserPreferenceMiddleware(env.cache,env.profiles,env.notes,env.scheduler,env.memory);
        var preferenceTools = new UserPreferenceTools(env.notes,env.filter,env.scheduler);
        setField(preferenceTools,"goldenCache",env.cache);
        setField(preferenceTools,"memoryProperties",env.memory);
        var sub = new SubAgentConfig(model,states,guard,new TrainQueryGuardMiddleware(null),
                new FlightQueryGuardMiddleware(null),new StaysQueryGuardMiddleware(null),
                List.of(env.suppliers()),ask,injection,prefs,work,new EpisodicMemoryTools(env.episodes,env.memory));
        setField(sub,"traceMiddleware",trace);
        var orderTools = new TravelOrderTools();
        setField(orderTools,"travelOrderService",env.orders);
        var bookTools = new TravelBookingTools(env.bookings);
        setField(bookTools,"travelItineraryPlanService",env.plans);
        var planner = new ItineraryPlanTools(env.plans,env.orders,new ObjectiveReviewEngine(),model,
                env.search,new ItineraryPlannerEngine(),sub.defaultTravelPolicyProvider());
        setField(planner,"episodicMemoryStore",env.episodes);
        setField(planner,"redissonClient",env.redis);
        for (Object t : List.of(orderTools,bookTools,planner)) setField(t,"sessionWorkStateStore",env.board);
        var specs = List.of(sub.travelOrderSubAgent(orderTools),sub.bookingSubAgent(bookTools),
                sub.itineraryPlanSubAgent(planner),sub.infoSubAgent(new TravelPolicyTools(sub.defaultTravelPolicyProvider())));
        var route = new IntentRoutingMiddleWare();
        setField(route,"intentRuleMatcher",new IntentRuleMatcher());
        setField(route,"model",model);
        // The isolated suite has no vector service or remote decision service. Exercise L1 and L3.
        var properties = new AppleDecisionProperties();
        properties.setEnabled("IntentDecisionMatcher.match".equals(env.fault.path("target").asText()));
        properties.setEndpoint(java.net.URI.create("https://decision.invalid/test"));
        properties.setApiKey("fixture");
        properties.setModelName("fixture");
        var http = mock(java.net.http.HttpClient.class);
        when(http.sendAsync(any(),any())).thenAnswer(i -> {
            if (!env.inject("IntentDecisionMatcher.match")) throw new IllegalStateException("Unexpected request");
            return CompletableFuture.failedFuture(new java.net.http.HttpTimeoutException("fixture timeout"));
        });
        var ctor = IntentDecisionMatcher.class.getDeclaredConstructor(AppleDecisionProperties.class, java.net.http.HttpClient.class);
        ctor.setAccessible(true);
        var decision = ctor.newInstance(properties,http);
        setField(route,"intentDecisionMatcher",decision);
        var main = new AgentGatewayConfig();
        setField(main,"traceMiddleware",trace);
        setField(main,"historyRecallTools",new HistoryRecallTools(env.sessions,env.turns));
        var history = new ConversationHistoryMiddleware(env.conversations,states,env.props,env.board);
        var master = main.masterAgentWithMemory(model,states,route,history,specs,ask,
                new TravelAccessMiddleware(access),injection,preferenceTools,prefs,work);
        var builder = GatewayBootstrap.builder().agent("masterAgent",master).mainAgent("masterAgent");
        for (var spec : specs) {
            if (spec.factory().apply("evaluation") instanceof HarnessAgent agent)
                builder.agent(spec.agentEnum().getAgentId(),agent);
        }
        gateway = builder.build();
        setField(channel,"traceMiddleware",trace);
        setField(channel,"executor",callbacks);
        setField(channel,"conversationService",env.conversations);
        setField(channel,"agentStateStore",states);
        setField(channel,"sessionWorkStateStore",env.board);
        setField(channel,"userAccountService",env.users);
        setField(channel,"travelOrderService",env.orders);
        setField(channel,"redissonClient",env.redis);
        setField(channel,"userMemoryNoteMapper",env.notes);
        setField(channel,"userGoldenProfileMapper",env.profiles);
        setField(channel,"episodicMemoryStore",env.episodes);
        setField(channel,"goldenProfileCache",env.cache);
        setField(channel,"dreamingScheduler",env.scheduler);
        setField(channel,"memorySafetyFilter",env.filter);
        setField(channel,"apiClient",client());
        channel.init(gateway.gateway());
    }

    private Client client() throws Exception {
        Client client = mock(Client.class,RETURNS_DEEP_STUBS);
        when(client.cardkit().v1().card().create(any()).success()).thenReturn(true);
        when(client.cardkit().v1().card().create(any()).getData().getCardId()).thenReturn("eval-card");
        var reply = mock(ReplyMessageResp.class);
        when(reply.success()).thenReturn(true);
        when(client.im().v1().message().reply(any(ReplyMessageReq.class))).thenAnswer(i -> {
            String body = i.getArgument(0,ReplyMessageReq.class).getReplyMessageReqBody().getContent();
            if (body.contains("confirm_travel_order"))
                com.example.AppleBot.service.impl.TravelOrderServiceImpl.extractOrderNo(body).ifPresent(drafts::add);
            return reply;
        });
        when(client.cardkit().v1().cardElement().content(any()).success()).thenReturn(true);
        when(client.cardkit().v1().card().settings(any()).success()).thenReturn(true);
        when(client.cardkit().v1().cardElement().delete(any()).success()).thenReturn(true);
        return client;
    }

    private void card(JsonNode step) throws Exception {
        var value = new HashMap<String,Object>();
        value.put("action",step.required("action").asText());
        value.put("interactionId",step.path("interaction_id").asText());
        value.put("orderNo",step.path("order_no").asText());
        var action = new CallBackAction();
        action.setValue(value);
        var form = new HashMap<String,Object>();
        if (step.has("feedback")) form.put("feedback",step.get("feedback").asText());
        var answer = step.path("answer");
        if (answer.isObject()) answer.fields().forEachRemaining(e -> form.put(e.getKey(),e.getValue().asText()));
        else if (!answer.isMissingNode()) form.put("answer",answer.asText());
        action.setFormValue(form);
        var operator = new CallBackOperator();
        operator.setOpenId(step.path("actor").asText(user));
        var context = new CallBackContext();
        context.setOpenChatId(CHAT);
        context.setOpenMessageId("eval-message");
        var data = new P2CardActionTriggerData();
        data.setAction(action);
        data.setOperator(operator);
        data.setContext(context);
        var event = new P2CardActionTrigger();
        var header = new com.lark.oapi.event.model.Header();
        header.setEventId(step.required("id").asText());
        event.setHeader(header);
        event.setEvent(data);
        invokeMethod(channel,"onCardAction",event);
        // Same executor as the channel. Wait for the queued direct resume before snapshotting.
        callbacks.submit(() -> {}).get();
    }

    private Object apply(JsonNode step) throws Exception {
        switch (step.required("event").asText()) {
            case "init", "await_confirmation" -> {}
            case "message", "reply_text" -> invokeMethod(channel,"handleAsync",CHAT,user,
                    step.required("id").asText(),step.has("text")? step.get("text").asText() : step.required("answer").asText());
            case "barrier" -> env.dream.consolidateUserMemory(env.uid,"EVAL");
            case "evict" -> {
                String sid = env.session();
                String runtime = invokeMethod(channel,"resolveMasterRuntimeSessionId",env.uid,sid);
                states.delete(user,runtime);
                env.maps.clear();
            }
            case "card" -> {
                if (step.path("advance_seconds").asLong() >= 3600)
                    invokeMethod(channel,"deletePendingInteraction",user,CHAT);
                card(step);
            }
            default -> throw new IllegalArgumentException("Unknown step");
        }
        PendingInteraction pending = invokeMethod(channel,"loadPendingInteraction",user,CHAT);
        var result = new LinkedHashMap<String,Object>();
        result.put("state",env.snapshot());
        result.put("drafts",drafts);
        if (pending != null) result.put("pending",Map.of("interaction_id",pending.interactionId(),
                "issuer",pending.targetAgentId(),"tool",pending.toolCall().getName(),"kind",pending.kind(),
                "args",pending.toolCall().getInput()));
        return result;
    }

    @Override public void close() throws Exception {
        callbacks.shutdownNow();
        gateway.stop();
        env.close();
    }

    // Explicit model doubles for the offline plumbing check only. Never used in a scored run.
    private static Model model(String name, JsonNode step) {
        if ("--offline".equals(name)) return new Model() {
            final Iterator<JsonNode> script = step.path("probe").iterator();
            public String getModelName() { return "offline-probe"; }
            public Flux<ChatResponse> stream(List<Msg> msgs,List<ToolSchema> tools,GenerateOptions options) {
                var response = ChatResponse.builder().id(UUID.randomUUID().toString());
                if (!tools.isEmpty() && script.hasNext()) {
                    var call = script.next();
                    return Flux.just(response.content(List.of(new ToolUseBlock(UUID.randomUUID().toString(),
                            call.get("name").asText(),JSON.convertValue(call.get("args"),Map.class),
                            call.get("args").toString(),null))).build());
                }
                String text = tools.isEmpty() ? "{\"intents\":[\"BOOKING\"]}" : msgs.stream()
                        .flatMap(m -> m.getContent().stream()).filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast).flatMap(t -> t.getOutput().stream())
                        .filter(TextBlock.class::isInstance).map(TextBlock.class::cast).map(TextBlock::getText)
                        .reduce((a,b) -> b).orElse("你好，我可以协助差旅申请、规划和预订。");
                return Flux.just(response.content(List.of(TextBlock.builder().text(text).build())).build());
            }
        };
        return DashScopeChatModel.builder().modelName(name).apiKey(Objects.requireNonNull(System.getenv("APPLEBOT_AGENT_KEY")))
                .enableThinking(false).stream(true).build();
    }

    public static void main(String[] args) throws Exception {
        PrintStream replies = System.out;
        System.setOut(System.err);
        Model live = "--offline".equals(args[0]) ? null : model(args[0],null);
        EvaluationController current = null;
        var reader = new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        try {
            for (String line; (line=reader.readLine())!=null;) {
                try {
                    var step = JSON.readTree(line);
                    if ("init".equals(step.path("event").asText())) {
                        if (current != null) current.close();
                        current = null;
                        Model model = live == null ? model(args[0], step) : live;
                        var env = new EvaluationEnvironment(step.required("setup"),step.required("fixtures"),model);
                        current = new EvaluationController(env,model,Path.of("trace.jsonl"));
                    }
                    replies.println(JSON.writeValueAsString(current.apply(step)));
                } catch (Exception e) {
                    e.printStackTrace(System.err);
                    replies.println(JSON.writeValueAsString(Map.of("error",e.getClass().getSimpleName()+": "+e.getMessage())));
                }
            }
        } finally {
            if (current != null) current.close();
        }
    }
}
