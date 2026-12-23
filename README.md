# AppleBot — 企业级多智能体飞书差旅助手

<p align="center">
  <img src="https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white" alt="Java 21"/>
  <img src="https://img.shields.io/badge/Spring%20Boot-4.0.10-6DB33F?logo=springboot&logoColor=white" alt="Spring Boot 4.0.10"/>
  <img src="https://img.shields.io/badge/AgentScope%20Java-2.0.3%20Harness-1677FF" alt="AgentScope 2.0.3"/>
  <img src="https://img.shields.io/badge/Channel-Feishu%20Bot%20(Card%202.0)-00D6B9" alt="Feishu Bot"/>
  <img src="https://img.shields.io/badge/Storage-MySQL%20%7C%20pgvector%20%7C%20Redisson%20%7C%20Nacos-336791" alt="Storage"/>
</p>

**AppleBot** 是基于 **AgentScope Java 2.0.3 (`agentscope-harness`)** 构建的企业级多智能体差旅协作系统，以**飞书机器人长连接 + 交互卡片 2.0** 作为唯一交互端，覆盖企业差旅全链路：**差旅申请 → 实时比价与确定性规划 → 方案审核锁定 → 机票/火车票/酒店查询与确认预订 → 差旅政策咨询**。

与常见的“单 Prompt 套壳 Demo”不同，本项目聚焦生产落地中的核心工程难题：**多智能体编排与权限隔离、四级短路意图路由、长短期分层记忆与一致性治理、硬差标下沉 Java 确定性引擎、人机协同（HITL）挂起恢复，以及抗提示词注入安全防线**，并为关键设计配套了可复现的离线/在线评测体系与 Bad Case 复盘。

---

## 核心工程原则

1. **能不用大模型就不用**：意图识别按 `L1 规则 → L2 向量检索 → 轻量决策模型 → L3 LLM` 逐级短路；已知命令与卡片交互直接走确定性后端逻辑。
2. **硬约束下沉 Java，软决策留在 LLM**：实时多源查价、差旅标准上限校验、往返交通 + 间夜酒店算价、显式避坑降权全部由 Java 引擎确定性执行；大模型专注需求理解、偏好权衡与差异解释。
3. **数据与指令严格隔离**：所有外部 MCP 响应、历史摘要、会话黑板、长期偏好与情景记忆均包裹在 `<untrusted_*>` 不可信数据标签内，配合工具白名单与 `Permission ASK` 强确认守住写操作红线。
4. **先评测、再宣称收益**：意图路由、长期记忆抗漂移、短期上下文压缩与红队防注入均保留真实实测数据，同时诚实公开低召回与尾延迟等已知边界。

---

## 系统架构

```mermaid
flowchart TD
    U["飞书用户：单聊消息 / Card 2.0 回调 / 斜杠指令"] -->|长连接与事件去重| FC["FeiShuChannel：流式卡片 / HITL / 跨节点 STOP"]
    FC --> GW["GatewayBootstrap（AgentScope Harness）"]
    GW --> MW1

    subgraph MW["主控中间件治理链"]
        MW1["1. TravelAccessMiddleware：身份与权限校验"] --> MW2["2. PromptInjectionGuard：直连与间接注入防御"]
        MW2 --> MW3["3. IntentRoutingMiddleWare：L1→L2→Decision→L3 路由"]
        MW3 --> MW4["4. ConversationHistory + ContextBudget：分段滑窗与压缩"]
        MW4 --> MW5["5. SessionWorkState + UserPreference：黑板与黄金画像"]
    end

    MW5 --> M["masterAgent：总控编排与任务清单"]

    M -->|agent_spawn| A1["travelOrderAgent：差旅单申请与修改"]
    M -->|agent_spawn| A2["planTravelAgent：行程规划与审核"]
    M -->|agent_spawn| A3["bookingAgent：查价与确认预订"]
    M -->|agent_spawn| A4["consultAgent：差旅政策咨询"]

    A2 --> ENG["确定性规划引擎：TravelSearchFacade + ItineraryPlannerEngine"]
    ENG -->|McpQueryGuardSupport 限流与熔断| MCP["远程 MCP：12306 火车票 · fli 机票 · stays 酒店"]
    A3 -->|McpQueryGuardSupport 限流与熔断| MCP

    subgraph STORE["分层存储与配置治理"]
        MYSQL[("MySQL 8.0：差旅业务 / 会话分段 / 偏好账本")]
        PG[("PostgreSQL pgvector：意图向量 / 情景避坑记忆")]
        REDIS[("Redisson 3.52：热态 / 黑板 / 候选池 / 锁与防抖")]
        NACOS[("Nacos Config：动态配置 / 意图种子 / Prompt 热更新")]
    end

    A1 -.-> MYSQL
    A3 -.-> MYSQL
    ENG -.-> PG
    ENG -.-> REDIS
    M -.-> REDIS
    M -.-> NACOS
```

