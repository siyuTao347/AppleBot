package com.example.AppleBot.conversation;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.example.AppleBot.config.*;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.enums.ChatTurnStatus;
import com.example.AppleBot.mapper.*;
import com.example.AppleBot.service.impl.ConversationServiceImpl;
import com.example.AppleBot.tools.HistoryRecallTools;
import com.example.AppleBot.tools.HistoryRecallTools.TurnHistory;
import com.example.AppleBot.tools.middleware.travelHook.*;
import com.fasterxml.jackson.databind.*;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.redisson.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Each fixture owns one empty in-memory DB, one user and one session. No Spring application or live orders. */
class MemoryLimitTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Path DIR = Path.of(System.getenv("LIMIT_DIR"));
    static final String MODE = System.getenv("LIMIT_MODE");
    static final Pattern CURSOR = Pattern.compile("before_id=(S[0-9]+)");
    static final Pattern SEG = Pattern.compile("(?m)^(S[0-9]+) [|] ");
    static final List<Integer> DEPTHS = List.of(1,2,3,4,5,6,7,8,9,10,11,12,13,15,16,24,32,48,55,56,57,58,59,60,61,64,80,96,107,108,109,128);
    final Map<String,Object> report = new LinkedHashMap<>();
    record Pair(String q, String a) {}
    static String code(int i) {
        return UUID.nameUUIDFromBytes(("差旅回放-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().substring(0,8).toUpperCase(Locale.ROOT);
    }
    static Pair pair(int i) {
        if (i == 1) {
            return new Pair("首站的青瓷样箱要托运，帮我记下蓝标编号和附页里的交接码。",
                    "青瓷样箱蓝标编号为 QZ-" + code(-1) + "。运输清单附页如下。"
                    + "箱体直立，装车前检查防震套。搬运时使用软质绑带固定，避开高温和潮湿区域。".repeat(23)
                    + "青瓷样箱交接码为 JJ-" + code(0) + "。本站运输批次号为 PC-" + code(1) + "。");
        }
        String city = List.of("杭州","重庆","成都","青岛","深圳","南京","苏州").get(i % 7);
        return new Pair("行程第" + i + "站到" + city + "，请登记现场资料和本站运输批次号。",
                "第" + i + "站由" + city + "分公司接收资料，本站运输批次号为 PC-" + code(i) + "。到站后在服务台交接。");
    }
    static String field(String key) {
        return (String) ReflectionTestUtils.getField(AgentGatewayConfig.class, key);
    }
    static String prompt() throws Exception {
        var yaml = new org.yaml.snakeyaml.Yaml();
        Map<String,Map<String,Map<String,String>>> raw = yaml.load(Files.readString(Path.of("doc/apple-prompts.yaml")));
        return raw.get("apple").get("prompts").get("master") + field("HISTORY_PROMPT")
                + AgentGatewayConfig.SUBAGENT_SECURITY_GUARD
                + "\n这是独立的历史回放，只开放历史查询工具，不操作实际订单。";
    }
    static class Session {
        final JdbcTemplate db;
        final ConversationProperties props = new ConversationProperties();
        final ConversationServiceImpl service;
        final SessionSummaryService summaries;
        final ConversationHistoryMiddleware history;
        final HistoryRecallTools tools;
        final String sid;
        final List<Pair> log = new ArrayList<>();
        final RedissonClient redis = mock(RedissonClient.class);
        Session(int maxChars, Model model) throws Exception {
            props.setSummaryMaxChars(maxChars);
            var ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            db = new JdbcTemplate(ds);
            db.execute("CREATE TABLE chat_session(session_id VARCHAR(64) PRIMARY KEY,user_id BIGINT,channel_id VARCHAR,chat_id VARCHAR,title VARCHAR,is_current BOOLEAN,running_summary VARCHAR,work_state_json VARCHAR,summary_upto_turn_id BIGINT,summary_version INT,summary_updated_at TIMESTAMP,episodic_upto_turn_id BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP)");
            db.execute("CREATE TABLE chat_turn(id BIGINT AUTO_INCREMENT PRIMARY KEY,user_id BIGINT,session_id VARCHAR(64),turn_id VARCHAR(64) UNIQUE,source_message_id VARCHAR(64),question VARCHAR,answer VARCHAR,status VARCHAR(20),created_at TIMESTAMP,updated_at TIMESTAMP)");
            db.execute("CREATE INDEX ix_turn ON chat_turn(user_id,session_id,status,id)");
            db.execute("CREATE TABLE chat_summary_segment(id BIGINT AUTO_INCREMENT PRIMARY KEY,user_id BIGINT,session_id VARCHAR(64),start_turn_id BIGINT,end_turn_id BIGINT,summary VARCHAR, UNIQUE(session_id,start_turn_id))");
            db.execute("CREATE INDEX ix_seg ON chat_summary_segment(user_id,session_id,end_turn_id)");
            var config = new MybatisConfiguration();
            config.setMapUnderscoreToCamelCase(true);
            config.addMapper(ChatSessionMapper.class);
            config.addMapper(ChatTurnMapper.class);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(ds);
            factory.setConfiguration(config);
            var sql = new SqlSessionTemplate(factory.getObject());
            var sm = sql.getMapper(ChatSessionMapper.class);
            var tm = sql.getMapper(ChatTurnMapper.class);
            service = new ConversationServiceImpl(sm,tm,props);
            sid = service.createSession(1L,"local","demo").getSessionId();
            var lock = mock(RLock.class);
            when(redis.getLock(anyString())).thenReturn(lock);
            when(lock.tryLock(anyLong(),anyLong(),any(TimeUnit.class))).thenReturn(true);
            when(lock.isHeldByCurrentThread()).thenReturn(true);
            summaries = new SessionSummaryService(sm,tm,redis,props,Runnable::run,model,null,
                    new TransactionTemplate(new DataSourceTransactionManager(ds)));
            tools = new HistoryRecallTools(sm,tm);
            history = new ConversationHistoryMiddleware(service,new InMemoryAgentStateStore(),props);
        }
        void append(Pair p, boolean compact) {
            log.add(p);
            var t = service.beginTurn(1L,sid,"m"+log.size(),p.q).orElseThrow();
            service.finishTurn(1L,sid,t.getTurnId(),p.a,ChatTurnStatus.COMPLETED);
            if (compact) summaries.tryTriggerAsyncSummary(1L,sid);
        }
        RuntimeContext ctx() {
            return RuntimeContext.builder().userId("1").sessionId("gw-"+sid)
                    .put(ChatTurnContext.class,new ChatTurnContext(1L,sid)).build();
        }
        RuntimeContext open() {
            var c = ctx();
            history.onAgent(null,c,new AgentInput(List.of(Msg.builder().role(MsgRole.USER).textContent("查询").build())),
                    in -> Flux.empty()).blockLast();
            return c;
        }
        HarnessAgent agent(Model m, String sys) {
            Toolkit kit = new Toolkit();
            kit.registerTool(tools);
            return HarnessAgent.builder().agentId("memory").name("memory").model(m).sysPrompt(sys)
                    .stateStore(new InMemoryAgentStateStore()).toolkit(kit)
                    .disableShellTool().disableFilesystemTools().disableSubagents().disableMemoryTools()
                    .disableMemoryHooks().disableTranscript().disableWorkspaceContext().disableCompaction()
                    .disableToolResultEviction().disableDynamicSkills().disableAtPathExpansion()
                    .disableDefaultWorkspaceSkills().skillsEnabled(false)
                    .middleware(new ContextBudgetMiddleware(m,props))
                    .middleware(new PromptInjectionGuardMiddleware()).middleware(history).build();
        }
        String ask(HarnessAgent agent,String q) {
            return agent.call(List.of(Msg.builder().role(MsgRole.USER).textContent(q).build()),ctx())
                    .block(Duration.ofMinutes(4)).getTextContent();
        }
    }
    static ChatResponse say(String text) {
        return ChatResponse.builder().id(UUID.randomUUID().toString())
                .content(List.of(TextBlock.builder().text(text).build())).build();
    }
    static Model fixed() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("script");
        when(model.stream(anyList(),any(),any())).thenAnswer(inv -> {
            String body = inv.<List<Msg>>getArgument(0).getLast().getTextContent();
            String label = body.contains("青瓷") ? "青瓷样箱" : "第"+body.hashCode()+"批";
            return Flux.just(say(label+"运输信息，"+"记录".repeat(250)));
        });
        return model;
    }
    @Test void benchmark() throws Exception {
        report.put("sourceSha256",System.getenv("LIMIT_SHA"));
        var config=new ConversationProperties();
        report.put("window",config.getRecentWindowTurns());
        report.put("summaryTrigger",config.getSummaryTriggerTurns());
        report.put("inputBudget",config.getMaxInputTokens());
        if (MODE.equals("offline")) offline();
        else live();
        String name = MODE.equals("offline") ? "offline" : "live";
        JSON.writerWithDefaultPrettyPrinter().writeValue(DIR.resolve(name+".json").toFile(),report);
        System.out.println("LIMIT success "+MODE);
    }
    void offline() throws Exception {
        int max = Integer.parseInt(System.getenv("LIMIT_N"));
        report.put("historyTurns",max);
        var normal = new ArrayList<Object>();
        var agentChecks = new ArrayList<Object>();
        for (int cap : new int[]{160,500}) {
            var s = new Session(cap,fixed());
            for (int n=1; n<=max; n++) {
                s.append(pair(n),true);
                if (n==max || DEPTHS.contains(n) || Set.of(204,395,396,443,444,491,492,1000,4096).contains(n)) {
                    var win = s.service.loadSessionWindow(1L,s.sid);
                    assertEquals(Math.max(0,(n-8)/4)*4,win.watermark());
                    assertEquals(n-win.watermark(),win.recentTurns().size());
                    String first=win.runningSummary()==null?"":win.runningSummary();
                    var ids=SEG.matcher(first).results().map(x->x.group(1)).toList();
                    boolean full = win.recentTurns().stream().anyMatch(r -> r.getAnswer().equals(pair(1).a));
                    assertEquals(n<12,full);
                    assertEquals(n>=12 && n<60,ids.contains("S1"));
                    normal.add(Map.of("cap",cap,"turns",n,"tail",win.recentTurns().size(),
                            "summaryThrough",win.watermark(),"firstRaw",full,"firstInDirectory",ids.contains("S1"),
                            "visibleSegments",ids.size(),"directoryChars",first.length()));
                    if (Set.of(11,12,59,60,108,395,396,443,444,491,492).contains(n))
                        agentChecks.add(probe(s,cap,n));
                }
                if (n%1000==0) System.out.println("LIMIT "+cap+" accumulated "+n);
            }
            report.put("audit"+cap,audit(s));
            s.db.execute("DROP ALL OBJECTS");
        }
        report.put("windows",normal);
        report.put("agentChecks",agentChecks);
        limits();
        hotReplay();
    }

    // The scripted model reads only visible text, follows one cursor per call and never guesses an ID.
    static Map<String,Object> probe(Session s,int cap,int n) throws Exception {
        Model m=mock(Model.class);
        when(m.getModelName()).thenReturn("cursor-reader");
        int[] counts = new int[4];
        String target="JJ-"+code(0);
        when(m.stream(anyList(),any(),any())).thenAnswer(inv -> {
            List<Msg> msgs = inv.getArgument(0);
            counts[0]++;
            if (inv.getArgument(1)==null) {
                counts[3]++;
                return Flux.just(say("先前的工具已返回目录，请继续查询。"));
            }
            String input=String.join("\n",msgs.stream().map(Msg::getTextContent).toList());
            if (input.contains(target)) return Flux.just(say(target));
            int page=input.lastIndexOf("【更早的分段目录】");
            String dir=page<0?input:input.substring(page);
            var found=Pattern.compile("(?m)^(S[0-9]+) [|] 青瓷样箱").matcher(dir);
            var cursor=CURSOR.matcher(dir);
            String tool;
            Map<String,Object> args;
            if (found.find()) {
                counts[2]++;
                tool="recall_history";
                args=Map.of("segment_ids",List.of(found.group(1)));
            } else if (cursor.find()) {
                counts[1]++;
                tool="list_history_segments";
                args=Map.of("before_id",cursor.group(1));
            } else {
                return Flux.just(say("无证据"));
            }
            return Flux.just(ChatResponse.builder().id("r"+counts[0]).content(List.of(
                    new ToolUseBlock("c"+counts[0],tool,args,JSON.writeValueAsString(args),null))).build());
        });
        var a=s.agent(m,prompt());
        String outcome=s.ask(a,"首站青瓷样箱交接码是什么？");
        boolean ok=outcome.contains(target);
        assertEquals(n<444,ok,"N="+n+" path="+Arrays.toString(counts)+" "+outcome);
        System.out.printf("LIMIT cap=%d n=%d modelCalls=%d flips=%d recall=%d found=%s%n",cap,n,counts[0],counts[1],counts[2],ok);
        return Map.of("cap",cap,"turns",n,"maxIters",a.getDelegate().getMaxIters(),"calls",counts[0],
                "compactions",counts[3],"flipsAttempted",counts[1],"recallAttempted",counts[2],"found",ok);
    }

    static Map<String,Object> audit(Session s) {
        var dbRows=s.db.query("SELECT question,answer FROM chat_turn WHERE status='COMPLETED' ORDER BY id",
                (rs,i)-> new Pair(rs.getString(1),rs.getString(2)));
        assertEquals(s.log,dbRows,"stored question/answer mismatch");
        var window=s.service.loadSessionWindow(1L,s.sid);
        RuntimeContext c=s.open();
        String page=c.get(ConversationHistoryMiddleware.RUNNING_SUMMARY_KEY);
        Set<String> ids=new LinkedHashSet<>();
        int flips=0;
        while (true) {
            var it=SEG.matcher(page);
            while (it.find()) assertTrue(ids.add(it.group(1)),"duplicate page/segment");
            var cursor=CURSOR.matcher(page);
            if (!cursor.find()) break;
            assertTrue(s.tools.listHistorySegments(c,cursor.group(1)).startsWith("已载入"));
            page=c.get(TurnHistory.class).text();
            flips++;
        }
        int count=s.db.queryForObject("SELECT COUNT(*) FROM chat_summary_segment", Integer.class);
        assertEquals(count,ids.size());
        var sorted=ids.stream().sorted(Comparator.comparingLong(id->Long.parseLong(id.substring(1)))).toList();
        int recovered=0, requests=0;
        for (int i=0;i<sorted.size();i+=2) {
            // Each pair gets a fresh per-request allowance. All IDs came from the paginated directory.
            c.put(TurnHistory.class,new TurnHistory(window.watermark()));
            var batch=sorted.subList(i,Math.min(i+2,sorted.size()));
            assertTrue(s.tools.recallHistory(c,batch).startsWith("已载入"));
            String text=c.get(TurnHistory.class).text();
            for (int j=0;j<4*batch.size();j++) {
                var row=s.log.get(recovered++);
                assertTrue(text.contains("用户："+row.q+"\n助手："+row.a+"\n"),"incomplete excerpt "+recovered);
            }
            requests++;
        }
        assertEquals(window.watermark(),recovered);
        for (var turn:window.recentTurns())
            assertEquals(s.log.get(recovered++),new Pair(turn.getQuestion(),turn.getAnswer()));
        assertEquals(s.log.size(),recovered);
        return Map.of("storedExact",dbRows.size(),"segments",count,"directoryFlips",flips,
                "separateRecallRequests",requests,"tail",window.recentTurns().size(),"retrievedExact",recovered);
    }

    // Use production serialization with a memory-backed Redisson bucket. Each turn's output is fixed.
    @SuppressWarnings("unchecked")
    void hotReplay() throws Exception {
        Session s=new Session(500,fixed());
        var store=new RedisAgentStateStore(s.redis);
        RBucket<String> bucket=mock(RBucket.class);
        RSet<String> keys=mock(RSet.class);
        var codec=org.redisson.client.codec.StringCodec.INSTANCE;
        when(s.redis.<String>getBucket(anyString(),eq(codec))).thenReturn(bucket);
        when(s.redis.<String>getSet(anyString(),eq(codec))).thenReturn(keys);
        String[] slot={null};
        when(bucket.get()).thenAnswer(inv->slot[0]);
        doAnswer(inv->{slot[0]=inv.getArgument(0);return null;}).when(bucket).set(anyString(),any(Duration.class));
        var middleware=new ConversationHistoryMiddleware(s.service,store,s.props);
        int bytes=0;
        for (int i=1;i<=501;i++) {
            Pair p=pair(i);
            var c=s.ctx();
            var q=Msg.builder().role(MsgRole.USER).textContent(p.q).build();
            middleware.onAgent(null,c,new AgentInput(List.of(q)),in->Flux.empty()).blockLast();
            var state=c.getAgentState();
            var cold=s.service.loadSessionWindow(1L,s.sid);
            assertEquals(cold.runningSummary(),c.<String>get(ConversationHistoryMiddleware.RUNNING_SUMMARY_KEY));
            var expected=cold.recentTurns().stream().flatMap(t->java.util.stream.Stream.of(t.getQuestion(),t.getAnswer())).toList();
            assertEquals(expected,state.getContext().stream().map(Msg::getTextContent).toList(),"hot tail @"+(i-1));
            if (i>500) break;
            state.contextMutable().add(q);
            state.contextMutable().add(Msg.builder().role(MsgRole.ASSISTANT).textContent(p.a).build());
            store.save("1",c.getSessionId(),"agent_state",state);
            bytes=Math.max(bytes,slot[0].getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            s.append(p,true);
        }
        report.put("hotReplay",Map.of("completedTurns",500,"hotColdEqual",500,"maxSavedStateBytes",bytes));
    }

    void limits() throws Exception {
        var s=new Session(500,fixed());
        String mark="END-"+code(-7);
        for (int i=1;i<=20;i++) {
            s.append(new Pair("问题"+i,i<=4?"长".repeat(2200)+(i==1?mark:""):"答"+i),true);
            if (i==12) {
                var at12=s.open();
                s.tools.recallHistory(at12,List.of("S1"));
                String view=at12.get(TurnHistory.class).text();
                assertTrue(view.contains("已截断") && !view.contains(mark));
            }
            if (i==11) assertTrue(s.open().getAgentState().getContext().stream().anyMatch(m->m.getTextContent().contains(mark)));
        }
        var c=s.open();
        s.tools.recallHistory(c,List.of("S1","S2"));
        String raw=c.get(TurnHistory.class).text();
        assertTrue(raw.contains("本段已截断"));
        assertFalse(raw.contains(mark));
        assertTrue(s.db.queryForObject("SELECT answer FROM chat_turn WHERE id=1",String.class).endsWith(mark));
        String third=s.tools.recallHistory(c,List.of("S3"));
        assertTrue(third.contains("最多回查两个"));
        report.put("longFirstAnswer",Map.of("firstAnswerChars",s.log.getFirst().a.length(),"lastMarkerInDb",true,
                "markerInWindowAt11",true,"markerInExcerptAfterSummary",false,"thirdSegment",third));
        var lag=new Session(500,fixed());
        for (int i=1;i<=13;i++) lag.append(pair(i),false);
        var before=lag.open();
        assertEquals(12,lag.service.loadSessionWindow(1L,lag.sid).recentTurns().size());
        String next=lag.tools.recallPendingHistory(before,null);
        assertTrue(next.contains("after_id=8"));
        String pending=before.get(TurnHistory.class).text();
        assertTrue(pending.contains("QZ-"+code(-1)));
        assertFalse(pending.contains("JJ-"+code(0)));
        lag.summaries.tryTriggerAsyncSummary(1L,lag.sid);
        var after=lag.open();
        lag.tools.recallHistory(after,List.of("S1"));
        assertTrue(after.get(TurnHistory.class).text().contains("JJ-"+code(0)));
        report.put("lagAt13",Map.of("tail",12,"blueInPending",true,"handoverInPending",false,"handoverAfterCatchup",true));
        // For a fixed three-character question find the first uniform answer length losing one character.
        int lo=1,hi=2500;
        while (hi-lo>1) {
            int mid=(lo+hi)/2;
            s.db.update("UPDATE chat_turn SET answer=? WHERE id<=4","长".repeat(mid));
            var ctx=s.open();
            s.tools.recallHistory(ctx,List.of("S1"));
            String shown=ctx.get(TurnHistory.class).text();
            if (shown.chars().filter(ch->ch=='长').count()==4L*mid) lo=mid;
            else hi=mid;
        }
        report.put("fourEqualAnswers",Map.of("questionChars",3,"maxExactAnswerChars",lo,"firstTruncatedChars",hi));
        var board=switchBoard();
        report.put("blackboard",board);
    }

    @SuppressWarnings("unchecked")
    static Map<String,Object> switchBoard() throws Exception {
        var redis=mock(RedissonClient.class);
        RMap<String,String> map=mock(RMap.class);
        Map<String,String> hash=new HashMap<>();
        when(redis.<String,String>getMap(anyString(),any(org.redisson.client.codec.Codec.class))).thenReturn(map);
        when(map.getLock(anyString())).thenReturn(mock(RLock.class));
        when(map.readAllMap()).thenAnswer(inv->Map.copyOf(hash));
        when(map.containsKey(anyString())).thenAnswer(inv->hash.containsKey(inv.getArgument(0)));
        doAnswer(inv->{hash.putAll(inv.getArgument(0));return null;}).when(map).putAll(anyMap());
        var store=new SessionWorkStateStore(redis);
        for (int i=1;i<=128;i++) store.merge("s",Map.of("order_no","TRV-"+i,"dest_city","城市"+i,"plan_no","P-"+i));
        String snap=store.peekDirtySnapshotJson("s").orElseThrow();
        hash.clear();
        assertTrue(store.hydrateIfAbsent("s",snap));
        int indexed=store.load("s").promptFields().get("other_order_nos").split(",").length;
        for (int i=1;i<=128;i++) {
            assertTrue(store.activateOrder("s","TRV-"+i));
            var order=store.load("s").activeOrder();
            assertEquals("P-"+i,order.planNo());
            assertEquals("城市"+i,order.destCity());
        }
        for (int i=1;i<=9;i++) store.merge("s",Map.of("order_no","TRV-1","booking_no","B-"+i));
        var ids=store.load("s").activeOrder().bookingNos();
        assertEquals(8,ids.size());
        assertFalse(ids.contains("B-1"));
        return Map.of("ordersRestored",128,"otherIdsShown",indexed,"afterNineBookings",ids);
    }
    void live() throws Exception { new ModelProbe().run(report); }
}
