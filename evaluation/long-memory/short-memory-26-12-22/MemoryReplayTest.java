package com.example.AppleBot.conversation;

import com.example.AppleBot.config.*;
import com.example.AppleBot.entity.pojo.*;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.mapper.*;
import com.example.AppleBot.memory.*;
import com.example.AppleBot.tools.middleware.travelHook.SessionWorkStateMiddleware;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.*;
import reactor.core.publisher.Flux;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Runs only in the isolated Maven copy created by run.py. No Spring container or business I/O. */
class MemoryReplayTest {
    static final ObjectMapper json = new ObjectMapper();
    static final Path dir = Path.of(System.getenv("REPLAY_DIR"));
    static final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    static final String model = "qwen3.8-flash";
    static final boolean dry = "dry".equals(System.getenv("REPLAY_MODE"));
    static final boolean offline = !"live".equals(System.getenv("REPLAY_MODE"));
    static final String url = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions";
    static String master;
    static synchronized void append(String file, Object value) throws Exception {
        Files.writeString(dir.resolve(file), json.writeValueAsString(value) + "\n",
                StandardOpenOption.APPEND, StandardOpenOption.CREATE);
    }

    // Cache only a single experiment's exact requests. A and B never share responses.
    static class Run {
        final String id;
        final boolean b;
        final List<JsonNode> calls = new ArrayList<>();
        final List<ObjectNode> rows = new ArrayList<>();
        int index, turn;
        String stage;
        final Model adapter = mock(Model.class);

