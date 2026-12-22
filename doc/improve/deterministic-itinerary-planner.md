# AppleBot 确定性行程规划引擎升级架构

> **基线**：AgentScope 2.0.3 (`agentscope-harness`) · MySQL 8.0 · PostgreSQL (`pgvector`) · Redisson 3.52.0 · MCP (`12306` / `fli` / `stays`)  
> **目标**：补齐 `planTravelAgent` 无法获取实时票价与酒店、依赖大模型“盲编方案 + 正则事后验文本”的核心短板；建立 **“Java 负责查数/差标/算价/排序，LLM 负责理解需求/权衡软偏好/解释推荐”** 的轻量确定性规划闭环。

---

## 1. 现状痛点与升级边界

| 维度 | 当前实现与问题 | 升级后方案 |
|---|---|---|
| **供应数据来源** | 三个实时 MCP 仅通过 `McpConfigSupport.bookingPlugin` 挂给 `bookingAgent`；`planTravelAgent` 无实时查询能力，只能拍脑袋估价 | Java 侧 `TravelSearchFacade` 直调 12306 / fli / stays MCP，原始结果入 Redis 候选池（TTL 30m），避免大 JSON 进上下文被 16K 截断 |
| **差标与算价** | 差标散落 4 处硬编码（`1200元/天`、`ECONOMY`、`HOTELS`、`700/550/450`）；`ObjectiveReviewEngine` 靠正则验文本，另起 `subjectiveAssessorAgent` 做 LLM 审作文 | 统一结构化 `TravelPolicy`，Java 前置完成硬差标过滤、往返交通 + 间夜酒店精确算价与确定性打分，淘汰冗余事后盲审 |
| **方案持久化与交棒** | `travel_itinerary_plan` 仅存自由文本 `plan_summary` 和 `estimated_amount`，交棒给 `bookingAgent` 后结构化信息全丢失 | 复用原表增补 `plan_detail_json` / `pricing_mode` / `candidate_expires_at`；选定后 `bookingAgent` 直接按结构化条目下单 |
| **记忆联动** | 长期画像为 250 字自然语言、情景记忆缺极性字段，Java 无法可靠参与排序 | 情景记忆补 `polarity`（`AVOID`/`PREFER`/`NEUTRAL`）供 Java 确定性避坑降权；语义软偏好继续交由 LLM 在 Top 3~5 中解释权衡 |
| **预订核价策略** | `BookingProviderGateway` 当前为占位实现且上游限流严（`20/min`，stays 超时 45s），下单前强制全量重查性价比极低 | 改用候选 TTL（30m）检查：有效期内直接按选中方案下单，仅超时过期才触发重查刷新 |

> **职责红线**：硬约束（差标上限、舱位/房型、总价计算、时间合法性、显式 `AVOID` 避坑）**全部下沉 Java 确定性代码**；软约束（需求澄清、客户区位权衡、方案差异解释、异常沟通）**留在 LLM**。

---

## 2. 总体架构与执行时序

### 2.1 总体架构

```mermaid
flowchart TD
    U["飞书用户"] --> M["MasterAgent（总控编排）"]
    M --> P["planTravelAgent（需求理解 / 解释 / 引导选定）"]
    M --> B["bookingAgent（结构化下单 / 退订）"]

    P -->|"调用 plan_itinerary_options_tool"| IT["ItineraryPlanTools"]
    IT --> SF["TravelSearchFacade（复用防抖/限流/熔断）"]
    IT --> PE["ItineraryPlannerEngine（过滤 / 组合算价 / 排序 Top 3）"]

    SF -->|"McpClientWrapper"| M1["12306 MCP（15天预售）"]
    SF -->|"McpClientWrapper"| M2["fli 机票 MCP（20/min）"]
    SF -->|"McpClientWrapper"| M3["stays 酒店 MCP（45s超时）"]
    SF --> CV["SearchResultConverter（容错解析 + 缺项降级）"]
    CV --> CS[("Redis: SearchCandidateStore（30m TTL）")]

    POL["TravelPolicy（统一结构化差标）"] --> PE
    CS --> PE
    EM[("PostgreSQL pgvector: user_episodic_memory（Phase B: polarity 避坑）")] -.->|"同城 AVOID/PREFER"| PE

    PE -->|"落库 Top 3（含 plan_detail_json）"| DB[("MySQL: travel_itinerary_plan")]
    PE -->|"仅返回精简对比摘要 + plan_no"| P

    GP[("MySQL/Redis: UserGoldenProfile（软偏好）")] -.->|"Middleware 注入"| P
    P -->|"select_itinerary_plan_tool"| WS[("Redis: SessionWorkState 黑板")]
    DB -->|"读取已选方案结构化明细"| B
    WS --> B
```

