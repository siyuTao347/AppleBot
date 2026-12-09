# gogo-agent 长期记忆系统架构设计文档

> **架构基线**：AgentScope Java 2.0 · Spring Boot 3 (WebFlux/Reactor) · PostgreSQL (`pgvector`) · Redis/Redisson
> **核心思想**：融合 Anthropic「四层记忆架构 + Dreaming 离线整理」与 `gogo-agent`「高并发低延迟缓存链路」

---

## 1. 设计背景与架构目标

### 1.1 原架构痛点回顾

原版 `gogo-agent` 采用 **AgentScope `AGENT_CONTROL` + Redis + 阿里百炼托管记忆库**，落地快但在长期演进中存在三类瓶颈：

1. **缓存粒度与语义检索冲突**：Redis 缓存 Key 仅为 `ltm:travel-pref:{userId}`，忽略了 `retrieve(Msg msg)` 的查询语义。若后端按查询词返回局部片段，易引发跨维度偏好错乱。
2. **长期偏好冲突与噪音堆积**：用户偏好会随时间变化（如从“只坐高铁”变为“优先飞东航”），缺乏显式的离线冲突仲裁与时间衰减机制，完全依赖云端黑盒处理。
3. **云端成本与调试黑盒**：百炼记忆库按次计费且受公网抖动影响；出现异常召回时难以追踪原始记忆来源，且前端设置页需额外调用 `qwen-flash` 反解析自然语言。

### 1.2 核心设计目标

* **在线极速读写**：读路径 P99 耗时控制在 **5ms 以内**（命中 Redis 黄金画像）；写路径采用只追加（Append-Only）策略，不阻塞主对话流程，且写入阶段不调用 Embedding 模型。
* **跨会话精准演进**：引入后台 **Dreaming（离线做梦）** 服务，基于时间戳和来源权重自动完成冲突覆盖、归纳去重与噪音剔除。
* **完全白盒可控**：使用自建 PostgreSQL（`pgvector`）替代托管记忆库，实现“关系型黄金画像 + 向量碎片笔记 + 做梦审计日志”一库统一存储。
* **框架无侵入兼容**：严格遵循 AgentScope Java 2.0 的 `LongTermMemory` 响应式接口规范，业务侧 `ReActAgent` 与工具调用协议零感知切换。

---

## 2. 总体架构与数据流

### 2.1 系统分层架构图

```mermaid
flowchart TB
    subgraph ClientLayer["接入层与业务入口"]
        ChatUI["对话入口 (行程规划)"]
        PrefUI["设置页 (/api/preferences)"]
    end

    subgraph AgentLayer["AgentScope Java 2.0 编排层"]
        ReAct["ItineraryPlanAgent (ReActAgent)"]
        Tools["框架自动注册工具<br/>record_to_memory / retrieve_from_memory"]
        LTM["PgVectorTravelLongTermMemory<br/>(implements LongTermMemory)"]
        ReAct --> Tools --> LTM
    end

    subgraph FastStorage["高速缓存与调度层 (Redis / Redisson)"]
        GoldenCache[("黄金画像缓存<br/>ltm:golden-profile:{userId}")]
        DebounceQ[("防抖延迟队列<br/>ltm:dream:queue")]
        DistLock[("用户级分布式锁<br/>ltm:dream:lock:{userId}")]
    end

    subgraph PersistentStorage["持久化与向量层 (PostgreSQL + pgvector)"]
        NotesTbl[("Layer 2: 碎片笔记表<br/>user_memory_notes (vector)")]
        ProfileTbl[("Layer 4: 黄金画像表<br/>user_golden_profile (JSONB)")]
        AuditTbl[("审计回滚表<br/>user_memory_dream_logs")]
    end

    subgraph DreamEngine["Layer 3: 离线做梦引擎 (Async Worker)"]
        Scheduler["DreamingScheduler"]
        DreamSvc["MemoryDreamingService"]
        LLM["轻量推理模型 (qwen-flash)"]
        Embed["向量模型 (text-embedding-v3)"]
        Scheduler --> DreamSvc
        DreamSvc --> LLM
        DreamSvc --> Embed
    end

    ChatUI --> ReAct
    PrefUI -->|"显式配置 (最高权重)"| DreamSvc
    PrefUI -->|"直接读取 structured_json"| ProfileTbl

    LTM -->|"1. Fast Path 读画像"| GoldenCache
    LTM -->|"2. Deep Path 语义兜底"| NotesTbl
    LTM -->|"3. Append-Only 写笔记"| NotesTbl
    LTM -->|"4. 预约防抖做梦"| DebounceQ

    DebounceQ --> Scheduler
    DreamSvc -.->|"加锁防并发"| DistLock
    DreamSvc -->|"拉取未消化笔记 & 回填向量"| NotesTbl
    DreamSvc -->|"读写与版本更新"| ProfileTbl
    DreamSvc -->|"刷新热缓存"| GoldenCache
    DreamSvc -->|"写入变更 Diff"| AuditTbl

```

### 2.2 四层记忆架构映射

