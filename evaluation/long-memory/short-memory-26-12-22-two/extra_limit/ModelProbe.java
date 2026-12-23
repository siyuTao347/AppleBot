package com.example.AppleBot.conversation;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import reactor.core.publisher.Flux;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static com.example.AppleBot.conversation.MemoryLimitTest.*;
import static org.mockito.Mockito.*;

/** Only synthetic messages and the stock travel prompts go to DashScope. Cache model replies, not credentials. */
class ModelProbe {
    final String name = "qwen3.8-flash";
    final ObjectMapper codec = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    final Path cache = DIR.resolve("responses.jsonl");
    final Map<String,JsonNode> saved = new HashMap<>();
    final List<Map<String,Object>> probes = new ArrayList<>();
    final List<String> path = new ArrayList<>();
    final boolean dense = Boolean.parseBoolean(System.getenv("LIMIT_DENSE"));
    int calls, tokens, online;
    String test;
    String error;
    String finalInput;

    ModelProbe() throws Exception {
        if (Files.exists(cache)) for (String line:Files.readAllLines(cache)) {
            var r = codec.readTree(line);
            saved.put(r.path("id").asText(),r);
        }
    }

    @SuppressWarnings("unchecked")
    Model adapter(boolean summary) {
        var m = mock(Model.class);
        when(m.getModelName()).thenReturn(name);
        when(m.stream(anyList(),any(),any())).thenAnswer(inv -> {
            try {
                var msg = request(inv.getArgument(0),inv.getArgument(1),summary);
                List<ContentBlock> out = new ArrayList<>();
                if (msg.path("content").isTextual() && !msg.path("content").asText().isEmpty())
                    out.add(TextBlock.builder().text(msg.path("content").asText()).build());
                for (var tool : msg.path("tool_calls")) {
                    String fn = tool.at("/function/name").asText(), args = tool.at("/function/arguments").asText();
                    path.add(fn + args);
                    out.add(new ToolUseBlock(tool.path("id").asText(),fn,codec.readValue(args,Map.class),args,null));
                }
                return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString()).content(out).build());
            } catch (Exception ex) {
                error = ex.toString();
                return Flux.error(ex);
            }
        });
        return m;
    }

    JsonNode request(List<Msg> messages, List<ToolSchema> tools, boolean summary) throws Exception {
        if (error != null) throw new IllegalStateException(error);
        List<Object> wire = new ArrayList<>();
        for (var m:messages) {
            var row = new TreeMap<String,Object>();
            row.put("role",m.getRole().name().toLowerCase(Locale.ROOT));
            row.put("content",m.getTextContent());
            var actions = new ArrayList<Object>();
            for (var block:m.getContent()) {
                if (block instanceof ToolUseBlock t) {
                    actions.add(Map.of("id",t.getId(),"type","function","function",Map.of(
                            "name",t.getName(),"arguments",codec.writeValueAsString(t.getInput()))));
                }
                if (block instanceof ToolResultBlock r) {
                    wire.add(Map.of("role","tool","tool_call_id",r.getId(),
                            "content", ((TextBlock)r.getOutput().getFirst()).getText()));
                }
            }
            if (!actions.isEmpty()) row.put("tool_calls",actions);
            if (m.getRole()!=MsgRole.TOOL) wire.add(row);
        }
        var body = new TreeMap<String,Object>();
        body.put("messages",wire);
        body.put("model",name);
        body.put("temperature",0);
        body.put("enable_thinking",false);
        body.put("max_tokens",summary?768:256);
        if (tools!=null && !tools.isEmpty()) body.put("tools",tools.stream().sorted(Comparator.comparing(ToolSchema::getName))
                .map(t -> Map.of("type","function","function",Map.of("name",t.getName(),"description",t.getDescription(),
                        "parameters",t.getParameters()))).toList());
        byte[] bytes=codec.writeValueAsBytes(body);
        if (!summary) finalInput=codec.writeValueAsString(wire);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String id=(summary?"sum-"+test:test+"-"+path.size())+"-"+hash;
        JsonNode result=saved.get(id);
        if (result==null) {
            if (!MODE.equals("live")) throw new IllegalStateException("Missing cached call "+id);
            if (++online>(dense ? 80 : 160)) throw new IllegalStateException("Request budget reached");
            result=send(id,bytes);
            Files.writeString(cache,codec.writeValueAsString(result)+"\n", StandardOpenOption.CREATE,StandardOpenOption.APPEND);
            saved.put(id,result);
        }
        calls++;
        tokens+=result.get("tokens").asInt();
        return result.get("message");
    }

    JsonNode send(String id,byte[] data) throws Exception {
        var tmp = Files.createTempFile(Path.of("."),"request-", ".json");
        try {
            Files.write(tmp,data);
            var p = new ProcessBuilder("curl","-sS","--max-time","18","-K","-","--data-binary","@"+tmp,
                    "-H","Content-Type: application/json","https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions")
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try (var input=p.getOutputStream()) {
                input.write(("header = "+codec.writeValueAsString("Authorization: Bearer "+System.getenv("DASHSCOPE_API_KEY"))+"\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
            byte[] output=p.getInputStream().readAllBytes();
            if (p.waitFor()!=0) throw new IllegalStateException("curl exit "+p.exitValue());
            var r=codec.readTree(output);
            if (!r.at("/choices/0/message").isObject())
                throw new IllegalStateException("provider error "+r.at("/error/code").asText("no choices"));
            var row=codec.createObjectNode().put("id",id).put("model",r.path("model").asText())
                    .put("tokens",r.at("/usage/total_tokens").asInt());
            row.set("message",r.at("/choices/0/message"));
            return row;
        } finally { Files.deleteIfExists(tmp); }
    }

    void check() {
        if (error!=null) throw new AssertionError(error);
    }

    void run(Map<String,Object> report) throws Exception {
        var s=new Session(500,adapter(true));
        if (s.log.size()!=0 || pair(1).a().indexOf("JJ-")<800) throw new AssertionError("bad fixture");
        var sys=prompt();
        for (int i=1;i<=DEPTHS.getLast();i++) {
            test=String.valueOf(i);
            s.append(pair(i),true);
            check();
            if (!DEPTHS.contains(i) && !(dense && i<=60)) continue;
            for (int trial=1;trial<=(Set.of(11,12,59,60,108,128).contains(i)?3:1);trial++) {
                test="q"+i+"-"+trial;
                path.clear();
                int start=calls, prior=tokens;
                String q="回忆前面登记的内容。首站青瓷样箱的蓝标编号、首站青瓷样箱的交接码、最近一站的运输批次号分别是什么？只输出三个完整编号，按顺序用竖线分隔，未知填问号。";
                var agent=s.agent(adapter(false),sys);
                String answer=s.ask(agent,q);
                check();
                List<String> expected=List.of("QZ-"+code(-1),"JJ-"+code(0),"PC-"+code(i));
                String[] fields=answer.strip().split("\\s*[|｜]\\s*",-1);
                var hit=java.util.stream.IntStream.range(0,3)
                        .mapToObj(k->fields.length==3 && expected.get(k).equals(fields[k])).toList();
                var inPrompt=expected.stream().map(finalInput::contains).toList();
                probes.add(Map.of("turns",i,"trial",trial,"calls",calls-start,"tokens",tokens-prior,"tools",List.copyOf(path),
                        "answer",answer,"expected",expected,"hits",hit,"inFinalInput",inPrompt));
                System.out.printf("LIMIT live %d #%d hits=%s calls=%d tokens=%d%n", i,trial,hit,calls,tokens);
            }
        }
        report.put("questionExample",pair(1).q());
        report.put("handoverCodeAtChar",pair(1).a().indexOf("JJ-")+1);
        report.put("model",name);
        report.put("calls",calls);
        report.put("tokens",tokens);
        report.put("probes",probes);
        report.put("firstSummary",s.db.queryForObject("SELECT summary FROM chat_summary_segment ORDER BY id LIMIT 1",String.class));
    }
}