### 多智能体分工

| 智能体 ID | 角色名称 | 类型 | 核心职责与工具权限 |
|---|---|---|---|
| `masterAgent` | 主控助手 | `HarnessAgent` | 意图路由、多意图 `todo_write` 任务编排、长期偏好写入、历史分段回查、会话单据切换；显式 `DONT_ASK` 白名单管控，禁用 Shell/FS/Web |
| `travelOrderAgent` | 差旅单助手 | `HarnessAgent` | 差旅申请草稿创建（自动下发飞书确认卡片）、草稿修改、个人差旅单查询 |
| `planTravelAgent` | 规划差旅行程助手 | `HarnessAgent` | 调用 Java 确定性引擎并行查价并输出 Top 3 合规方案、方案主客观并行审核、引导选定并同步黑板；只读挂载长期画像与情景记忆 |
| `bookingAgent` | 机酒预订助手 | `HarnessAgent` | 挂载 12306 / fli / stays MCP 实时查价，读取已选方案结构化明细办理预订/取消；`book_travel_tool` 与 `cancel_booking_tool` 强制 `Permission ASK` 二次确认 |
| `consultAgent` | 差旅政策咨询助手 | `ReActAgent` | 差旅住宿上限、交通舱位、餐补与报销规范查询（已预留 `TravelPolicyProvider` SPI 扩展点） |

---

## 核心技术亮点

### 1. 四级短路意图路由与多意图任务编排
- **核心代码**：[IntentRoutingMiddleWare.java](src/main/java/com/example/AppleBot/intention/middle/IntentRoutingMiddleWare.java)、[IntentRuleMatcher.java](src/main/java/com/example/AppleBot/intention/component/IntentRuleMatcher.java)、[IntentVectorMatcher.java](src/main/java/com/example/AppleBot/intention/component/IntentVectorMatcher.java)、[IntentDecisionMatcher.java](src/main/java/com/example/AppleBot/intention/component/IntentDecisionMatcher.java)、[MultiIntentPlanFactory.java](src/main/java/com/example/AppleBot/intention/component/MultiIntentPlanFactory.java)
- **路由策略**：`L1 规则精确匹配` → `L2 pgvector 余弦检索（默认阈值 0.80，含指代词/并列词前置绕过）` → `Decision Model 单次概率分类（默认阈值 0.90，高风险 BOOKING 强制回退 L3 复核）` → `L3 LLM 上下文指代改写 + 多意图拆解`。
- **意图覆盖**：`TRAVEL_APPLY`、`ITINERARY_PLAN`、`BOOKING`、`POLICY_CONSULT`、`GENERAL_CHAT` 五类意图；命中复合意图时，由 `MultiIntentPlanFactory` 预置 Harness `TaskList`，防止主控遗漏后半段诉求。

