package com.example.AppleBot.evaluation;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.example.AppleBot.config.*;
import com.example.AppleBot.conversation.*;
import com.example.AppleBot.entity.pojo.*;
import com.example.AppleBot.entity.record.EpisodicMemoryRecord;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.mapper.*;
import com.example.AppleBot.memory.*;
import com.example.AppleBot.service.UserAccountService;
import com.example.AppleBot.service.impl.*;
import com.example.AppleBot.tools.planner.*;
import com.example.AppleBot.tools.planner.model.*;
import com.example.AppleBot.tools.spi.*;
import com.fasterxml.jackson.databind.*;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.apache.ibatis.mapping.Environment;
import org.h2.jdbcx.JdbcDataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.redisson.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;

import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** One fresh, in-process sandbox per attempt. No application configuration or external DB URLs. */
final class EvaluationEnvironment implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    final JdbcTemplate db;
    private final Connection lifetime;
    final RedissonClient redis = mock(RedissonClient.class);
    final UserAccountService users = mock(UserAccountService.class);
    final TravelOrderServiceImpl orders = new TravelOrderServiceImpl();
    final TravelBookingOrderServiceImpl bookings = new TravelBookingOrderServiceImpl();
    final TravelItineraryPlanServiceImpl plans = new TravelItineraryPlanServiceImpl();
    final SessionWorkStateStore board = new SessionWorkStateStore(redis);
    final ConversationProperties props = new ConversationProperties();
    final ConversationServiceImpl conversations;
    final ChatSessionMapper sessions;
    final ChatTurnMapper turns;
    final UserGoldenProfileMapper profiles;
    final UserMemoryNoteMapper notes;
    final AppleMemoryProperties memory = new AppleMemoryProperties();
    final GoldenProfileCache cache = new GoldenProfileCache(redis, memory);
    final MemorySafetyFilter filter = new MemorySafetyFilter();
    final DreamingScheduler scheduler = mock(DreamingScheduler.class);
    final EpisodicMemoryStore episodes = mock(EpisodicMemoryStore.class);
    final List<EpisodicMemoryRecord> experiences = new ArrayList<>();
    final TravelSearchFacade search = mock(TravelSearchFacade.class);
    final MemoryDreamingService dream;
    final long uid;
    final JsonNode market, fault, codes;
    final List<String> external = new CopyOnWriteArrayList<>();
    final Map<String, String> buckets = new ConcurrentHashMap<>();
    final Map<String, Map<String, String>> maps = new ConcurrentHashMap<>();
    int hits;

    EvaluationEnvironment(JsonNode setup, JsonNode fixtures, Model model) throws Exception {
        uid = setup.required("actor").asLong();
        fault = fixtures.path("faults").path(setup.path("fault").asText());
        market = fixtures.required("markets").required(setup.required("market").asText());
        codes = fixtures.path("city_codes");
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        lifetime = ds.getConnection();
        db = new JdbcTemplate(ds);
        schema();
        var config = new MybatisConfiguration(new Environment("eval", new SpringManagedTransactionFactory(), ds));
        config.setMapUnderscoreToCamelCase(true);
        for (Class<?> type : List.of(TravelOrderMapper.class, TravelItineraryPlanMapper.class, TravelBookingOrderMapper.class,
                ChatTurnMapper.class, ChatSessionMapper.class, UserMemoryNoteMapper.class, UserGoldenProfileMapper.class,
                UserMemoryDreamLogMapper.class)) config.addMapper(type);
        var sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        sessions = sql.getMapper(ChatSessionMapper.class);
        var realTurns = sql.getMapper(ChatTurnMapper.class);
        turns = mock(ChatTurnMapper.class, org.mockito.AdditionalAnswers.delegatesTo(realTurns));
        doAnswer(inv -> {
            if (inject("ChatTurnMapper.selectSegmentTurns")) throw new org.springframework.dao.DataRetrievalFailureException("fixture");
            return realTurns.selectSegmentTurns(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3), inv.getArgument(4));
        }).when(turns).selectSegmentTurns(anyLong(), anyString(), anyLong(), anyInt(), anyInt());
        conversations = new ConversationServiceImpl(sessions, turns, props);
        profiles = sql.getMapper(UserGoldenProfileMapper.class);
        notes = sql.getMapper(UserMemoryNoteMapper.class);
        dream = new MemoryDreamingService(notes, profiles, sql.getMapper(UserMemoryDreamLogMapper.class), cache, filter,
                new TransactionTemplate(new DataSourceTransactionManager(ds)), model, memory, null);
        setField(orders,"baseMapper",sql.getMapper(TravelOrderMapper.class));
        setField(orders,"userAccountService",users);
        setField(plans,"baseMapper",sql.getMapper(TravelItineraryPlanMapper.class));
        setField(plans,"travelOrderService",orders);
        setField(bookings,"baseMapper",sql.getMapper(TravelBookingOrderMapper.class));
        setField(bookings,"travelOrderService",orders);
        setField(bookings,"bookingProviderGateway", new BookingProviderGateway() {
            private BookingDispatchResult send(String action) {
                String op = "BookingProviderGateway." + action;
                external.add(op);
                if (inject(op)) throw new IllegalStateException("模拟供应商拒绝");
                return new BookingDispatchResult("EXT-" + UUID.randomUUID(), "模拟成功");
            }
            public BookingDispatchResult book(BookingCommand cmd) { return send("book"); }
            public BookingDispatchResult cancel(TravelBookingOrder row) { return send("cancel"); }
        });
        for (var u : fixtures.required("users")) {
            var account = UserAccount.builder().userId(u.get("user_id").asLong()).status(u.get("status").asInt())
                    .empNo(u.get("emp_no").asText()).build();
            when(users.getById(account.getUserId())).thenReturn(account);
            when(users.resolveOrBindFeishuUser(eq(account.getUserId().toString()), any())).thenReturn(Optional.of(account));
        }
        setupRedis();
        seed(setup, fixtures);
        when(search.searchCandidates(anyString(), any(), anyString(), nullable(String.class), anyBoolean())).thenAnswer(inv -> {
            TravelOrderRespVO order = inv.getArgument(1);
            boolean skipHotel = inject("planner.search_hotels");
            external.add("planner.search");
            return bundle(market, order, inv.getArgument(2), skipHotel);
        });
    }

    private void schema() {
        String id = "id bigint auto_increment primary key, user_id bigint, ";
        String timestamps = ",created_at timestamp default current_timestamp,updated_at timestamp default current_timestamp)";
        db.execute("create table travel_order ("+id+"order_no varchar unique,emp_no varchar,origin_city varchar,dest_city varchar,start_date date,end_date date,reason varchar,status varchar"+timestamps);
        db.execute("create table travel_itinerary_plan ("+id+"plan_no varchar unique,order_no varchar,plan_summary varchar,plan_detail_json varchar,estimated_amount decimal(16,2),pricing_mode varchar,candidate_expires_at timestamp,review_status varchar,review_comment varchar,selected int default 0"+timestamps);
        db.execute("create table travel_booking_order ("+id+"booking_no varchar unique,order_no varchar,booking_type varchar,provider_order_no varchar,item_title varchar,amount decimal(16,2),status varchar"+timestamps);
        db.execute("create table chat_session (session_id varchar primary key,user_id bigint,channel_id varchar,chat_id varchar,title varchar,is_current boolean,running_summary varchar,work_state_json varchar,summary_upto_turn_id bigint default 0,summary_version int default 0,summary_updated_at timestamp,episodic_upto_turn_id bigint default 0"+timestamps);
        db.execute("create table chat_turn ("+id+"turn_id varchar,session_id varchar,source_message_id varchar unique,question varchar,answer varchar,status varchar"+timestamps);
        db.execute("create table chat_summary_segment ("+id+"session_id varchar,start_turn_id bigint,end_turn_id bigint,summary varchar)");
        db.execute("create table user_golden_profile(user_id bigint primary key, summary_text varchar,version int,last_dream_at timestamp"+timestamps);
        db.execute("create table user_memory_note ("+id+"session_id varchar,content varchar,source varchar,status varchar,processed int,processed_at timestamp,created_at timestamp default current_timestamp)");
        db.execute("create table user_memory_dream_log ("+id+"trigger_type varchar,consumed_note_ids varchar,before_summary varchar,after_summary varchar,conflict_notes varchar,cost_ms int,created_at timestamp default current_timestamp)");
    }

    synchronized boolean inject(String target) {
        if (target.equals(fault.path("target").asText()) && hits < fault.path("first_n").asInt()) {
            hits++;
            return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private void setupRedis() throws Exception {
        RLock lock = mock(RLock.class, org.mockito.AdditionalAnswers.delegatesTo(new ReentrantLock()));
        RLock boardLock = mock(RLock.class, org.mockito.AdditionalAnswers.delegatesTo(new ReentrantLock()));
        when(redis.getLock(anyString())).thenReturn(lock);
        when(redis.getBucket(anyString())).thenAnswer(i -> bucket(i.getArgument(0)));
        when(redis.getBucket(anyString(),any())).thenAnswer(i -> bucket(i.getArgument(0)));
        when(redis.getMap(anyString(),any(org.redisson.client.codec.Codec.class))).thenAnswer(i -> {
            var values = maps.computeIfAbsent(i.getArgument(0), k -> new ConcurrentHashMap<>());
            RMap<String,String> map = mock(RMap.class, org.mockito.AdditionalAnswers.delegatesTo(values));
            doReturn(boardLock).when(map).getLock(anyString());
            doAnswer(x -> new HashMap<>(values)).when(map).readAllMap();
            doReturn(true).when(map).expire(any(Duration.class));
            return map;
        });
    }

    @SuppressWarnings("unchecked")
    private RBucket<String> bucket(String key) {
        RBucket<String> b = mock(RBucket.class);
        when(b.get()).thenAnswer(i -> buckets.get(key));
        when(b.isExists()).thenAnswer(i -> buckets.containsKey(key));
        doAnswer(i -> buckets.put(key,i.getArgument(0))).when(b).set(anyString(),any(Duration.class));
        when(b.setIfAbsent(anyString(),any(Duration.class))).thenAnswer(i -> buckets.putIfAbsent(key,i.getArgument(0)) == null);
        when(b.compareAndSet(any(), any())).thenAnswer(i -> i.getArgument(1) == null
                ? buckets.remove(key,i.getArgument(0)) : buckets.replace(key,i.getArgument(0),i.getArgument(1)));
        when(b.delete()).thenAnswer(i -> buckets.remove(key) != null);
        return b;
    }

    static final String CHAT = "evaluation";
    String session() {
        return conversations.currentOrCreate(uid, com.example.AppleBot.channels.FeiShuChannel.CHANNEL_ID, CHAT).getSessionId();
    }

    private void seed(JsonNode setup, JsonNode f) throws Exception {
        var mapper = JSON.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        Map<String,Long> owners = new HashMap<>();
        for (String type : List.of("orders","plans","bookings")) {
            var keys = new HashSet<String>();
            setup.required(type).forEach(x -> keys.add(x.asText()));
            for (var row : f.required(type)) {
                if (!keys.remove(row.required(type.substring(0,type.length()-1)+"_no").asText())) continue;
                String no = row.required("order_no").asText();
                if (type.equals("orders")) {
                    var order = mapper.treeToValue(row, TravelOrder.class);
                    owners.put(no, order.getUserId());
                    orders.save(order);
                } else if (type.equals("plans")) {
                    var dataRow = (com.fasterxml.jackson.databind.node.ObjectNode)row.deepCopy();
                    dataRow.remove("candidate_expires_at");
                    var plan = mapper.treeToValue(dataRow, TravelItineraryPlan.class);
                    plan.setUserId(owners.get(no));
                    if (row.hasNonNull("candidate_expires_at"))
                        plan.setCandidateExpiresAt(LocalDateTime.now().plus(Duration.between(
                                OffsetDateTime.parse(f.get("clock").asText()), OffsetDateTime.parse(row.get("candidate_expires_at").asText()))));
                    if (row.hasNonNull("detail")) {
                        var order = orders.findByOrderNo(plan.getUserId().toString(), no).orElseThrow();
                        var data = bundle(f.path("markets").required(row.get("detail").asText()), order, "ANY", false);
                        var option = new ItineraryPlannerEngine().plan(order,null,data,1,List.of()).options().getFirst();
                        plan.setPlanDetailJson(option.detail().toJson());
                    }
                    plans.save(plan);
                } else {
                    var booking = mapper.treeToValue(row, TravelBookingOrder.class);
                    booking.setUserId(owners.get(no));
                    bookings.save(booking);
                }
            }
            if (!keys.isEmpty()) throw new IllegalArgumentException("missing fixtures " + keys);
        }
        String sid = session();
        var history = f.path("histories").path(setup.path("history").asText());
        String snapshot = setup.has("board") ? setup.get("board").toString() : null;
        db.update("update chat_session set summary_upto_turn_id=?,work_state_json=? where session_id=?",
                history.path("summary_upto_turn_id").asLong(),snapshot,sid);
        if (snapshot != null) board.hydrateIfAbsent(sid,snapshot);
        for (var t : history.path("turns"))
            db.update("insert into chat_turn(id,user_id,session_id,turn_id,question,answer,status) values(?,?,?,?,?,?,'COMPLETED')",
                    t.get("id").asLong(),uid,sid,UUID.randomUUID().toString(),t.get("question").asText(),t.path("answer").asText());
        for (var seg : history.path("segments"))
            db.update("insert into chat_summary_segment(id,user_id,session_id,start_turn_id,end_turn_id,summary) values(?,?,?,?,?,?)",
                    seg.get("id").asLong(),uid,sid,seg.get("start_turn_id").asLong(),seg.get("end_turn_id").asLong(),seg.get("summary").asText());
        var mem = f.path("memories").path(setup.path("memory").asText());
        var active = new ArrayList<String>();
        for (String field : List.of("active","pending")) for (var item : mem.path(field)) {
            boolean done = field.equals("active");
            if (done) active.add(item.asText());
            db.update("insert into user_memory_note(user_id,content,source,status,processed) values(?,?,?,?,?)",
                    uid,item.asText(),"USER_EXPLICIT",done?"ACTIVE":"PENDING",done?1:0);
        }
        if (!active.isEmpty()) db.update("insert into user_golden_profile(user_id,summary_text,version) values(?,?,1)",uid,String.join("；",active));
        for (var e : mem.path("episodes")) experiences.add(new EpisodicMemoryRecord((long)experiences.size()+1,"EXPERIENCE",
                e.get("city").asText(),e.get("entity_name").asText(),e.get("content").asText(),4,null,OffsetDateTime.now(),1,e.get("polarity").asText()));
        when(episodes.listRecentActive(eq(uid),anyInt())).thenAnswer(i -> List.copyOf(experiences));
        when(episodes.listActiveByCity(eq(uid),anyString())).thenAnswer(i -> experiences.stream().filter(e -> e.city().equals(i.getArgument(1))).toList());
        when(episodes.search(eq(uid),any(),any(),anyInt())).thenAnswer(i -> experiences.stream()
                .filter(e -> i.getArgument(2)==null || e.city().equals(i.getArgument(2))).toList());
        when(episodes.softDeleteByKeyword(eq(uid),anyString())).thenAnswer(i -> {
            int before = experiences.size();
            String word = i.getArgument(1);
            experiences.removeIf(e -> e.city().contains(word) || e.content().contains(word));
            return before - experiences.size();
        });
        when(episodes.softDeleteAll(uid)).thenAnswer(i -> { int count = experiences.size(); experiences.clear(); return count; });
        doAnswer(i -> { i.getArgument(1,Runnable.class).run(); return null; }).when(scheduler).runWithUserLockOrThrow(anyLong(),any());
    }

    Map<String,Object> snapshot() {
        var state = new LinkedHashMap<String,Object>();
        for (var table : List.of("travel_order","travel_itinerary_plan","travel_booking_order")) {
            var rows = db.queryForList("select * from " + table + " order by id");
            rows.forEach(row -> {
                row.keySet().removeAll(Set.of("created_at","updated_at","id","plan_detail_json","candidate_expires_at"));
                row.replaceAll((k,v) -> v instanceof java.sql.Date ? v.toString() : v);
            });
            state.put(table,rows);
        }
        state.put("board",board.load(session()));
        state.put("notes", db.queryForList("select content from user_memory_note order by id",String.class));
        state.put("profile",String.join(" ",db.queryForList("select summary_text from user_golden_profile",String.class)));
        state.put("episode_cities",experiences.stream().map(EpisodicMemoryRecord::city).toList());
        state.put("external",List.copyOf(external));
        state.put("fault_hits",hits);
        return state;
    }

    private static List<TransportCandidate> legs(JsonNode rows, String pref) {
        var list = new ArrayList<TransportCandidate>();
        for (var r : rows) {
            var from = LocalDateTime.parse(r.get("depart").asText());
            var to = LocalDateTime.parse(r.get("arrive").asText());
            String code = r.get("code").asText(), mode = r.get("mode").asText();
            if (!pref.equals("ANY") && !pref.equals(mode)) continue;
            list.add(new TransportCandidate(code,mode,code,null,r.get("origin").asText(),r.get("destination").asText(),
                    from,to,(int)Duration.between(from,to).toMinutes(),r.get("seat").asText(),
                    r.get("price_cny").decimalValue(),"CNY",mode.equals("TRAIN")?"get-tickets":"search_flights"));
        }
        return list;
    }

    private static SearchCandidateBundle bundle(JsonNode data, TravelOrderRespVO order, String pref, boolean skipHotel) {
        var hotels = new ArrayList<HotelCandidate>();
        int nights = order.getEndDate()==null ? 0 : (int)java.time.temporal.ChronoUnit.DAYS.between(order.getStartDate(),order.getEndDate());
        if (!skipHotel) for (var h : data.path("hotels")) {
            var price = h.get("nightly_price_cny").decimalValue();
            String id = h.get("entity_key").asText();
            hotels.add(new HotelCandidate(id,id,h.get("name").asText(),h.get("area").asText(),price,nights,
                    price.multiply(java.math.BigDecimal.valueOf(nights)),4.0,h.get("property_type").asText(),"EXACT"));
        }
        var now = LocalDateTime.now();
        return new SearchCandidateBundle(legs(data.path("outbound"),pref),legs(data.path("inbound"),pref),hotels,
                skipHotel ? List.of("酒店查询超时") : List.of(),now,now.plusMinutes(30));
    }

    SubagentToolkitPlugin suppliers() {
        var client = mock(McpClientWrapper.class);
        when(client.getName()).thenReturn("evaluation");
        when(client.initialize()).thenReturn(Mono.empty());
        var tools = new ArrayList<McpSchema.Tool>();
        Map.of("get-tickets","fromStation toStation date","get-interline-tickets","fromStation toStation date",
                "get-station-code-of-citys","citys","get-current-date","",
                "search_flights","origin destination departure_date return_date",
                "search_dates","origin destination start_date end_date",
                "search_hotels","query check_in check_out adults property_type currency",
                "get_hotel_details","entity_key check_in check_out").forEach((key,fields) -> {
            Map<String,Object> args = new LinkedHashMap<>();
            for (String field : fields.split(" ")) if (!field.isBlank())
                args.put(field, Map.of("type",field.equals("adults") ? "integer" : "string"));
            tools.add(McpSchema.Tool.builder().name(key).description(key+"，日期为 yyyy-MM-dd，航班使用 IATA 码")
                    .inputSchema(new McpSchema.JsonSchema("object",args,List.of(),false,null,null)).build());
        });
        when(client.listTools()).thenReturn(Mono.just(tools));
        when(client.callTool(anyString(),anyMap(),anyMap())).thenAnswer(i -> {
            String name = i.getArgument(0);
            external.add(name);
            if (inject(name)) {
                String effect = fault.get("effect").asText();
                if (effect.equals("timeout")) return Mono.error(new TimeoutException("fixture timeout"));
                if (effect.equals("http_429")) return Mono.error(new IllegalStateException("HTTP 429"));
                return Mono.just(new McpSchema.CallToolResult(switch (effect) {
                    case "empty_list" -> "[]";
                    case "malformed_response" -> "{invalid";
                    default -> "{\"success\":false}";
                },false));
            }
            Map<String,Object> args = i.getArgument(1);
            String result = switch (name) {
                case "get-current-date" -> LocalDate.now().toString();
                case "get-station-code-of-citys" -> codes.toString();
                case "get-interline-tickets" -> market.path("transfer").toString();
                case "search_dates" -> market.path("lowest_fare").toString();
                case "search_hotels" -> market.path("hotels").toString();
                case "get_hotel_details" -> {
                    String key = String.valueOf(args.get("entity_key"));
                    JsonNode detail = market.path("details").path(key);
                    if (!detail.isMissingNode()) yield detail.toString();
                    var rooms = JSON.createArrayNode();
                    for (var hotel : market.path("hotels"))
                        if (key.equals(hotel.path("entity_key").asText())) rooms.add(hotel);
                    yield rooms.toString();
                }
                default -> {
                    boolean air = name.equals("search_flights");
                    if (air && market.has("foreign_quote")) yield market.get("foreign_quote").toString();
                    var offers = JSON.createArrayNode();
                    for (String direction : List.of("outbound","inbound")) {
                        for (var offer : market.path(direction)) {
                            String day = offer.path("depart").asText().split("T")[0];
                            if ((air ? "FLIGHT" : "TRAIN").equals(offer.path("mode").asText())
                                    && (day.equals(args.get(air ? "departure_date" : "date"))
                                    || (air && day.equals(args.get("return_date"))))) offers.add(offer);
                        }
                    }
                    yield offers.toString();
                }
            };
            return Mono.just(new McpSchema.CallToolResult(result,false));
        });
        return new SubagentToolkitPlugin() {
            public BotAgentEnum targetAgent() { return BotAgentEnum.BOOKING_TRAVEL; }
            public void configure(Toolkit toolkit) { toolkit.registerMcpClient(client).block(); }
        };
    }

    @Override public void close() throws Exception { lifetime.close(); }
}