### 2.2 规划、选定与交棒下单时序

```mermaid
sequenceDiagram
    participant U as 飞书用户
    participant PA as planTravelAgent
    participant ENG as Java 确定性规划引擎
    participant MCP as 12306 / fli / stays MCP
    participant RDS as Redisson（候选/黑板/风控）
    participant DB as MySQL（travel_itinerary_plan）
    participant BA as bookingAgent

    U->>PA: 规划行程（关联 order_no）
    PA->>ENG: plan_itinerary_options_tool(order_no, prefs)
    ENG->>RDS: 查候选缓存 / 校验限流与熔断
    alt 候选未命中或已过期
        ENG->>MCP: 并行查交通与酒店（容错与部分降级）
        MCP-->>ENG: 原始响应
        ENG->>RDS: 标准化候选写入 SearchCandidateStore（TTL 30m）
    end
    ENG->>ENG: 读 TravelPolicy + 避坑记忆 -> 硬过滤 / 算总价 / 排序 Top 3
    ENG->>DB: 写入 Top 3 方案（plan_detail_json, pricing_mode, expires_at, PASSED）
    ENG-->>PA: 返回精简 Top 3 对比摘要（不透传原始 MCP JSON）

    PA->>U: 结合长期画像解释差异 + ask_user(select) 卡片
    U->>PA: 点选目标 plan_no
    PA->>DB: select_itinerary_plan_tool 锁定方案
    PA->>RDS: 同步 order_no / plan_no 到 SessionWorkState

    U->>BA: 确认按选中方案下单
    BA->>DB: 读取已选方案 plan_detail_json 与 candidate_expires_at
    alt 未超过 TTL 且为实时报价
        BA->>U: 按结构化条目触发 Permission ASK 确认并下单
    else 候选已过期或仅预估
        BA->>MCP: 针对性刷新该班次/酒店价格后再确认下单
    end
```

---

## 3. 核心模块与数据结构设计

### 3.1 模块收敛（4 个轻量组件，复用现有基础设施）

| 组件 | 建议位置 | 核心职责 | 复用 / 替代说明 |
|---|---|---|---|
| `TravelPolicy` / `TravelPolicyProvider` | `tools/policy/` | 维护城市分级酒店上限、日均总额上限、允许舱位/席别与房源类型 | **统一替代** `ObjectiveReviewEngine`、`TravelPolicyTools`、`Flight/StaysQueryGuardMiddleware` 中散落的硬编码 |
| `TravelSearchFacade` + `SearchResultConverter` | `tools/planner/` | 通过 `McpClientWrapper` 并行拉取 12306/fli/stays，容错解析为标准候选对象 | **下沉复用** `McpQueryGuardSupport` 的防抖、全局限流与分布式熔断，确保 Agent 与引擎共用风控配额 |
| `SearchCandidateStore` | `tools/planner/` | Redis 缓存同订单/同查询条件的结构化候选集，支持降级回读与 TTL 控制 | 复用现有 `RedissonClient`，无需新建数据库表 |
| `ItineraryPlannerEngine` | `tools/planner/` | 执行硬差标过滤、往返交通 + 酒店组合算价、避坑/作息/性价比打分并输出 Top 3 | **收编** `ObjectiveReviewEngine`（仅保留为兜底手填方案校验），实时引擎生成方案免走 `subjectiveAssessorAgent` |