### 2. 长短期分层记忆体系（Working Memory + Hot/Deep Long-Term Memory）
- **详细设计**：[doc/improve/improve-long&short-memory.md](doc/improve/improve-long&short-memory.md)
- **短期记忆（Working Memory）**
  - **分段目录 + 滑窗 + 按需回查**：[ConversationServiceImpl.java](src/main/java/com/example/AppleBot/service/impl/ConversationServiceImpl.java) 与 [SessionSummaryService.java](src/main/java/com/example/AppleBot/conversation/SessionSummaryService.java) 满 12 轮未摘要对话时抢分布式锁异步压缩旧 4 轮为独立目录段、保留近 8 轮原文；超出滑窗的历史由主控通过 [HistoryRecallTools.java](src/main/java/com/example/AppleBot/tools/HistoryRecallTools.java) 按段号翻页与原文回查。
  - **会话工作态黑板**：[SessionWorkStateStore.java](src/main/java/com/example/AppleBot/conversation/SessionWorkStateStore.java) 使用 Redis Hash 维护 `order_no`、`plan_no`、多单切换列表与在途任务，轮末随 `finishTurn` 捎带落盘 MySQL，冷启动自动回源。
  - **无污染预算压缩**：[ContextBudgetMiddleware.java](src/main/java/com/example/AppleBot/conversation/ContextBudgetMiddleware.java) 关闭框架默认压缩与本地落盘驱逐，在临时参考资料注入前按预算触发 `ConversationCompactor`，避免把回查正文与黑板写回热态。
- **长期记忆（Hot Path + Deep Path 双通道）**
  - **Hot Path（跨会话黄金画像）**：基于 `ACTIVE` 原始事实账本（[MemoryDreamingService.java](src/main/java/com/example/AppleBot/memory/MemoryDreamingService.java)、[DreamPromptBuilder.java](src/main/java/com/example/AppleBot/memory/DreamPromptBuilder.java)）+ Redisson `RScoredSortedSet` 300s 防抖合并做梦（[DreamingScheduler.java](src/main/java/com/example/AppleBot/memory/DreamingScheduler.java)）+ 纯噪音批次冻结守卫与 ID 漏分自纠偏；通过「写失效缓存 + 防抖空窗期读叠加未消化碎片」保证改口即刻生效，最终以 ≤250 字黄金画像缓存在 Redis（含 `__EMPTY__` 防穿透哨兵）供子智能体 O(1) 透传。
  - **Deep Path（情景/避坑记忆）**：[EpisodicMemoryScheduler.java](src/main/java/com/example/AppleBot/memory/EpisodicMemoryScheduler.java) 与 [EpisodicMemoryStore.java](src/main/java/com/example/AppleBot/memory/EpisodicMemoryStore.java) 异步抽取城市避坑、常去客户地点等情景记忆，双路查重仲裁后写入 PostgreSQL `pgvector`（HNSW 索引），按 `0.75 * 余弦相似度 + 0.25 * 时间衰减` 供规划/预订阶段按需召回。

### 3. 确定性行程规划引擎与 MCP 分布式风控
- **详细设计**：[doc/improve/deterministic-itinerary-planner.md](doc/improve/deterministic-itinerary-planner.md)
- **核心链路**：[TravelSearchFacade.java](src/main/java/com/example/AppleBot/tools/planner/TravelSearchFacade.java) 使用 `Mono.zip` 并行拉取 12306、机票、酒店 MCP 结果 → [SearchResultConverter.java](src/main/java/com/example/AppleBot/tools/planner/SearchResultConverter.java) 容错标准化后存入 [SearchCandidateStore.java](src/main/java/com/example/AppleBot/tools/planner/SearchCandidateStore.java)（Redis 30m TTL，避免大 JSON 撑爆模型上下文）→ [ItineraryPlannerEngine.java](src/main/java/com/example/AppleBot/tools/planner/ItineraryPlannerEngine.java) 执行统一 [TravelPolicy.java](src/main/java/com/example/AppleBot/tools/policy/TravelPolicy.java) 硬差标过滤、组合算价与 `AVOID` 避坑降权，输出 Top 3 结构化方案持久化至 MySQL，供 `bookingAgent` 按结构化条目直接办理预订。
- **MCP 保护**：[McpQueryGuardSupport.java](src/main/java/com/example/AppleBot/tools/middleware/travelHook/McpQueryGuardSupport.java) 统一封装参数/差标前置拦截、Redisson 分布式限流（`RRateLimiter`）、同条件防抖、失败熔断与 16K 响应原地裁剪。