        Run(String id, boolean b) {
            this.id = id + (b ? "-B" : "-A");
            this.b = b;
            when(adapter.stream(anyList(), anyList(), any())).thenAnswer(inv -> {
                String text = chat(inv.getArgument(0));
                return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder().text(text).build())).build());
            });
        }

        String chat(List<Msg> messages) throws Exception {
            var wire = messages.stream().map(m -> Map.of("role",m.getRole().name().toLowerCase(Locale.ROOT),
                    "content",m.getTextContent())).toList();
            var req = new TreeMap<String,Object>();
            req.put("messages",wire.stream().map(TreeMap::new).toList());
            req.put("temperature",0);
            req.put("model",model);
            req.put("enable_thinking",false);
            req.put("max_tokens",stage.equals("main") ? 256 : 1536);
            byte[] body = json.writeValueAsBytes(req);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            if (index == calls.size()) {
                if (offline && !dry) throw new IllegalStateException("Missing response: "+id+" "+turn);
                var call = json.createObjectNode().put("id",id).put("turn",turn).put("stage",stage)
                        .put("index",index).put("sha256",hash);
                if (dry) {
                    call.put("text",stage.equals("dream") ?
                            "{\"active_note_ids\":[1],\"summary_text\":\"测试\"}" : "测试");
                } else {
                    request(body,call);
                }
                calls.add(call);
                append("calls.jsonl",call);
            }
            JsonNode call = calls.get(index++);
            assertEquals(hash,call.get("sha256").asText(),id+" input drift at "+turn);
            assertEquals(turn,call.get("turn").asInt());
            assertEquals(stage,call.get("stage").asText());
            return call.get("text").asText();
        }

        void request(byte[] body, ObjectNode call) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                    .header("Authorization","Bearer "+System.getenv("DASHSCOPE_API_KEY"))
                    .header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            for (int i=0;i<4;i++) {
                long t = System.nanoTime();
                try {
                    var res = client.send(request,HttpResponse.BodyHandlers.ofString(UTF_8));
                    int status = res.statusCode();
                    if (status == 200) {
                        var out = json.readTree(res.body());
                        var choice = out.at("/choices/0");
                        var usage = out.path("usage");
                        assertTrue(usage.has("prompt_tokens") && usage.has("completion_tokens"));
                        assertEquals(usage.path("total_tokens").asInt(),
                                usage.get("prompt_tokens").asInt()+usage.get("completion_tokens").asInt());
                        assertTrue(choice.at("/message/content").isTextual());
                        call.put("text",choice.at("/message/content").asText())
                                .put("finish",choice.path("finish_reason").asText())
                                .put("input",usage.get("prompt_tokens").asInt())
                                .put("output",usage.get("completion_tokens").asInt())
                                .put("cached",usage.at("/prompt_tokens_details/cached_tokens").asInt())
                                .put("ms",(System.nanoTime()-t)/1_000_000)
                                .put("at",Instant.now().toString()).put("attempts",i+1);
                        return;
                    }
                    if (status!=429 && status<500) throw new IllegalStateException("HTTP "+status);
                    append("errors.jsonl",List.of(id,turn,index,status));
                } catch (java.io.IOException e) {
                    append("errors.jsonl",List.of(id,turn,index,e.getClass().getSimpleName()));
                }
                Thread.sleep(1500L << i);
            }
            throw new IllegalStateException("Transport failed: "+id+" "+turn);
        }

        void longMemory(JsonNode rounds) throws Exception {
            var notes = new LinkedHashMap<Long,UserMemoryNote>();
            var nm = mock(UserMemoryNoteMapper.class);
            var pm = mock(UserGoldenProfileMapper.class);
            when(nm.selectUnprocessedByUserId(1L,50)).thenAnswer(i -> notes.values().stream()
                    .filter(n -> n.getStatus().equals("PENDING")).limit(50).toList());
            when(nm.selectActiveByUserId(1L,50)).thenAnswer(i -> notes.values().stream()
                    .filter(n -> n.getStatus().equals("ACTIVE")).limit(50).toList());
            org.mockito.stubbing.Answer<Integer> update = i -> {
                notes.get((Long)i.getArgument(0)).setStatus(i.getArgument(1));
                return 1;
            };
            when(nm.markProcessed(anyLong(),anyString(),any())).thenAnswer(update);
            when(nm.updateProcessedStatus(anyLong(),anyString())).thenAnswer(update);
            var profile = UserGoldenProfile.builder().userId(1L).version(1).summaryText("").build();
            when(pm.selectById(1L)).thenReturn(profile);
            when(pm.updateSummaryWithVersion(eq(1L),anyString(),anyInt(),any())).thenAnswer(i -> {
                assertEquals(profile.getVersion(),(Integer)i.getArgument(2));
                profile.setSummaryText(i.getArgument(1));
                profile.setVersion(profile.getVersion()+1);
                return 1;
            });
            var tx = new TransactionTemplate() {
                @Override public <T> T execute(TransactionCallback<T> f) {
                    return f.doInTransaction(new SimpleTransactionStatus());
                }
            };
            var logs = mock(UserMemoryDreamLogMapper.class);
            var cache = mock(GoldenProfileCache.class);
            var filter = new MemorySafetyFilter();
            var cfg = new AppleMemoryProperties();
            var old = new OldMemoryDreamingService(nm,pm,logs,cache,filter,tx,adapter,cfg,null);
            var current = new MemoryDreamingService(nm,pm,logs,cache,filter,tx,adapter,cfg,null);
            stage = "dream";
            for (var step : rounds) {
                turn++;
                for (var item : step.get("notes")) {
                    long key = notes.size()+1;
                    notes.put(key,UserMemoryNote.builder().id(key).userId(1L).status("PENDING")
                            .content(item.get(1).asText()).source(item.get(0).asText())
                            .createdAt(LocalDateTime.of(2026,8,1,9,0).plusDays(4L*(turn-1)).plusMinutes(key)).build());
                }
                int before = index;
                if (b) current.consolidateUserMemory(1L,"REPLAY");
                else old.consolidateUserMemory(1L,"REPLAY");
                assertTrue(nm.selectUnprocessedByUserId(1L,50).isEmpty());
                var row = json.createObjectNode().put("id",id).put("turn",turn)
                        .put("summary",profile.getSummaryText()).put("calls",index-before);
                if (b) row.set("active_ids",json.valueToTree(nm.selectActiveByUserId(1L,50).stream()
                        .map(UserMemoryNote::getId).toList()));
                rows.add(row);
            }
        }

        void shortMemory(JsonNode rounds) throws Exception {
            var cfg = new ConversationProperties();
            var summarizer = new SessionSummaryService(null,null,null,cfg,Runnable::run,adapter,null);
            var history = new ConversationHistoryMiddleware(null,null,cfg);
            var store = mock(SessionWorkStateStore.class);
            var board = new SessionWorkStateMiddleware(store);
            var state = new LinkedHashMap<String,String>();
            when(store.load(id)).thenAnswer(i -> SessionWorkState.fromMap(state));
            var past = new ArrayList<ChatTurn>();
            String summary = "";
            int watermark = 0;
            for (var step : rounds) {
                turn++;
                var messages = new ArrayList<Msg>();
                messages.add(Msg.builder().role(MsgRole.SYSTEM).textContent(master).build());
                for (var t:past) {
                    messages.add(Msg.builder().role(MsgRole.USER).textContent(t.getQuestion()).build());
                    messages.add(Msg.builder().role(MsgRole.ASSISTANT).textContent(t.getAnswer()).build());
                }
                if (b) ConversationHistoryMiddleware.trimContextByUserTurns(messages,
                        Math.max(cfg.getRecentWindowTurns(),past.size()-watermark));
                if (messages.getFirst().getRole()!=MsgRole.SYSTEM)
                    messages.addFirst(Msg.builder().role(MsgRole.SYSTEM).textContent(master).build());
                messages.add(Msg.builder().role(MsgRole.USER).textContent(step.get("q").asText()).build());
                var full = new ArrayList<Msg>();
                if (b) {
                    var ctx = RuntimeContext.builder().userId("1").sessionId(id)
                            .put(ChatTurnContext.class,new ChatTurnContext(1L,id)).build();
                    ctx.put(ConversationHistoryMiddleware.RUNNING_SUMMARY_KEY, summary);
                    history.onReasoning(null,ctx,new ReasoningInput(messages,List.of(),null),
                            h -> board.onReasoning(null,ctx,h, w -> {
                                full.addAll(w.messages());
                                return Flux.empty();
                            })).blockLast();
                } else full.addAll(messages);
                assertEquals(MsgRole.SYSTEM,full.getFirst().getRole());
                var row=json.createObjectNode().put("id",id).put("turn",turn)
                        .put("past_turns",past.size()-watermark).put("watermark",watermark);
                stage = "main";
                row.put("reply",chat(full));
                var t=new ChatTurn();
                t.setQuestion(step.get("q").asText());
                t.setAnswer(step.get("a").asText());
                past.add(t);
                step.path("patch").fields().forEachRemaining(e -> state.put(e.getKey(),e.getValue().asText()));
                if (b && past.size()-watermark>=cfg.getSummaryTriggerTurns()) {
                    int end = past.size()-cfg.getRecentWindowTurns();
                    stage = "summary";
                    summary = ReflectionTestUtils.invokeMethod(summarizer,"callSummaryModel",
                            summary,List.copyOf(past.subList(watermark,end)));
                    assertNotNull(summary);
                    row.put("new_summary",summary);
                    watermark=end;
                }
                rows.add(row);
            }
        }
    }

    @Test void replay() throws Exception {
        master = Files.readString(dir.resolve("master.txt")) + "\n\n"
                + (String)ReflectionTestUtils.getField(AgentGatewayConfig.class,"LONG_MEMORY_PROMPT")
                + AgentGatewayConfig.SUBAGENT_SECURITY_GUARD
                + "\n本次为历史对话回放，不调用外部工具。根据已有记录在80字内回答，要求字段时严格按指定格式返回。";
        var jobs = new LinkedHashMap<String,Run>();
        var cases = new LinkedHashMap<String,JsonNode>();
        for (String line:Files.readAllLines(dir.resolve("cases.jsonl"))) {
            JsonNode c=json.readTree(line);
            String id=c.get("id").asText();
            cases.put(id,c.get("rounds"));
            for (boolean b:new boolean[]{false,true}) {
                var run = new Run(id,b);
                jobs.put(run.id,run);
            }
        }
        var log=dir.resolve("calls.jsonl");
        if (Files.exists(log)) for (String line:Files.readAllLines(log)) {
            var c=json.readTree(line);
            var r=jobs.get(c.get("id").asText());
            assertEquals(r.calls.size(),c.get("index").asInt());
            r.calls.add(c);
        }
        var order = new ArrayList<>(jobs.values());
        Collections.shuffle(order,new Random(20261222));
        var results = new ArrayList<Future<?>>();
        try(var pool=Executors.newFixedThreadPool(12)) {
            for (var r:order) results.add(pool.submit(() -> {
                JsonNode rounds=cases.get(r.id.split("-")[0]);
                if (r.id.startsWith("L")) r.longMemory(rounds);
                else r.shortMemory(rounds);
                assertEquals(r.index,r.calls.size());
                return null;
            }));
            for (var f:results) f.get();
        }
        var lines = new ArrayList<String>();
        for (var job:jobs.values()) for (var r:job.rows) lines.add(json.writeValueAsString(r));
        Files.write(dir.resolve("rounds.jsonl"), lines);
    }
}