### 3.2 核心结构化模型

```java
// 1. 统一结构化差标（后续接入 user_account.emp_level 可按职级动态计算）
public record TravelPolicy(
    String cityTier,               // TIER_1 / NEW_TIER_1 / OTHER
    BigDecimal hotelNightlyCap,    // 700 / 550 / 450
    BigDecimal dailyTotalCap,      // 默认 1200
    Set<String> allowedFlightCabins, // 默认 ["ECONOMY"]
    Set<String> allowedTrainSeats,   // 默认 ["SECOND_CLASS"]
    Set<String> allowedPropertyTypes // 默认 ["HOTELS"]
) {}

// 2. 标准化交通候选（12306 / fli 统一映射）
public record TransportCandidate(
    String candidateId, String mode,      // FLIGHT / TRAIN
    String code, String carrier,          // 如 MU5101 / G12
    String departHub, String arriveHub,   // 机场三字码或车站名
    LocalDateTime departTime, LocalDateTime arriveTime,
    int durationMinutes, String seatOrCabin,
    BigDecimal priceCny, String originalCurrency, String sourceTool
) {}

// 3. 标准化酒店候选（stays 映射）
public record HotelCandidate(
    String candidateId, String entityKey, String name, String area,
    BigDecimal nightlyPriceCny, int nights, BigDecimal totalPriceCny,
    Double rating, String propertyType,
    String pricePrecision                 // ROOM_EXACT / LIST_ESTIMATE
) {}

// 4. 落库方案结构化详情（序列化存入 travel_itinerary_plan.plan_detail_json）
public record ItineraryPlanDetail(
    TransportCandidate outbound,
    TransportCandidate inbound,           // 单程行程为 null
    HotelCandidate hotel,                 // 单日往返或酒店降级时为 null
    BigDecimal transportAmount,
    BigDecimal hotelAmount,
    BigDecimal totalAmount,
    String pricingMode,                   // REALTIME / PARTIAL_ESTIMATE / ESTIMATED
    List<String> policyNotes,             // 差标核验结论或超标差额说明
    List<String> memoryHits,              // 命中的避坑/偏好证据（可验证）
    Map<String, Double> scoreBreakdown,   // cost / schedule / duration / memory
    LocalDateTime candidateExpiresAt
) {}
```

### 3.3 确定性过滤、算价、打分与降级规则

1. **前置硬过滤（不合规不入推荐池）**
   - **币种校验**：外币报价不擅自按主观汇率折算（过滤或显式标待换算）。
   - **差标红线**：舱位/席别/房源类型违反 `TravelPolicy` 直接剔除；酒店单晚超 `hotelNightlyCap` 或总价超 `dailyTotalCap * tripDays` 标记超标。
   - **时间合法性**：返程出发早于去程到达直接剔除；单日往返不配酒店，多日行程按 `nights = max(0, tripDays - 1)` 计算住宿晚数。
2. **精确总费用计算**
   - `totalAmount = outbound.priceCny + inbound.priceCny + hotel.nightlyPriceCny * nights`（降级缺酒店时按 `hotelNightlyCap * nights` 给参考上限并标 `PARTIAL_ESTIMATE`）。
3. **可解释评分与 Top 3 多样性**
   - 综合分 = `0.35 * 成本分（距预算余量） + 0.30 * 作息时间分（00:00~06:00 红眼起降与深夜抵达扣分） + 0.25 * 时长效率分（直达与总耗时） + 0.10 * 记忆校准分`。
   - **避坑硬惩罚（Phase B）**：命中用户同城 `AVOID` 情景记忆的酒店/航线直接大幅扣分并写入 `memoryHits`，防止进入首选。
   - **多样性保底**：Top 3 按“性价比优先 / 时间舒适优先 / 备选交通或不同酒店”去重挑选，避免 3 个方案只是同一酒店配 3 个相邻班次。