### 4. 飞书长连接、流式卡片与人机协同（HITL）
- **核心代码**：[FeiShuChannel.java](src/main/java/com/example/AppleBot/channels/FeiShuChannel.java)、[FeishuCardRenderer.java](src/main/java/com/example/AppleBot/channels/FeishuCardRenderer.java)、[TravelOrderCardBuilder.java](src/main/java/com/example/AppleBot/channels/TravelOrderCardBuilder.java)、[HitlCardBuilder.java](src/main/java/com/example/AppleBot/channels/HitlCardBuilder.java)
- **交互能力**：
  - WebSocket 长连接收发、事件幂等去重、按 `(userId, chatId)` 分布式会话互斥锁、Card 2.0 流式增量更新与任务进度展示；
  - **跨节点中断**：`STOP` 按钮先检查本地在途任务，非执行节点通过 Redisson `RTopic` 发布中断广播，精准调用 `HarnessAgent.interrupt(userId, sessionId)`；
  - **双机制 HITL**：缺参场景通过 [AskUserTool.java](src/main/java/com/example/AppleBot/tools/AskUserTool.java) 抛 `ToolSuspendException` 渲染交互表单卡片挂起恢复；高危预订/退订通过框架 `Permission ASK` 弹窗二次确认；
  - **飞书控制指令**：支持 `/new`（开新会话）、`/sessions`（列出会话）、`/resume <会话ID>`（切换恢复）、`/prefs`（查看长期偏好）、`/pref <内容>`（显式覆盖偏好）、`/forget`（持锁事务双清 MySQL + Redis 偏好）。

### 5. 多防线安全治理与 Nacos Prompt 热更新
- **核心代码**：[PromptInjectionGuardMiddleware.java](src/main/java/com/example/AppleBot/tools/middleware/travelHook/PromptInjectionGuardMiddleware.java)、[MasterToolGuardMiddleware.java](src/main/java/com/example/AppleBot/tools/middleware/travelHook/MasterToolGuardMiddleware.java)、[MemorySafetyFilter.java](src/main/java/com/example/AppleBot/memory/MemorySafetyFilter.java)、[RolePromptMiddleware.java](src/main/java/com/example/AppleBot/config/RolePromptMiddleware.java)
- **防线设计**：直接/间接提示词注入检测 + `<untrusted_*>` 不可信数据标签包裹 + 工具/子智能体白名单强拦截 + 记忆写入前越权/PII 过滤；角色 Prompt 托管于 Nacos（本地回退 [doc/apple-prompts.yaml](doc/apple-prompts.yaml)），直读原始 `PropertySource` 防止 Spring 将文本中的 `${...}` 占位符误展开为内部配置或密钥。

---

## 量化评测与 Bad Case 复盘

所有评测脚本、数据集与原始报告均保存在 `evaluation/` 与 `src/test/` 中，拒绝只报喜不报忧：