| 记忆层级 | 对应概念 | 存储载体 | 写入方式 | 核心职责与约束 |
| --- | --- | --- | --- | --- |
| **Layer 1** | **原始会话流** (Transcripts) | AgentScope 短期 `Memory` / 会话表 | 每轮对话追加 | 保留单次会话完整上下文，供排查与追溯 |
| **Layer 2** | **碎片笔记** (Memory Notes) | PostgreSQL `user_memory_notes` (`pgvector`) | **只追加 (Append-Only)** | 存放 Agent 记录的带时间戳偏好事实；写入不覆盖旧记录，彻底规避并发写冲突 |
| **Layer 3** | **离线做梦机** (Dreaming) | `MemoryDreamingService` (后台 Worker) | 防抖异步触发 / 设置页同步触发 | 消费 `processed = false` 的增量笔记，结合旧画像执行冲突仲裁、去重与向量回填 |
| **Layer 4** | **黄金画像** (Injected Context) | Redis + PostgreSQL `user_golden_profile` | Dreaming 原子覆盖更新 | 精简的高信噪比全量画像（严格控制在 300 至 500 Token 以内），同时输出自然语言摘要与前端表单 JSON |

### 2.3 核心链路时序图

#### 链路 A：在线读写与防抖触发

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant Agent as ReActAgent (AgentScope 2.0)
    participant LTM as PgVectorTravelLongTermMemory
    participant Redis as Redis (缓存/延迟队列)
    participant PG as PostgreSQL (pgvector)

    Note over User, PG: 读链路：制定方案前召回偏好
    User->>Agent: "帮我规划下周去成都出差"
    Agent->>LTM: retrieve_from_memory("差旅偏好")
    LTM->>Redis: GET ltm:golden-profile:{userId}
    alt 缓存命中 (Fast Path)
        Redis-->>LTM: 返回精简黄金画像摘要 (1~2ms)
    else 缓存未命中
        LTM->>PG: SELECT summary_text FROM user_golden_profile
        PG-->>LTM: 返回持久化的黄金画像
        LTM->>Redis: SET 缓存 (TTL 30min)
    end
    LTM-->>Agent: 返回完整差旅偏好摘要

    Note over User, PG: 写链路：用户表达新偏好
    User->>Agent: "以后出差不坐红眼航班了，酒店要带健身房"
    Agent->>LTM: record_to_memory("避开红眼航班；酒店需要健身房")
    LTM->>PG: INSERT INTO user_memory_notes (processed=false, embedding=NULL)
    PG-->>LTM: 写入成功 (5ms)
    LTM->>Redis: 预约防抖做梦 (静默 5 分钟后执行，重置计时器)
    LTM-->>Agent: Mono.empty() (立即返回，不阻塞回复)

```

#### 链路 B：离线做梦（Dreaming）冲突消解与更新

```mermaid
sequenceDiagram
    autonumber
    participant Sched as DreamingScheduler
    participant Lock as Redis 分布式锁
    participant Dream as MemoryDreamingService
    participant PG as PostgreSQL (pgvector)
    participant LLM as qwen-flash / Embedding
    participant Redis as Redis 黄金画像缓存

    Sched->>Lock: 尝试获取 ltm:dream:lock:{userId}
    Lock-->>Sched: 加锁成功
    Sched->>Dream: executeDream(userId)
    Dream->>PG: 查询 user_golden_profile (旧画像 + version)
    Dream->>PG: 查询 user_memory_notes (WHERE processed = false ORDER BY created_at ASC)
    alt 无待处理笔记
        Dream-->>Sched: 直接退出并释放锁
    else 存在增量笔记
        Dream->>LLM: 传入旧画像 + 增量笔记 (带时间戳与来源权重)
        LLM-->>Dream: 返回新摘要 + 新 structured_json + 废弃笔记ID + 冲突说明
        Dream->>LLM: 对保留的有效笔记批量调用 text-embedding-v3
        LLM-->>Dream: 返回 1024 维向量
        rect rgb(240, 248, 255)
            Note over Dream, PG: 数据库本地事务
            Dream->>PG: UPDATE user_golden_profile SET ... version = version + 1 (乐观锁)
            Dream->>PG: UPDATE user_memory_notes SET processed = true, embedding = ?, status = ?
            Dream->>PG: INSERT INTO user_memory_dream_logs (审计 Diff)
        end
        Dream->>Redis: SET ltm:golden-profile:{userId} (主动刷新热缓存)
    end
    Dream->>Lock: 释放分布式锁

```

---

## 3. 存储层与数据模型设计

### 3.1 PostgreSQL (`pgvector`) DDL 设计

```sql
-- 启用 pgvector 扩展
CREATE EXTENSION IF NOT EXISTS vector;

-- ==========================================================
-- Layer 2: 碎片笔记表 (Append-Only，承载在线写入与深度语义检索)
-- ==========================================================
CREATE TABLE user_memory_notes (
    id              BIGSERIAL PRIMARY KEY,
    user_id         VARCHAR(64) NOT NULL,
    session_id      VARCHAR(64),                           -- 关联来源会话，便于溯源
    content         TEXT NOT NULL,                         -- Agent 提取的自然语言偏好事实
    source          VARCHAR(32) NOT NULL DEFAULT 'AGENT_CHAT',
                                                           -- AGENT_CHAT(对话隐式) / USER_EXPLICIT(设置页显式)
    status          VARCHAR(16) NOT NULL DEFAULT 'PENDING',
                                                           -- PENDING(待做梦) / ACTIVE(已整合且有效) / SUPERSEDED(已被新偏好覆盖) / NOISE(一次性噪音)
    embedding       vector(1024),                          -- Dreaming 阶段异步回填 text-embedding-v3 向量
    processed       BOOLEAN NOT NULL DEFAULT FALSE,        -- 增量做梦消费标记
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    processed_at    TIMESTAMPTZ
);