4. **上游异常与降级矩阵（避免单点拖垮规划）**

| 上游异常场景 | 引擎处理策略 | 输出标记 |
|---|---|---|
| 12306 超出 15 天预售期 | 自动跳过火车票查询，仅基于机票组合 | `policyNotes` 注明“超 15 天暂未放票” |
| `stays` 触发 HTTP 429 / 45s 超时 / 熔断 | 不阻塞规划，交通用实时价 + 酒店按城市差标给参考预算 | `pricingMode = PARTIAL_ESTIMATE` |
| `stays` 无细分房型（`rooms` 为空） | 沿用 `search_hotels` 列表 `display_price` | `pricePrecision = LIST_ESTIMATE` |
| 旺季所有组合均超差标 | 返回最接近上限的 Top 2，显式标红超标项与差额，不自动放行 | 明确提示需特批或调整日期 |
| 全部 MCP 不可用/熔断 | 降级允许 `planTravelAgent` 走原 `save_itinerary_plan_tool` 估价兜底 | `pricingMode = ESTIMATED` |

---

## 4. 存储变更与工具演进

### 4.1 数据库与 Redis 最小增量

- **MySQL `travel_itinerary_plan` 增量列**（无需另建 `ItineraryPlanStore`）：
  ```sql
  ALTER TABLE travel_itinerary_plan
      ADD COLUMN plan_detail_json     JSON        NULL COMMENT '结构化行程明细（交通/酒店/算价/打分/避坑依据）' AFTER plan_summary,
      ADD COLUMN pricing_mode         VARCHAR(32) NOT NULL DEFAULT 'ESTIMATED' COMMENT 'REALTIME / PARTIAL_ESTIMATE / ESTIMATED' AFTER estimated_amount,
      ADD COLUMN candidate_expires_at DATETIME    NULL COMMENT '实时候选报价有效截止时间' AFTER pricing_mode;
  ```
- **PostgreSQL `user_episodic_memory` 增量列（Phase B）**：
  ```sql
  ALTER TABLE user_episodic_memory
      ADD COLUMN polarity VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL',
      ADD CONSTRAINT ck_episodic_polarity CHECK (polarity IN ('AVOID', 'PREFER', 'NEUTRAL'));
  ```
- **Redisson Key 扩展（合入 `FeishuRedisKey`）**：
  - `applebot:planner:candidates:{userId}:{orderNo}:{queryHash}`：序列化后的 `SearchCandidateBundle`，TTL `30m`。
  - 复用 `applebot:mcp:{12306|flight|stays}:*` 防抖/限流/熔断 Key（将 `McpQueryGuardSupport` 抽为独立 Spring Bean 供中间件与 `TravelSearchFacade` 共用）。

### 4.2 工具接口与既有审核瘦身

| 工具 | 变更方式 | 关键入参 / 出参变化 |
|---|---|---|
| `plan_itinerary_options_tool`（**新增主入口**） | 挂载至 `planTravelAgent` | 入参：`order_no`（必填），可选 `transport_pref`（`FLIGHT`/`TRAIN`/`ANY`）、`hotel_area_hint`、`max_options`（默认 3）。出参：已落库 Top 3 方案编号、结构化对比表、降级/避坑提示。 |
| `select_itinerary_plan_tool` | 保持并增强 | 锁定方案并同步 `order_no` / `plan_no` 到 `SessionWorkState`；超期或 `PARTIAL_ESTIMATE` 方案在返回中提示下单前需核价。 |
| `save_itinerary_plan_tool` / `review_itinerary_tool` | 降级为兜底路径 | 引擎生成的实时方案前置已过硬规则与作息评分，直接置 `PASSED`，**不再额外调用 `subjectiveAssessorAgent` 浪费 1 次 LLM**；仅兜底手填方案走 `ObjectiveReviewEngine`（共用统一 `TravelPolicy`）。 |
| `TravelBookingTools`（交棒增强） | 读取已选方案 | 增设只读辅助或由上下文加载已选 `plan_detail_json`：未过 `candidate_expires_at` 时直接按结构化航班/车次/酒店发起 `book_travel_tool`（仍受 Permission ASK 保护）。 |

