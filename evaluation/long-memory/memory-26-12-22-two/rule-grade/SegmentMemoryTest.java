package com.example.AppleBot.conversation;

import com.example.AppleBot.config.*;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.record.*;
import com.example.AppleBot.mapper.*;
import com.example.AppleBot.service.ConversationService;
import com.example.AppleBot.tools.HistoryRecallTools;
import com.example.AppleBot.tools.middleware.travelHook.*;
import com.fasterxml.jackson.databind.*;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.*;
import io.agentscope.core.model.*;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅在 run.py 的临时 Maven 副本中运行。数据库、Redis 与固定历史由内存夹具代替。 */
class SegmentMemoryTest {
    static final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    static final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    static final Path dir = Path.of(System.getenv("BENCH_DIR"));
    static final boolean dry = System.getenv("BENCH_MODE").equals("dry");
    static final ConversationProperties cfg = new ConversationProperties();
    static final int tail = cfg.getRecentWindowTurns(), batch = cfg.getSummaryTriggerTurns() - tail;
    static String master;

    static String prompt(String name) {
        return (String) ReflectionTestUtils.getField(AgentGatewayConfig.class, name);
    }

    static List<Object> wire(List<Msg> messages) {
        var result = new ArrayList<Object>();
        for (Msg msg : messages) {
            result.add(Map.of("role",msg.getRole().name().toLowerCase(Locale.ROOT),"content",msg.getTextContent()));
        }
        return result;
    }

    static JsonNode chat(String key, List<Object> messages, List<?> tools, boolean summary) throws Exception {
        var body = new TreeMap<String,Object>();
        body.put("messages",messages);
        body.put("temperature",0);
        body.put("model","qwen3.8-flash");
        body.put("enable_thinking",false);
        body.put("max_tokens",summary ? 1536 : 256);
        if (!tools.isEmpty()) body.put("tools",tools);
        byte[] data = json.writeValueAsBytes(body);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        var file = dir.resolve(key + ".json");
        if (Files.exists(file)) {
            JsonNode cached = json.readTree(file.toFile());
            assertEquals(sha,cached.path("sha").asText(),key);
            return cached.path("message");
        }
        var row = json.createObjectNode().put("sha",sha);
        if (dry) {
            row.putObject("message").put("content","离线检查");
        } else {
            assertEquals("live", System.getenv("BENCH_MODE"),"Missing cached response " + key);
            var req = HttpRequest.newBuilder(URI.create("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"))
                    .header("Authorization","Bearer " + System.getenv("DASHSCOPE_API_KEY"))
                    .header("Content-Type","application/json").timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build();
            for (int attempt=1;attempt<=4;attempt++) {
                try {
                    long start = System.nanoTime();
                    var res = client.send(req,HttpResponse.BodyHandlers.ofString());
                    long ms = (System.nanoTime()-start)/1_000_000;
                    if (res.statusCode()==200) {
                        JsonNode out = json.readTree(res.body());
                        var usage = out.get("usage");
                        assertEquals(usage.get("total_tokens").asInt(),
                                usage.get("prompt_tokens").asInt()+usage.get("completion_tokens").asInt());
                        row.set("usage",usage);
                        row.set("message",out.at("/choices/0/message"));
                        row.put("finish",out.at("/choices/0/finish_reason").asText()).put("ms",ms)
                                .put("attempt",attempt).put("model",out.path("model").asText());
                        break;
                    }
                    if (res.statusCode()!=429 && res.statusCode()<500)
                        throw new IllegalStateException(key+" HTTP "+res.statusCode());
                } catch (java.io.IOException e) {
                    if (attempt==4) throw e;
                }
                Thread.sleep(800L << attempt);
            }
            assertTrue(row.has("usage"),key);
        }
        json.writeValue(file.toFile(),row);
        return row.get("message");
    }

    static class Session {
        final String id;
        final JsonNode data;
        final List<ChatTurn> past = new ArrayList<>();
        final List<ChatSummarySegment> segments = new ArrayList<>();
        final List<String> rolling = new ArrayList<>();
        final Toolkit kit = new Toolkit();
        final ConversationService service = mock(ConversationService.class);
        final SessionWorkStateStore store = mock(SessionWorkStateStore.class);
        final SessionWorkStateMiddleware board = new SessionWorkStateMiddleware(store);
        final Map<String,String> state = new LinkedHashMap<>();
        final MiddlewareBase history;
        final String arm;
        final List<?> schemas;