-- 增量做梦查询核心索引（仅扫描未消费记录，极轻量）
CREATE INDEX idx_notes_user_unprocessed
    ON user_memory_notes (user_id, created_at ASC)
    WHERE processed = FALSE;

-- Deep Path 深度语义检索索引（仅对有效且已向量化的记录建 HNSW 索引）
CREATE INDEX idx_notes_embedding_hnsw
    ON user_memory_notes
    USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64)
    WHERE status = 'ACTIVE' AND embedding IS NOT NULL;


-- ==========================================================
-- Layer 4: 黄金用户画像表 (核心注入上下文 + 前端设置页直连源)
-- ==========================================================
CREATE TABLE user_golden_profile (
    user_id         VARCHAR(64) PRIMARY KEY,
    summary_text    TEXT NOT NULL DEFAULT '',              -- 供 Agent 注入的精简摘要（严控 300~500 Token）
    structured_json JSONB NOT NULL DEFAULT '{}'::jsonb,    -- 供 /api/preferences 直接渲染的表单结构化数据
    version         INT NOT NULL DEFAULT 1,                -- 乐观锁版本号，防止并发覆盖
    last_dream_at   TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- ==========================================================
-- 审计与回滚日志表 (白盒可观测性保障)
-- ==========================================================
CREATE TABLE user_memory_dream_logs (
    id                  BIGSERIAL PRIMARY KEY,
    user_id             VARCHAR(64) NOT NULL,
    trigger_type        VARCHAR(32) NOT NULL,              -- DEBOUNCE_ASYNC / EXPLICIT_SYNC / MANUAL_REBUILD
    consumed_note_ids   BIGINT[] NOT NULL,                 -- 本次消化的笔记 ID 集合
    before_summary      TEXT,                              -- 做梦前摘要快照
    after_summary       TEXT,                              -- 做梦后摘要快照
    conflict_notes      JSONB,                             -- LLM 输出的冲突仲裁理由记录
    token_usage         INT DEFAULT 0,
    cost_ms             INT DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_dream_logs_user_time
    ON user_memory_dream_logs (user_id, created_at DESC);

```

### 3.2 Redis Key 规范

| Key 模式 | 数据结构 | TTL | 用途说明 |
| --- | --- | --- | --- |
| `ltm:golden-profile:{userId}` | String | 30 分钟 (1800s) | 缓存 Layer 4 `summary_text`；Dreaming 完成后主动覆写刷新，避免缓存击穿 |
| `ltm:dream:debounce:zset` | ZSet | 持久化 | 防抖任务队列：`member = userId`，`score = 计划执行时间戳(ms)`；重复写入直接覆盖 `score` 实现防抖推迟 |
| `ltm:dream:lock:{userId}` | String (Redisson Lock) | 60 秒 (看门狗自动续期) | 防止同一用户并发触发多次做梦导致重复消费与 Token 浪费 |

---

## 4. AgentScope Java 2.0 核心模块设计与代码实现

### 4.1 项目包结构规划

```text
com.gogo.agent.memory
├── config
│   ├── MemoryProperties.java               # 防抖窗口、缓存TTL、Token上限、模型配置
│   └── TravelMemoryFactory.java            # 按 userId 组装 LongTermMemory 实例
├── agentscope
│   └── PgVectorTravelLongTermMemory.java   # 实现 AgentScope LongTermMemory 接口
├── cache
│   └── GoldenProfileCache.java             # Redis 黄金画像缓存封装
├── dreaming
│   ├── DreamingScheduler.java              # Redis ZSet 防抖调度器与扫描线程
│   ├── MemoryDreamingService.java          # Dreaming 核心执行引擎（仲裁+向量化+双写）
│   ├── DreamPromptBuilder.java             # Dreaming 提示词与输出 Schema 组装
│   └── DreamResultDTO.java                 # LLM 结构化返回映射
├── repository
│   ├── MemoryNoteRepository.java           # Layer 2 碎片表 CRUD 与 pgvector 余弦检索
│   ├── GoldenProfileRepository.java        # Layer 4 黄金画像读写（含乐观锁）
│   └── DreamLogRepository.java             # 做梦审计日志持久化
└── controller
    └── PreferenceController.java           # /api/preferences 显式设置双通道入口

```

### 4.2 AgentScope Java 2.0 装配策略

在 AgentScope Java 2.0 中，`ReActAgent` 通过 `LongTermMemoryMode` 控制长期记忆行为：

* `AGENT_CONTROL`：框架自动注册 `record_to_memory` 和 `retrieve_from_memory` 工具，由 LLM 自主决策读写时机。
* `STATIC_CONTROL`：框架在每轮自动静态调用 `retrieve` 注入上下文、自动调用 `record` 持久化。
* `BOTH`：结合静态注入与工具调用。

**架构选型结论**：在融合黄金画像后，推荐 **保留 `AGENT_CONTROL` 模式**（或在规划型 Agent 上使用 `BOTH`：启动时低成本静态注入黄金画像，对话中仍由 Agent 自主调用 `record_to_memory` 提炼偏好，避免把闲聊原文灌入 Layer 2）。以下保持与现有 `gogo-agent` 兼容的 `AGENT_CONTROL` 装配方式：

```java
@Service
@RequiredArgsConstructor
public class ItineraryAgentFactory {

    private final ChatModel mainChatModel;
    private final TravelMemoryFactory memoryFactory;
    private final Toolkit travelToolkit;

    public ReActAgent createAgent(String userId, Memory shortTermMemory) {
        LongTermMemory longTermMemory = memoryFactory.createForUser(userId);

        return ReActAgent.builder()
                .name("ItineraryPlanAgent")
                .sysPrompt(TravelPrompts.ITINERARY_SYSTEM_PROMPT)
                .model(mainChatModel)
                .toolkit(travelToolkit)
                .memory(shortTermMemory)                                  // Layer 1: 短期会话记忆
                .longTermMemory(longTermMemory)                           // Layer 2+4: pgvector + Redis 黄金画像
                .longTermMemoryMode(LongTermMemoryMode.AGENT_CONTROL)     // 自动注册 record/retrieve 工具
                .maxIters(10)
                .build();
    }
}

```

### 4.3 `PgVectorTravelLongTermMemory` 核心实现

核心改进在于 **读路径双路由（Fast Path + Deep Path）** 与 **写路径非阻塞追加 + 防抖预约**。

```java
@Slf4j
@RequiredArgsConstructor
public class PgVectorTravelLongTermMemory implements LongTermMemory {

    private final String userId;
    private final String sessionId;
    private final GoldenProfileCache goldenCache;
    private final GoldenProfileRepository profileRepo;
    private final MemoryNoteRepository noteRepo;
    private final EmbeddingClient embeddingClient;      // 仅 Deep Path 按需调用
    private final DreamingScheduler dreamingScheduler;
    private final PiiSanitizer piiSanitizer;            // 敏感信息脱敏拦截器

    // 触发深度语义检索的关键词启发式规则（也可扩展为轻量意图判断）
    private static final Pattern DEEP_QUERY_PATTERN =
            Pattern.compile("(上次|去年|之前住过|哪家|历史|详细记录|具体名字)");

    /**
     * 写路径：Append-Only 写入 Layer 2 碎片表 + 预约延迟做梦
     * 不调 Embedding，不直接删缓存，耗时控制在 10ms 以内
     */
    @Override
    public Mono<Void> record(List<Msg> msgs) {
        if (msgs == null || msgs.isEmpty()) {
            return Mono.empty();
        }
        return Mono.fromRunnable(() -> {
                    List<MemoryNoteEntity> notes = msgs.stream()
                            .map(Msg::getTextContent)
                            .filter(StringUtils::hasText)
                            .map(piiSanitizer::sanitize)          // 强制过滤身份证、手机号、银行卡等敏感信息
                            .filter(StringUtils::hasText)
                            .map(text -> MemoryNoteEntity.newChatNote(userId, sessionId, text))
                            .toList();

                    if (notes.isEmpty()) {
                        return;
                    }
                    // 1. 仅追加写入 PostgreSQL，embedding 留空等待做梦时异步回填
                    noteRepo.batchInsert(notes);

                    // 2. 预约防抖做梦（默认静默 5 分钟后执行，连续写入自动推迟计时）
                    dreamingScheduler.scheduleDebouncedDream(userId);
                })
                .subscribeOn(Schedulers.boundedElastic())
                .doOnError(e -> log.warn("[LTM-Record] userId={} 写入碎片笔记失败: {}", userId, e.getMessage()))
                .onErrorComplete() // 记忆写入失败不阻断主对话
                .then();
    }

    /**
     * 读路径：Fast Path 读黄金画像 (1~2ms) + Deep Path 按需向量检索历史细节
     */
    @Override
    public Mono<String> retrieve(Msg queryMsg) {
        String queryText = queryMsg != null ? queryMsg.getTextContent() : "";

        return Mono.fromCallable(() -> {
                    // Step 1: 优先读取全量浓缩的黄金画像（Fast Path）
                    String goldenSummary = loadGoldenSummaryWithCache();

                    // Step 2: 判断是否需要深挖特定历史细节（Deep Path）
                    if (isDeepHistoryQuery(queryText)) {
                        String detailNotes = searchRelevantHistoryNotes(queryText, 3);
                        if (StringUtils.hasText(detailNotes)) {
                            return mergeGoldenAndDetails(goldenSummary, detailNotes);
                        }
                    }
                    return goldenSummary;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .doOnError(e -> log.warn("[LTM-Retrieve] userId={} 召回异常，降级为空串: {}", userId, e.getMessage()))
                .onErrorReturn(""); // 优雅降级：记忆缺失时走中性规划逻辑
    }

    private String loadGoldenSummaryWithCache() {
        String cached = goldenCache.get(userId);
        if (StringUtils.hasText(cached)) {
            return cached;
        }
        // Redis 未命中时回查 PostgreSQL Layer 4
        String dbSummary = profileRepo.findSummaryByUserId(userId).orElse("");
        if (StringUtils.hasText(dbSummary)) {
            goldenCache.put(userId, dbSummary);
            return dbSummary;
        }
        // 冷启动兜底：用户从未做过梦，但刚写入了尚未消化的笔记
        List<String> recentPending = noteRepo.findRecentContents(userId, 5);
        if (!recentPending.isEmpty()) {
            dreamingScheduler.triggerImmediateDream(userId); // 异步触发首次初始化做梦
            return "近期记录的偏好（整理中）：" + String.join("；", recentPending);
        }
        return "";
    }

    private boolean isDeepHistoryQuery(String queryText) {
        return StringUtils.hasText(queryText) && DEEP_QUERY_PATTERN.matcher(queryText).find();
    }

    private String searchRelevantHistoryNotes(String queryText, int topK) {
        try {
            float[] queryVector = embeddingClient.embed(queryText);
            // pgvector 余弦距离检索（相似度阈值过滤 >= 0.72）
            List<MemoryNoteEntity> matched = noteRepo.searchByCosineSimilarity(userId, queryVector, 0.72, topK);
            if (matched.isEmpty()) {
                return "";
            }
            return matched.stream()
                    .map(n -> String.format("[%s] %s", n.getCreatedAt().toLocalDate(), n.getContent()))
                    .collect(Collectors.joining("\n"));
        } catch (Exception e) {
            log.warn("[LTM-DeepSearch] userId={} 向量检索降级跳过: {}", userId, e.getMessage());
            return "";
        }
    }

    private String mergeGoldenAndDetails(String golden, String details) {
        if (!StringUtils.hasText(golden)) {
            return "【相关历史记录】\n" + details;
        }
        return "【核心差旅画像】\n" + golden + "\n\n【相关历史细节】\n" + details;
    }
}

```

### 4.4 防抖调度器与分布式锁 (`DreamingScheduler`)

使用 Redis `ZSet` 实现零外部 MQ 依赖的分布式防抖延迟队列：同一用户在对话中连续触发 3 次 `record_to_memory`，每次都会覆盖其在 ZSet 中的执行时间戳，只在静默满 5 分钟后触发 1 次做梦。

```java
@Slf4j
@Component
@RequiredArgsConstructor
public class DreamingScheduler {

    private static final String DEBOUNCE_ZSET_KEY = "ltm:dream:debounce:zset";
    private static final String LOCK_KEY_PREFIX = "ltm:dream:lock:";

    private final StringRedisTemplate redisTemplate;
    private final RedissonClient redissonClient;
    private final MemoryDreamingService dreamingService;
    private final MemoryProperties properties; // debounceSeconds 默认 300s
    private final Executor dreamingExecutor;   // 独立有界线程池，不占用 WebFlux 线程

    /**
     * 预约防抖做梦：覆盖写入执行时间戳，自动推迟
     */
    public void scheduleDebouncedDream(String userId) {
        long executeAt = System.currentTimeMillis() + properties.getDebounceSeconds() * 1000L;
        redisTemplate.opsForZSet().add(DEBOUNCE_ZSET_KEY, userId, executeAt);
    }

    /**
     * 立即异步触发（用于冷启动）
     */
    public void triggerImmediateDream(String userId) {
        redisTemplate.opsForZSet().add(DEBOUNCE_ZSET_KEY, userId, System.currentTimeMillis());
    }

    /**
     * 每 10 秒轮询到期任务，分发至做梦线程池
     */
    @Scheduled(fixedDelay = 10_000L)
    public void pollDueDreamTasks() {
        long now = System.currentTimeMillis();
        Set<String> dueUsers = redisTemplate.opsForZSet()
                .rangeByScore(DEBOUNCE_ZSET_KEY, 0, now, 0, 50);
        if (dueUsers == null || dueUsers.isEmpty()) {
            return;
        }
        for (String userId : dueUsers) {
            // 先从 ZSet 移除，避免多实例重复捞取（配合后续分布式锁双重保障）
            Long removed = redisTemplate.opsForZSet().remove(DEBOUNCE_ZSET_KEY, userId);
            if (removed != null && removed > 0) {
                dreamingExecutor.execute(() -> executeWithLock(userId, "DEBOUNCE_ASYNC"));
            }
        }
    }

    /**
     * 显式同步微做梦（供 /api/preferences 设置页保存时直接调用）
     */
    public GoldenProfileEntity executeSyncMicroDream(String userId) {
        return executeWithLock(userId, "EXPLICIT_SYNC");
    }

    private GoldenProfileEntity executeWithLock(String userId, String triggerType) {
        RLock lock = redissonClient.getLock(LOCK_KEY_PREFIX + userId);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(3, 60, TimeUnit.SECONDS);
            if (!acquired) {
                log.info("[Dreaming] userId={} 正在做梦中，跳过重复触发", userId);
                return null;
            }
            return dreamingService.consolidateUserMemory(userId, triggerType);
        } catch (Exception e) {
            log.error("[Dreaming] userId={} 执行异常，1分钟后自动重试", userId, e);
            // 失败退避重试：推迟 60 秒重新放回 ZSet
            redisTemplate.opsForZSet().add(DEBOUNCE_ZSET_KEY, userId, System.currentTimeMillis() + 60_000L);
            return null;
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}

```

### 4.5 离线做梦引擎 (`MemoryDreamingService`)

核心职责：**增量拉取 -> 冲突仲裁 -> 有效笔记向量化 -> 事务原子落库 -> 主动刷新 Redis 缓存**。

```java
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryDreamingService {

    private final MemoryNoteRepository noteRepo;
    private final GoldenProfileRepository profileRepo;
    private final DreamLogRepository dreamLogRepo;
    private final GoldenProfileCache goldenCache;
    private final FastLlmClient fastLlmClient;         // qwen-flash，开启 JSON Object 输出模式
    private final EmbeddingClient embeddingClient;     // text-embedding-v3
    private final TransactionTemplate txTemplate;

    public GoldenProfileEntity consolidateUserMemory(String userId, String triggerType) {
        long startMs = System.currentTimeMillis();

        // 1. 拉取该用户所有未消化的增量笔记（按时间正序，确保越新的权重越高）
        List<MemoryNoteEntity> pendingNotes = noteRepo.findUnprocessedByUserId(userId, 50);
        if (pendingNotes.isEmpty()) {
            return profileRepo.findByUserId(userId).orElse(null);
        }

        // 2. 拉取现有黄金画像（若为新用户则为空对象）
        GoldenProfileEntity currentProfile = profileRepo.findByUserId(userId)
                .orElseGet(() -> GoldenProfileEntity.empty(userId));

        // 3. 调用 qwen-flash 执行 Dreaming 冲突消解与提纯
        String prompt = DreamPromptBuilder.buildUserPrompt(currentProfile, pendingNotes);
        DreamResultDTO dreamResult = fastLlmClient.callStructured(
                DreamPromptBuilder.SYSTEM_PROMPT,
                prompt,
                DreamResultDTO.class
        );

        // 4. 筛选出被判定为有效（ACTIVE）的笔记，批量生成向量（噪音笔记不花 Embedding 钱）
        Set<Long> activeIdSet = new HashSet<>(dreamResult.activeNoteIds());
        List<MemoryNoteEntity> activeNotes = pendingNotes.stream()
                .filter(n -> activeIdSet.contains(n.getId()))
                .toList();
        Map<Long, float[]> vectorMap = batchEmbedSafely(activeNotes);

        // 5. 本地事务原子提交：更新黄金画像 + 标记笔记状态与向量 + 写入审计日志
        GoldenProfileEntity updatedProfile = txTemplate.execute(status -> {
            // 5.1 更新或插入黄金画像（带乐观锁版本号校验）
            GoldenProfileEntity saved = profileRepo.upsertWithOptimisticLock(
                    userId,
                    dreamResult.summaryText(),
                    dreamResult.structuredProfileJson(),
                    currentProfile.getVersion()
            );

            // 5.2 回写笔记状态与向量
            Set<Long> noiseIdSet = new HashSet<>(dreamResult.noiseNoteIds());
            for (MemoryNoteEntity note : pendingNotes) {
                String finalStatus = noiseIdSet.contains(note.getId()) ? "NOISE"
                        : (activeIdSet.contains(note.getId()) ? "ACTIVE" : "SUPERSEDED");
                noteRepo.markProcessed(note.getId(), finalStatus, vectorMap.get(note.getId()));
            }

            // 5.3 记录白盒审计日志
            dreamLogRepo.insert(DreamLogEntity.builder()
                    .userId(userId)
                    .triggerType(triggerType)
                    .consumedNoteIds(pendingNotes.stream().map(MemoryNoteEntity::getId).toList())
                    .beforeSummary(currentProfile.getSummaryText())
                    .afterSummary(dreamResult.summaryText())
                    .conflictNotesJson(dreamResult.conflictResolutionsJson())
                    .costMs((int) (System.currentTimeMillis() - startMs))
                    .build());

            return saved;
        });

        // 6. 事务提交成功后，主动覆写 Redis 热缓存（而非删除缓存，避免高并发回源抖动）
        if (updatedProfile != null && StringUtils.hasText(updatedProfile.getSummaryText())) {
            goldenCache.put(userId, updatedProfile.getSummaryText());
        }
        log.info("[Dreaming] 完成 userId={}, trigger={}, 消化笔记={}条, 耗时={}ms",
                userId, triggerType, pendingNotes.size(), System.currentTimeMillis() - startMs);
        return updatedProfile;
    }

    private Map<Long, float[]> batchEmbedSafely(List<MemoryNoteEntity> activeNotes) {
        if (activeNotes.isEmpty()) {
            return Collections.emptyMap();
        }
        try {
            List<String> texts = activeNotes.stream().map(MemoryNoteEntity::getContent).toList();
            List<float[]> vectors = embeddingClient.embedBatch(texts);
            Map<Long, float[]> map = new HashMap<>();
            for (int i = 0; i < activeNotes.size(); i++) {
                map.put(activeNotes.get(i).getId(), vectors.get(i));
            }
            return map;
        } catch (Exception e) {
            // Embedding 失败不阻断黄金画像更新，仅降级记录告警
            log.warn("[Dreaming] 向量回填失败，跳过本次向量写入: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }
}

```

### 4.6 显式设置页双通道融合 (`/api/preferences`)

对比原方案，**直接消除读接口的 LLM 反解析耗时**，并让显式设置拥有最高覆盖优先级：

```java
@RestController
@RequestMapping("/api/preferences")
@RequiredArgsConstructor
public class PreferenceController {

    private final GoldenProfileRepository profileRepo;
    private final MemoryNoteRepository noteRepo;
    private final DreamingScheduler dreamingScheduler;

    /**
     * 读取偏好表单：直接读 PostgreSQL JSONB 字段，耗时小于 5ms，零 LLM 调用
     */
    @GetMapping
    public UserPreferenceVO getUserPreferences(@RequestHeader("X-User-Id") String userId) {
        return profileRepo.findStructuredJsonByUserId(userId)
                .map(UserPreferenceVO::fromJson)
                .orElseGet(UserPreferenceVO::defaultEmpty);
    }

    /**
     * 保存偏好表单：写入高权重显式笔记 + 同步微做梦立即刷新画像与 Redis
     */
    @PostMapping
    public UserPreferenceVO saveUserPreferences(
            @RequestHeader("X-User-Id") String userId,
            @RequestBody UserPreferenceRequest req) {
        // 1. 作为最高权重笔记写入 Layer 2
        String explicitText = req.toNaturalLanguageSummary();
        noteRepo.insert(MemoryNoteEntity.newExplicitNote(userId, explicitText));

        // 2. 同步执行轻量 Dreaming，立刻合并对话偏好与表单偏好，并刷新 Redis
        GoldenProfileEntity updated = dreamingScheduler.executeSyncMicroDream(userId);
        return updated != null
                ? UserPreferenceVO.fromJson(updated.getStructuredJson())
                : UserPreferenceVO.defaultEmpty();
    }
}

```

### 4.7 `pgvector` 核心检索 SQL 参考

```sql
-- MemoryNoteRepository.searchByCosineSimilarity
-- 注意：<=> 为余弦距离，余弦相似度 = 1 - (embedding <=> query_vector)
SELECT id, user_id, content, created_at,
       1 - (embedding <=> CAST(:queryVector AS vector)) AS similarity
FROM user_memory_notes
WHERE user_id = :userId
  AND status = 'ACTIVE'
  AND embedding IS NOT NULL
  AND 1 - (embedding <=> CAST(:queryVector AS vector)) >= :minSimilarity
ORDER BY embedding <=> CAST(:queryVector AS vector) ASC
LIMIT :topK;

```

---

## 5. Prompt 工程与 Dreaming 冲突消解协议

### 5.1 在线 Agent 的 `AGENT_CONTROL` 工具使用约束

将以下片段嵌入 `ItineraryPlanAgent` 的 System Prompt：

```markdown
## 长期记忆管理规范 (Long-Term Memory)
你可以调用 `retrieve_from_memory` 和 `record_to_memory` 工具管理用户的跨会话差旅偏好：

1. **何时召回 (`retrieve_from_memory`)**
   - 制定任何机票、高铁、酒店或行程方案前，主动调用一次获取用户画像。
   - 用户提及“按老规矩”“按我平时习惯”或询问“上次住过的酒店”时调用。
2. **何时记录 (`record_to_memory`)**
   - 用户表达可复用的长期偏好（如舱位/席别、航司、酒店集团、作息禁忌、餐饮习惯、预算敏感度）。
   - 记录时提炼为一句简洁、无歧义的陈述句（例：“偏好东航，避开红眼航班”），不要照抄整段废话。
3. **禁止记录**
   - 一次性行程事实（如“明天去上海开会”）、闲聊、天气查询。
   - 不确定是否为长期习惯的内容（宁缺毋滥）。
   - **安全红线**：严禁记录身份证号、护照号、手机号、银行卡号、密码及具体薪资/报销额度。

```

### 5.2 离线 Dreaming 系统提示词（`DreamPromptBuilder.SYSTEM_PROMPT`）

```markdown
你是 gogo-agent 的后台记忆整理引擎（Memory Consolidator）。
你的任务是将用户的【现有黄金画像】与新产生的【增量碎片笔记】进行合并、冲突消解、去重和提纯，输出一份准确、精炼的最新用户画像。

### 核心仲裁规则（严格按优先级执行）
1. **来源权重优先**：`source = USER_EXPLICIT`（用户设置页主动修改）的优先级高于 `AGENT_CHAT`（对话隐式提取）。
2. **时间新旧覆盖**：当新笔记与旧画像或更早的笔记发生矛盾时（例如旧记录“只坐高铁”，新记录“赶时间以后优先飞东航”），以**时间更新**的记录为准，覆盖旧结论，并将原因写入 `conflict_resolutions`。
3. **去重与合并**：把多条相似表述合并为一条清晰规则（例：“不要凌晨航班” + “避开红眼航班” -> “避开红眼航班”）。
4. **噪音过滤**：将一次性临时行程（如“本周三去深圳”）、无意义闲聊、或不含偏好的客观事实归类到 `noise_note_ids`，不要写入最终画像。
5. **摘要体积硬约束**：`summary_text` 必须使用精炼的中文分号分隔短语，总字数严格控制在 **250 字以内**（约 300~500 Token），确保直接注入主 Agent 时高信噪比。
6. **隐私兜底**：若笔记中漏网了任何证件号、联系方式或敏感财务数字，必须在输出中彻底剔除。

### 输出要求
仅输出合法的 JSON 对象，严禁包含 Markdown 代码块标记或任何额外解释文字。

```

### 5.3 Dreaming 结构化输出 Schema

```json
{
  "summary_text": "交通：优先高铁一等座，中长途优先东航并避开红眼航班，偏好靠窗位；住宿：首选华住会/全季，需含早且配备健身房；饮食与预算：预算敏感，不吃辣。",
  "structured_profile": {
    "transport": {
      "rail_seat_class": "FIRST_CLASS",
      "preferred_airlines": ["中国东方航空"],
      "avoid_red_eye_flight": true,
      "seat_preference": "WINDOW"
    },
    "hotel": {
      "preferred_brands": ["华住会", "全季"],
      "require_breakfast": true,
      "amenities": ["健身房"]
    },
    "general": {
      "budget_level": "SENSITIVE",
      "dietary_restrictions": ["不吃辣"],
      "extra_notes": []
    }
  },
  "active_note_ids": [1042, 1045],
  "superseded_note_ids": [1041],
  "noise_note_ids": [1043, 1044],
  "conflict_resolutions": [
    {
      "dimension": "交通偏好",
      "old_value": "只坐高铁不坐飞机",
      "new_value": "中长途优先东航，短途高铁一等座",
      "reason": "2026-12-08 新笔记明确表示赶时间时优先飞东航，覆盖旧限制"
    }
  ]
}

```

---

## 6. 关键工程治理与容错设计

### 6.1 并发与数据一致性

* **避免写后缓存击穿**：原架构写入成功直接 `cache.evict(userId)`，在对话连续写入期间会导致每次读都穿透缓存。新架构在写入 Layer 2 时保留旧缓存，待 Dreaming 整理完成后**主动覆写刷新 Redis**，消除击穿。
* **乐观锁防并发覆盖**：`user_golden_profile` 采用 `version` 乐观锁更新（`WHERE user_id = ? AND version = ?`）。即使极端情况下分布式锁超时续期失败，数据库层也能拦截脏写并触发重试。
* **新老并存的最终一致性窗口**：对于刚说过的新偏好，当前会话内已经存在于 Layer 1 短期记忆中，模型本轮不会遗忘；跨会话则由 5 分钟防抖后的 Dreaming 固化进 Layer 4 黄金画像，体验无断层。

### 6.2 降级与熔断策略

| 故障组件 | 降级行为 | 对主规划业务的影响 |
| --- | --- | --- |
| **Redis 不可用** | 捕获异常，读路径直连 PostgreSQL 查 `user_golden_profile`；写路径正常落 PG，由兜底定时任务（每小时扫一次未处理笔记）补偿做梦 | 耗时从 2ms 升至约 15ms，功能完全可用 |
| **PostgreSQL 不可用** | `retrieve` 返回空串 `""`，`record` 记录告警并丢弃或落本地异步日志 | 退化为无偏好中性规划，主链路不报错 |
| **Dreaming 模型超时** | 事务不提交，`processed` 保持 `false`，任务延迟 60 秒重新入队；连续失败 3 次进入死信告警 | 仅延迟新偏好融合，旧黄金画像照常服务 |
| **Embedding 服务失败** | Dreaming 跳过本次向量回填，黄金画像仍正常更新；后台低优补偿任务定时扫描 `status='ACTIVE' AND embedding IS NULL` 补全向量 | Fast Path 零影响，仅暂缺该条笔记的 Deep Path 召回 |

### 6.3 隐私合规与用户控制权

* **PII 写入前置拦截**：`PiiSanitizer` 在写入 `user_memory_notes` 前通过正则拦截身份证、手机号、邮箱、银行卡号，杜绝敏感数据进入数据库和 LLM 做梦上下文。
* **一键遗忘接口 (`DELETE /api/preferences/memory`)**：物理删除该 `userId` 在 `user_memory_notes`、`user_golden_profile` 及 Redis 里的所有记录，满足数据合规要求。

### 6.4 核心可观测性指标

建议通过 Micrometer + Prometheus 暴露以下 5 项核心指标：

1. `ltm_retrieve_latency_ms`（按 `path=fast_redis / fast_pg / deep_pgvector` 分标签统计 P95/P99）
2. `ltm_golden_cache_hit_ratio`（目标大于 95%）
3. `ltm_dreaming_pending_backlog`（全库 `processed = false` 积压条数，监控做梦引擎消费能力）
4. `ltm_dreaming_duration_ms` 与 `ltm_dreaming_token_total`（监控单次整理耗时与 `qwen-flash` 成本）
5. `ltm_dreaming_noise_ratio`（噪音笔记占比，若长期大于 30% 说明在线 Agent 的 `record_to_memory` 提示词过松，需收紧）

---

## 7. 分阶段落地演进路线

| 阶段 | 落地目标 | 核心交付物 | 风险控制 |
| --- | --- | --- | --- |
| **Phase 1：底座平替** | 去除百炼黑盒依赖，打通自建 PG 读写链路 | 建表 DDL、`PgVectorTravelLongTermMemory`、`GoldenProfileCache` | 通过配置开关灰度切换 `Bailian` 与 `PgVector` 实现类，支持秒级回滚 |
| **Phase 2：做梦闭环** | 上线离线冲突消解与设置页直连 JSONB | `DreamingScheduler`、`MemoryDreamingService`、审计日志表 | 先在影子模式（Shadow Mode）跑 3 天，人工抽检 `user_memory_dream_logs` 中的冲突仲裁质量后再切流量 |
| **Phase 3：多 Agent 扩展** | 支持跨角色记忆共享与混合检索 | 按 `scope`（全局偏好 + 差旅偏好 + 财务报销规范）分层拼装注入上下文；Deep Path 引入 `pg_trgm` 全文 + `pgvector` 混合检索 | 严格限制总注入上下文不超过 800 Token，避免挤压业务上下文 |

---