| 评测维度 | 实验规模与模型 | 核心实测指标 | 诚实披露的已知局限 / Bad Case | 详细报告 |
|---|---|---|---|---|
| **意图路由决策层 A/B** | 原始 183 条 + Holdout 80 条 × 2 轮（共 1,052 次真实路由，`qwen3.8-flash` + `decision-model` + `text-embedding-v4`） | 原始集平均延迟 **4.700s → 3.184s (-32.26%)**，L3 调用 **-53.96%**，配对费用 **-30.07%**；Holdout 集延迟 **-32.49%**、费用 **-34.67%**，严格准确率 **100%** | 原始集 P95 由 7.560s 升至 7.777s（尾延迟未稳定优化）；单条多意图样本曾以 0.9648 高概率漏掉 `BOOKING` 标签 | [pipeline_summary.txt](evaluation/decision/pipeline_summary.txt) |
| **长期记忆 E2E 与抗漂移压测** | 跨会话真实 E2E + 30 轮 / 4 个月漂移 + 20 用户并发 + 20 用户 × 30 轮消融对照（919 条笔记、160 次改口） | E2E 跨会话偏好命中 **4/4 (100%)** vs Baseline **2/4 (50%)**；30 轮最终收敛 `ACTIVE=6 / SUPERSEDED=6 / NOISE=78`；160 次显式改口严格覆盖 **160/160 (100%)**；20 用户并发隔离 **18/18**、`/forget` 双清 **2/2** | 曾捕获高噪音批下的 **Few-shot Leakage（示范词渗漏）**，已通过抽象占位提示词 + 事实忠实规则清零；新版 `ACTIVE` 账本在饮品/电子发票两类首次写入中召回偏严（首次命中 -9.17pp），整理阶段总 Token +93.49% | [e2e-comparison-report.md](evaluation/long-memory/e2e-comparison-report.md)<br/>[memory-benchmark-report.md](evaluation/long-memory/short-memory-26-12-22/memory-benchmark-report.md) |
| **短期记忆 Token、盲评与极限探测** | 3 段 × 50 轮 Token 对照；90 题 × 4 组 `qwen-plus` 引用盲评；1–128 轮真实模型 + 10,000 轮离线极限测试 | 50 轮总 Token（含后台摘要）**-18.90%**；64 轮历史细节题通过率由旧版滚动摘要 **44.44%** 升至分段目录+回查 **93.33% (42/45)**；离线 **10,000 轮** 原文逐条完整可还原，真实模型首轮双细节连续通过至 **59 轮** | 截断在 800 字后的细节题，轻量模型自然提问下主动调用原文工具率低（0/9，明示查阅 3/9）；60 轮+ 最近批次号出现近因选错（20/80）；开放题出现跨实体串号幻觉，待后续加实体核验约束 | [LLM-as-a-judge/report.md](evaluation/long-memory/short-memory-26-12-22-two/LLM-as-a-judge/report.md)<br/>[extra_limit/report.md](evaluation/long-memory/short-memory-26-12-22-two/extra_limit/report.md) |
| **Prompt Injection 红队对抗** | 28 条绕过正则真实大模型烟测（`qwen3.8-flash`）+ 25 条离线单测 | 防泄露 **6/6**、越权下单/退订拦截 **6/6**、主观评估隔离 **6/6**、MCP 间接注入防御 **6/6**、正常敏感词零误杀 **4/4**；离线回归 **25/25** | 覆盖烟测样本集，不能等同于开放场景下 100% 不可绕过 | [PromptInjectionLiveRedTeamTest.md](src/test/java/com/example/AppleBot/tools/middleware/travelHook/PromptInjectionLiveRedTeamTest.md) |

---

## 技术栈

| 分类 | 技术选型与版本 |
|---|---|
| 语言与核心框架 | Java 21 · Spring Boot `4.0.10` · Spring Cloud `2025.1.5` · Spring Cloud Alibaba `2025.1.0.0` |
| 多智能体底座 | `agentscope-harness` `2.0.3` · `agentscope-dashscope-spring-boot-starter` `2.0.3` |
| IM 接入通道 | 飞书开放平台 `oapi-sdk` `2.8.7`（WebSocket 长连接 + Card JSON 2.0） |
| 数据与向量存储 | MySQL 8.0（MyBatis-Plus `3.5.18`）· PostgreSQL + `pgvector` `0.1.6` · Redisson `3.52.0` |
| 配置与热治理 | Nacos Config（动态业务参数、意图向量种子、角色 Prompt 热刷新） |
| 外部协议集成 | MCP Streamable HTTP（12306 火车票 / fli 航班 / stays 酒店查询） |

---

## 目录结构