        Session(JsonNode data, String arm) {
            this.data = data;
            this.id = data.get("id").asText();
            this.arm = arm;
            history = arm.equals("B") ? new OldConversationHistoryMiddleware(service,null,cfg)
                    : new ConversationHistoryMiddleware(service,null,cfg);
            when(store.load(id)).thenAnswer(i -> SessionWorkState.fromMap(state));
            for (JsonNode r : data.get("rounds")) {
                ChatTurn t = new ChatTurn();
                t.setId(past.size()+1L);
                t.setQuestion(r.get("q").asText());
                t.setAnswer(r.get("a").asText());
                past.add(t);
            }
            if (arm.equals("D")) {
                var sessions = mock(ChatSessionMapper.class);
                var turns = mock(ChatTurnMapper.class);
                when(sessions.listSegments(eq(1L),eq(id),anyLong(),anyLong(),anyInt())).thenAnswer(i ->
                        page(i.getArgument(3),i.getArgument(4)));
                when(turns.selectSegmentTurns(eq(1L),eq(id),anyLong(),eq(8001),eq(21))).thenAnswer(i -> {
                    long key = i.getArgument(2);
                    for (int n=0;n<segments.size();n++) {
                        if (segments.get(n).id()==key) return past.subList(n*batch,(n+1)*batch);
                    }
                    return List.of();
                });
                kit.registerTool(new HistoryRecallTools(sessions,turns));
            }
            schemas = kit.getToolSchemas().stream().sorted(Comparator.comparing(ToolSchema::getName))
                    .map(t -> Map.of("type","function","function",Map.of("name",t.getName(),
                            "description",t.getDescription(),"parameters",t.getParameters()))).toList();
            assertEquals(arm.equals("D") ? 2 : 0, schemas.size());
        }

        List<ChatSummarySegment> page(long before,int count) {
            return segments.reversed().stream().filter(s -> s.id()<before).limit(count).toList();
        }

        void prepare(boolean old) throws Exception {
            var model = mock(Model.class);
            when(model.stream(anyList(),anyList(),any())).thenAnswer(inv -> {
                int turn = tail + batch * (1 + (old ? rolling.size() : segments.size()));
                var reply = chat(id+"-"+(old ? "B" : "C")+"-sum-"+turn, wire(inv.getArgument(0)), List.of(),true);
                return Flux.just(ChatResponse.builder().content(List.of(
                        TextBlock.builder().text(reply.get("content").asText()).build())).build());
            });
            Object summarizer = old ? new OldSessionSummaryService(null,null,null,cfg,Runnable::run,model,null)
                    : new SessionSummaryService(null,null,null,cfg,Runnable::run,model,null,null);
            for (int end=batch;end+tail<=past.size();end+=batch) {
                var part = past.subList(end-batch,end);
                String text = old ? ReflectionTestUtils.invokeMethod(summarizer,"callSummaryModel",
                        rolling.isEmpty() ? "" : rolling.getLast(),part)
                        : ReflectionTestUtils.invokeMethod(summarizer,"callSummaryModel",part);
                assertNotNull(text);
                if (old) rolling.add(text);
                else segments.add(new ChatSummarySegment(101L+7L*segments.size(),text));
            }
        }

        List<Object> input(RuntimeContext ctx, List<Msg> base, List<Object> actions) {
            var result = new ArrayList<Object>();
            board.onReasoning(null,ctx,new ReasoningInput(base,List.of(),null), b ->
                    history.onReasoning(null,ctx,b,h -> {
                        result.addAll(wire(h.messages()));
                        result.addAll(h.messages().indexOf(base.getLast())+1,actions);
                        return Flux.empty();
                    })).blockLast();
            return result;
        }

        void act(RuntimeContext ctx, JsonNode reply, List<Object> actions) throws Exception {
            actions.add(Map.of("role","assistant","content",reply.path("content").asText(""),
                    "tool_calls",reply.get("tool_calls")));
            var calls = new ArrayList<ToolUseBlock>();
            for (var c : reply.get("tool_calls")) {
                var f = c.get("function");
                String name = f.get("name").asText();
                // 只注册历史工具，模型臆造的其他调用由 Toolkit 拒绝，续答仍计入成本。
                String args = f.get("arguments").asText();
                calls.add(new ToolUseBlock(c.get("id").asText(),name,json.readValue(args,Map.class),args,null));
            }
            var results = kit.callTools(calls,null,null,ctx).block(Duration.ofSeconds(10));
            assertEquals(calls.size(),results.size());
            var msgs = results.stream().map(r -> Msg.builder().role(MsgRole.TOOL).content(r).build()).toList();
            new PromptInjectionGuardMiddleware().onReasoning(null,ctx,new ReasoningInput(msgs,List.of(),null), h -> {
                for (Msg m : h.messages()) {
                    var r = (ToolResultBlock)m.getContent().getFirst();
                    var text = ((TextBlock)r.getOutput().getFirst()).getText();
                    assertFalse(text.contains("【历史原文"));
                    actions.add(Map.of("role","tool","tool_call_id",r.getId(),"content",text));
                }
                return Flux.empty();
            }).blockLast();
        }