---

## 5. 与长短期记忆体系的协同方式

为了防止“硬解析自然语言导致否定句误判”，明确区分两类记忆的接入方式：

1. **情景记忆（Deep Path，`pgvector`）→ 确定性进 Java 引擎（Phase B）**
   - `EpisodicMemoryExtractor` 抽取 JSON 增加 `polarity`（`AVOID` / `PREFER` / `NEUTRAL`）。
   - `ItineraryPlannerEngine` 启动前按 `user_id + city + status='ACTIVE'` 且未过期查询实体记录（无需走向量检索，直接走已有索引 `idx_user_episodic_user_city_status`）。
   - 对候选酒店/航司做标准化名称匹配（去空格/括号、子串归一）：命中 `AVOID` 强制降权并把原始记忆时间与内容写入 `memoryHits`，做到 **100% 可复现、可写单测验证**。
2. **长期画像（Hot Path，`UserGoldenProfile`）→ LLM 主导 + 可选轻量结构化标签**
   - 保持 `UserPreferenceMiddleware` 注入自然语言画像给 `planTravelAgent`，由 LLM 处理“离客户近 / 安静 / 预算敏感”等语义软偏好并在 Top 3 中做解释推荐。
   - 如需让品牌偏好进 Java 打分，仅在 `DreamPromptBuilder` 增量输出受控枚举字段（`preferred_transport`、`avoid_red_eye`、`preferred_hotel_brands`、`avoid_hotel_brands`），**严禁在 Java 中对 `summary_text` 做正则猜意图**。

---

## 6. 分阶段实施与验证路径

### 前置必做（写代码前）
- 抓取 `12306` / `fli` / `stays` 三组真实 MCP 响应样本（覆盖正常列表、缺房型、外币、超 15 天、429 软错误），固化为 `src/test/resources/planner/` 夹具，以此定稿 `SearchResultConverter` 容错逻辑。

### 阶段 A：确定性算价与真实数据闭环（核心高收益）
1. 下沉 `McpQueryGuardSupport` 为共享风控组件，落地 `TravelSearchFacade`、`SearchResultConverter` 与 Redis `SearchCandidateStore`。
2. 抽取共享 `TravelPolicy` 与配置项，统一规划引擎、`ObjectiveReviewEngine` 及三个 `QueryGuardMiddleware` 的差标口径。
3. 执行 MySQL `travel_itinerary_plan` 增量 DDL，落地 `ItineraryPlannerEngine` 与 `plan_itinerary_options_tool`，同步瘦身 `apple-prompts.yaml` 中 `plan` / `booking` 角色提示词。
4. 补齐单元测试：差标过滤、总价与间夜计算、时间倒挂拦截、15 天/429 降级、TTL 过期判断与结构化交棒下单。

### 阶段 B：记忆可验证加权（按需叠进）
1. 执行 PostgreSQL `user_episodic_memory.polarity` 增量 DDL，更新 `EpisodicMemoryExtractor` 抽取与冲突仲裁提示词。
2. 在 `ItineraryPlannerEngine` 接入同城 `AVOID` / `PREFER` 实体匹配与 `memoryHits` 证据输出。
3. （可选）在 `DreamPromptBuilder` 增补枚举型结构化偏好标签，并在 `evaluation/` 下新增评测用例验证避坑拦截率与差标零违规率。