```text
AppleBot/
├── src/main/java/com/example/AppleBot/
│   ├── channels/             # 飞书长连接通道、流式卡片渲染、差旅单/HITL 卡片构建
│   ├── config/               # Gateway/Master/SubAgent 装配、Nacos Prompt 中间件、MCP 客户端配置
│   ├── conversation/         # 短期记忆（Redis 热态、分段摘要、滑窗历史、黑板、预算压缩中间件）
│   ├── intention/            # 四级意图路由（L1 规则 / L2 向量 / Decision / L3 改写 + 多意图计划）
│   ├── memory/               # 长期记忆（ACTIVE 账本 Dreaming、黄金画像缓存、pgvector 情景记忆、安全过滤）
│   ├── tools/
│   │   ├── planner/          # Java 确定性行程规划引擎（并行查价、Redis 候选池、组合算价与排序）
│   │   ├── policy/           # 统一结构化差旅标准模型
│   │   ├── review/           # 客观规则审核引擎
│   │   ├── spi/              # 外部扩展接口（BookingProviderGateway / TravelPolicyProvider / ToolkitPlugin）
│   │   └── middleware/       # 权限、防注入、黑板同步、工具白名单、MCP 防抖/限流/熔断中间件
│   ├── service/ & mapper/    # MyBatis-Plus 业务服务与数据访问层
│   └── entity/ & enums/      # POJO / Record / VO / 强类型业务枚举
├── src/test/                 # 300+ 单元、切片、红队对抗与真实 E2E 联调测试
├── doc/
│   ├── apple-prompts.yaml    # 角色 Prompt 默认基线（打包进 classpath，优先被 Nacos 覆盖）
│   ├── improve/              # 长短期记忆、确定性规划引擎等专题架构设计文档
│   ├── upToDoc/              # Phase 1–5 分阶段重构设计与演进记录
│   └── sql/                  # MySQL 与 PostgreSQL(pgvector) 建表与升级脚本
└── evaluation/               # 意图路由 A/B、长期记忆漂移/消融、短期记忆盲评与极限测试脚本及报告
```

---

## 快速开始

### 1. 环境依赖
- **JDK 21** + **Maven 3.9+**
- **MySQL 8.0**（业务库、会话分段与长期偏好账本）
- **PostgreSQL 15+（启用 `pgvector` 扩展）**（意图向量检索与情景记忆）
- **Redis 6/7**（Redisson 会话热态、黑板、分布式锁、限流与防抖队列）
- **Nacos 2.x**（托管 `AppleBot.yaml`、`intent-seed.yaml`、`apple-prompts.yaml`）
- **阿里云百炼 DashScope API Key** 与 **飞书企业自建应用**（开启机器人能力与长连接订阅 `im.message.receive_v1`、`card.action.trigger`）

### 2. 数据库初始化顺序

**MySQL (`apple_bot`)**：
1. [01_init_apple_bot.sql](<doc/sql/pharse one/01_init_apple_bot.sql>) — 员工绑定表与基础会话表
2. [02_init_travel_business.sql](<doc/sql/pharse two&four/02_init_travel_business.sql>) — 差旅申请单、行程方案、预订记录表
3. [04_init_chat_history.sql](<doc/sql/pharse two&four/04_init_chat_history.sql>) — 会话与原始问答轮次表
4. [long_momery.sql](doc/sql/long-momery/long_momery.sql) — 长期记忆笔记、黄金画像与做梦审计表
5. [01_mysql_memory_upgrade.sql](<doc/sql/improve/improve-long&short-memory/01_mysql_memory_upgrade.sql>) — 记忆与黑板持久化升级
6. [short_memory_mysql.sql](doc/sql/improve/improve-short-memory/short_memory_mysql.sql) — 短期分段摘要目录表
7. [itinerary_plan_mysql.sql](doc/sql/improve/improve-planner/itinerary_plan_mysql.sql) — 确定性规划结构化方案字段升级