        void question(String q, int n, int number) throws Exception {
            String key = id+"-"+arm+"-ask-"+number;
            var ctx = RuntimeContext.builder().userId("1").sessionId("gw-"+id)
                    .put(ChatTurnContext.class,new ChatTurnContext(1L,id)).build();
            int count = arm.equals("A") ? 0 : Math.max(0,(n-tail)/batch);
            String summary = arm.equals("B") ? (count==0 ? "" : rolling.get(count-1))
                    : ChatSummarySegment.directory(page(Long.MAX_VALUE,ChatSummarySegment.PAGE_SIZE+1));
            when(service.loadSessionWindow(1L,id)).thenReturn(new ConversationService.SessionWindow(
                    summary, past.subList(count*batch,n)));
            var base = new ArrayList<Msg>();
            String system = master + (arm.equals("D") ? prompt("HISTORY_PROMPT") : "")
                    + AgentGatewayConfig.SUBAGENT_SECURITY_GUARD
                    + "\n本次为历史对话回放，无外部业务操作。根据已有记录在80字内回答，要求字段时严格按指定格式返回。";
            base.add(Msg.builder().role(MsgRole.SYSTEM).textContent(system).build());
            var query = Msg.builder().role(MsgRole.USER).textContent(q).build();
            history.onAgent(null,ctx,new AgentInput(List.of(query)), in -> {
                base.addAll(in.msgs());
                return Flux.empty();
            }).blockLast();
            assertEquals(2*(n-count*batch)+2,base.size());
            var actions = new ArrayList<Object>();
            var row = json.createObjectNode().put("key",key);
            for (int step=0;step<=4;step++) {
                var messages = input(ctx,base,actions);
                var reply = chat(key+"-"+step,messages,schemas,false);
                if (dry && arm.equals("D") && id.startsWith("P") && number==1 && step<2) {
                    String name = step==0 ? "list_history_segments" : "recall_history";
                    String args = step==0 ? "{\"before_id\":\"S115\"}" : "{\"segment_ids\":[\"S101\",\"S108\"]}";
                    var fake = json.createObjectNode();
                    fake.putArray("tool_calls").addObject().put("id","c"+step).putObject("function")
                            .put("name",name).put("arguments",args);
                    reply = fake;
                }
                if (reply.path("tool_calls").isEmpty()) {
                    row.put("answer",reply.path("content").asText("")).put("steps",step);
                    break;
                }
                if (step==4) {
                    row.put("answer","").put("steps",step).put("capped",true);
                    break;
                }
                act(ctx,reply,actions);
            }
            if (arm.equals("D")) {
                String text = ctx.get(HistoryRecallTools.TurnHistory.class).text();
                if (dry && id.startsWith("P") && number==1) {
                    assertTrue(text.contains("S101 |") && text.contains("【历史原文 S108】"),actions.toString()+text);
                    assertTrue(input(ctx,base,actions).toString().contains(past.get(3).getAnswer()));
                }
                row.put("paged",text.contains("【更早的分段目录】"));
                var loaded = row.putArray("loaded");
                for (var s:segments) if (text.contains("【历史原文 S"+s.id()+"】")) loaded.add(s.id());
                assertTrue(loaded.size()<=2);
            }
            json.writeValue(dir.resolve(key+".json").toFile(),row);
        }

        void replay(Session prepared) throws Exception {
            if (arm.equals("B")) rolling.addAll(prepared.rolling);
            for (int n=0;n<past.size();n++) {
                var item = data.get("rounds").get(n);
                if (id.startsWith("S")) question(item.get("q").asText(),n,n+1);
                if ((arm.equals("C") || arm.equals("D")) && n+1>=tail+batch && (n+1-tail)%batch==0)
                    segments.add(prepared.segments.get((n+1-tail)/batch-1));
                if (!arm.equals("A")) item.path("patch").fields().forEachRemaining(e ->
                        state.put(e.getKey(),e.getValue().asText()));
            }
            if (data.has("probes")) {
                int number = 0;
                for (var p:data.get("probes")) question(p.get("q").asText(),past.size(),++number);
            }
        }
    }

    @Test void benchmark() throws Exception {
        assertEquals(8,tail);
        assertEquals(4,batch);
        master = Files.readString(Path.of("master.txt"))+"\n\n"+prompt("LONG_MEMORY_PROMPT");
        List<Callable<Void>> build = new ArrayList<>(), queries = new ArrayList<>();
        for (var data:json.readTree(Path.of("cases.json").toFile())) {
            var prepared = new Session(data,"C");
            for (boolean old:new boolean[]{false,true}) build.add(() -> {
                prepared.prepare(old);
                return null;
            });
            for (String arm:List.of("A","B","C","D")) queries.add(() -> {
                new Session(data,arm).replay(prepared);
                return null;
            });
        }
        try (var pool = Executors.newFixedThreadPool(12)) {
            for (var jobs:List.of(build,queries)) {
                Collections.shuffle(jobs,new Random(20261222));
                for (var f:pool.invokeAll(jobs)) f.get();
            }
        }
    }
}