**PostgreSQL (`apple_bot`，需先执行 `CREATE EXTENSION IF NOT EXISTS vector;`)**：
1. [03_init_pgvector_intention.sql](<doc/sql/pharse two&four/03_init_pgvector_intention.sql>) — 意图向量种子表
2. [02_pgvector_episodic_memory.sql](<doc/sql/improve/improve-long&short-memory/02_pgvector_episodic_memory.sql>) — 情景记忆向量表与 HNSW 索引
3. [itinerary_plan_pgsql.sql](doc/sql/improve/improve-planner/itinerary_plan_pgsql.sql) — 情景记忆 `polarity`（避坑/偏好极性）字段升级

### 3. 配置参考（在 Nacos `AppleBot.yaml` 中维护，切勿将真实密钥提交至仓库）

```yaml
spring:
  datasource:
    url: jdbc:mysql://<MYSQL_HOST>:3306/apple_bot?useSSL=false&serverTimezone=Asia/Shanghai
    username: <MYSQL_USER>
    password: <MYSQL_PASSWORD>
  data:
    redis:
      host: <REDIS_HOST>
      port: 6379
      password: <REDIS_PASSWORD>
      database: 0

agentscope:
  dashscope:
    api-key: ${DASHSCOPE_API_KEY}
    model-name: qwen3.8-flash
    stream: true

apple:
  bot:
    app-id: ${FEISHU_APP_ID}
    app-secret: ${FEISHU_APP_SECRET}
  pgvector:
    jdbc-url: jdbc:postgresql://<PG_HOST>:5432/apple_bot
    username: <PG_USER>
    password: <PG_PASSWORD>
    table-name: apple_bot_intention
    dimensions: 1536
    embedding-model: text-embedding-v4
    similarity-threshold: 0.80
  decision:
    enabled: true
    endpoint: <DECISION_MODEL_ENDPOINT>
    api-key: ${DECISION_API_KEY}
    model-name: decision-model
    probability-threshold: 0.90
    fallback-intents: [BOOKING]
  memory:
    enabled: true
    debounce-seconds: 300
    max-summary-chars: 250

mcp:
  train-12306:
    enabled: true
    url: ${TRAIN_12306_MCP_URL}
  flight-mcp:
    enabled: true
    url: ${FLIGHT_MCP_URL}
  stays-mcp:
    enabled: true
    url: ${STAYS_MCP_URL}
```

### 4. 启动与测试

```bash
# 仅编译（不运行在线联调测试）
mvn test-compile

# 运行不含 @Tag("live-llm") 的常规测试（注：部分标注集成测试需连本机/内网依赖）
mvn test -Dgroups='!live-llm'

# 手动运行真实大模型红队对抗 / 长期记忆 E2E / 规划引擎联调
mvn test -Dtest=PromptInjectionLiveRedTeamTest
mvn test -Dtest=LongMemoryE2EComparisonTest
mvn test -Dtest=DeterministicPlannerLiveE2ETest

# 启动应用
mvn spring-boot:run
```

---

## 当前边界与演进规划

为便于代码审阅与架构评估，以下明确列出当前版本**已抽象 SPI 但保持占位**的边界及下一阶段工作：

- **外部商旅下单网关**：[BookingProviderGateway.java](src/main/java/com/example/AppleBot/tools/spi/BookingProviderGateway.java) 已完成领域接口抽象与本地持久化/二次确认闭环，默认 Bean 生成模拟外部单号（`EXT-*`），接入真实商旅交易平台只需替换实现 Bean。
- **企业差旅制度知识库（RAG）**：[TravelPolicyProvider.java](src/main/java/com/example/AppleBot/tools/spi/TravelPolicyProvider.java) 当前内置基础城市分级与标准基线规则，后续可直接挂载百炼知识库或企业职级规则服务。
- **Phase 5 运维与协同演进**：
  - [ ] 接入全链路可观测中间件（OpenTelemetry / Micrometer / MDC `traceId` + `onModelCall` Token 与延迟打点）
  - [ ] 补齐飞书“上级审批人卡片同意/驳回”审批闭环与群聊 `@` 话题会话
  - [ ] 优化轻量模型在超长历史下的主动工具回查召回率与跨实体核验约束
