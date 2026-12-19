# AppleBot 长短期记忆体系升级设计

> **基线**：AgentScope 2.0.3 (`agentscope-harness`) · MySQL 8.0 · PostgreSQL (`pgvector`) · Redisson 3.52.0  
> **目标**：在不新增存储组件的前提下，修复当前短期记忆重复压缩与跨轮失忆隐患，并将长期记忆从“单一偏好画像”升级为 **Hot Path + Deep Path 双通道**。

---

## 1. 现状痛点与升级目标

| 维度 | 当前实现与问题 | 升级后方案 |
|---|---|---|
| **短期跨轮历史** | `ConversationHistoryMiddleware` 每轮加载最多 50 轮（100 条消息）并 `delete` `RedisAgentStateStore`；超过 25 轮后每轮都会重复触发 Harness 默认 `CompactionConfig(triggerMessages=50)`，白烧 Token | **持久化滚动摘要**：MySQL `chat_session` 维护 `running_summary` + 水位线，每轮仅加载 `摘要 + 最近 8 轮`；超阈值由轻量模型异步增量压缩 |
| **短期跨轮工作态** | 普通新消息清空 `AgentStateStore`，导致前序 `order_no`/`plan_no`/多意图 `TaskList` 丢失 | **Session Working State 黑板**：Redis Hash 独立存当前会话关键业务槽位与未完任务，每轮瞬时注入 |
| **单轮大工具结果** | Harness 默认 `ToolResultEviction(80K)` 阈过高且默认写本地 `large_tool_results/`，多节点不可读 | MCP 后置中间件裁剪冗余字段；若保留驱逐，切至 `RemoteFilesystemSpec(JdbcStore)` 或关闭本地落盘 |
| **长期记忆范围** | 仅有面向差旅偏好的 `UserGoldenProfile`（Hot Path），缺少城市避坑、客户地址等情景/实体记忆 | **Hot + Deep 双通道**：Hot Path 保留现有 MySQL + Dreaming；Deep Path 复用现有 `pgvector` 按需召回情景/实体记忆 |

> **事实库与记忆库边界**：差旅单号、审批状态、已订订单、公司差标**一律查确定性 MySQL 业务库/规则库**；长期记忆仅承载个人偏好、历史避坑经历、客户常去地点与个人惯例。

---

## 2. 总体架构图

```mermaid
flowchart TD
    U["飞书单聊消息 / 控制指令"] --> FC["FeiShuChannel"]
    FC --> STM_MW["ConversationHistoryMiddleware"]
    FC --> WS_MW["SessionWorkStateMiddleware"]
    FC --> LTM_MW["UserPreferenceMiddleware (Hot Path)"]
    FC --> EPI_TOOL["recall_travel_experience (Deep Path)"]

    subgraph STM["短期记忆层 (Working Memory)"]
        STM_MW --> MY_SESS[("MySQL: chat_session / chat_turn")]
        WS_MW --> RD_WS[("Redisson Hash: workstate")]
        SUM_JOB["AsyncRollingSummaryWorker (轻量模型)"] --> MY_SESS
    end

    subgraph LTM["长期记忆层 (Long-Term Memory)"]
        LTM_MW --> RD_GOLD[("Redisson: golden profile")]
        RD_GOLD -.->|回源| MY_LTM[("MySQL: user_memory_note / user_golden_profile")]
        DREAM["DreamingScheduler (既有防抖做梦)"] --> MY_LTM
        EPI_JOB["AsyncEpisodicExtractor (轻量模型 + MemorySafetyFilter)"] --> PG_EPI[("PostgreSQL pgvector: user_episodic_memory")]
        EPI_TOOL --> PG_EPI
    end
```

### 单轮读写时序

```mermaid
sequenceDiagram
    participant U as 飞书用户
    participant MW as 短期/热记忆中间件
    participant AG as Master / SubAgent
    participant MY as MySQL
    participant RD as Redisson
    participant PG as PostgreSQL / pgvector

    U->>MW: 发送业务消息
    MW->>MY: 读 running_summary + 最近8轮 chat_turn
    MW->>RD: 读 workstate 黑板 + golden profile
    MW->>AG: 注入摘要/滑窗/黑板/热画像
    opt 规划或预订需参考历史避坑/客户地点
        AG->>PG: recall_travel_experience(city, query)
        PG-->>AG: Top-K 情景记忆（余弦相似度 x 时间衰减）
    end
    AG-->>U: 流式卡片回复
    AG->>RD: 后置更新 workstate（order_no/plan_no/tasks）
    AG->>MY: 落库本轮 chat_turn
    Note over MY,PG: 异步后台：未摘要轮次 > 12 触发滚动摘要，会话闲置触发情景抽取入 pgvector
```

---

## 3. 核心架构设置

### 3.1 存储职责划分（明确区分 MySQL / pgvector / Redisson）

| 存储引擎 | 承担表 / Key | 职责 | 对应脚本 |
|---|---|---|---|
| **MySQL** (`apple_bot`) | `chat_session`（新增摘要与水位字段）、`chat_turn`、`user_memory_note`、`user_golden_profile`、`user_memory_dream_log`、`agentscope_store`(可选) | 短期滚动摘要与原始对话、长期 Hot Path 偏好账本与黄金画像、做梦审计日志 | [01_mysql_memory_upgrade.sql](../sql/improve-long&short-memory/01_mysql_memory_upgrade.sql) |
| **PostgreSQL + pgvector** (`apple_bot`) | `user_episodic_memory`（`vector(1536)` + HNSW 索引） | 长期 Deep Path：情景避坑、客户/地点实体关系、个人惯例向量检索 | [02_pgvector_episodic_memory.sql](../sql/improve-long&short-memory/02_pgvector_episodic_memory.sql) |
| **Redisson** | `applebot:stm:workstate:{sessionId}`、`applebot:stm:summary:lock:{sessionId}`、`applebot:ltm:episodic:lock:{userId}` 及既有 `applebot:ltm:*` | 会话黑板热态（TTL 24h）、黄金画像缓存、异步摘要/抽取分布式锁 | 枚举扩展 `FeishuRedisKey` |

### 3.2 AgentScope 2.0.3 Harness 配置调整

- **关闭或调优默认压缩**：`ConversationHistoryMiddleware` 接管跨轮滑窗后，Master 与子智能体显式配置 `CompactionConfig.builder().model(fastModel).triggerMessages(30).keepMessages(12).flushBeforeCompact(false).offloadBeforeCompact(false).build()`，仅作为单轮超长工具调用的兜底保护。
- **大工具结果治理**：关闭默认本地落盘驱逐（`.disableToolResultEviction()`）改为 MCP 后置裁剪 + Redis 候选旁路；若需开启原生驱逐跨节点共享，须配合 `agentscope-extensions-mysql` 的 `JdbcStore` + `RemoteFilesystemSpec(IsolationScope.USER)`（注意：若启用 2.0.3 原生 `MemoryConsolidator`，需用装饰器屏蔽其全局 `["memory","consolidation"]/watermark` 键以规避跨用户串水位 Bug）。
- **连接池调整**：[PgVectorConfig.java](../../src/main/java/com/example/AppleBot/config/PgVectorConfig.java) 的 `maximumPoolSize` 建议从 `5` 提升至 `10~15`，避免 Deep Path 检索与 L2 意图向量查询争抢连接。

### 3.3 多智能体读写权限矩阵

| 智能体 | 短期摘要 + 滑窗 | Session 黑板 | Hot Path 偏好 | Deep Path 情景记忆 |
|---|---|---|---|---|
| `masterAgent` | 读（中间件） | 读 + 写（任务/单号） | 读 + 写（既有工具） | 读（可选） |
| `travelOrderAgent` | 继承轮次上下文 | 读 + 写（`order_no`/城市日期） | 只读 | 不挂载 |
| `planTravelAgent` | 继承轮次上下文 | 读 + 写（`plan_no`） | 只读 | **按需召回工具** |
| `bookingAgent` | 继承轮次上下文 | 读 + 写（`booking_no`） | 只读 | **按需召回工具** |
| `consultAgent` | 继承轮次上下文 | 只读 | 不挂载 | 不挂载 |

### 3.4 Nacos 核心配置项

```yaml
apple:
  conversation:
    recent-window-turns: 8        # 每轮注入原文的最近轮数（替代原 50）
    summary-trigger-turns: 12     # 未摘要 COMPLETED 轮次超过此值触发异步滚动摘要
    summary-max-chars: 500        # 滚动摘要最大字数
    summary-model: qwen-flash     # 滚动摘要轻量模型
  memory:
    episodic-enabled: true        # Deep Path 总开关
    episodic-top-k: 3             # 单次召回上限
    episodic-min-score: 0.72      # 综合得分门槛
    episodic-decay-lambda: 0.015  # 时间衰减系数（约 46 天半衰期）
```

---

## 4. 核心模块出入参数定义

### 4.1 短期滚动摘要服务（`SessionSummaryService`）

- **触发时机**：`finishTurn` 完成且 `count(id > summary_upto_turn_id) >= summaryTriggerTurns` 时，异步投递独立线程池，持 `applebot:stm:summary:lock:{sessionId}` 执行。

| 方向 | 字段名 | 类型 | 说明 |
|---|---|---|---|
| **入参** | `userId` | `Long` | 租户隔离校验 |
| **入参** | `sessionId` | `String` | 目标业务会话 ID |
| **入参** | `keepRecentTurns` | `int` | 保留原文不压缩的尾部轮数（默认 8） |
| **出参** | `updated` | `boolean` | 是否成功推进水位并更新 MySQL（乐观锁冲突返回 `false`） |
| **出参** | `newSummary` | `String` | 合并后的最新滚动摘要（`<= 500` 字） |
| **出参** | `newUptoTurnId` | `long` | 新水位线（对应被压缩最后一条 `chat_turn.id`） |

### 4.2 短期会话黑板（`SessionWorkStateStore`）

- **存储形态**：Redisson `RMap<String, String>`，Key 为 `applebot:stm:workstate:{sessionId}`，TTL 24h；`/new` 切会话自动隔离，每轮 `onReasoning` 格式化为 `<session_working_state>` 瞬时注入。

| 操作 | 入参 | 出参 / 存储字段 |
|---|---|---|
| `merge(sessionId, patch)` | `sessionId: String`, `patch: Map<String, String>` | 增量合并并刷新 TTL；支持字段：`order_no`, `plan_no`, `origin_city`, `dest_city`, `start_date`, `end_date`, `ongoing_tasks` |
| `load(sessionId)` | `sessionId: String` | `SessionWorkState`（空会话返回空对象，不抛异常） |
| `clear(sessionId)` | `sessionId: String` | 删除黑板 Key |

### 4.3 长期情景记忆异步抽取（`EpisodicMemoryExtractor`）

- **触发时机**：会话静默防抖（复用 Redisson ZSet 调度）或定时扫描 `chat_turn.id > chat_session.episodic_upto_turn_id`。先过轻量模型抽取 JSON，再逐条经 `MemorySafetyFilter.sanitizeAndCheck` 脱敏防投毒后调用 DashScope `text-embedding-v4`（1536 维）写入 PostgreSQL `user_episodic_memory`。

| 方向 | 字段名 | 类型 | 说明 |
|---|---|---|---|
| **入参** | `userId` | `Long` | 员工 ID |
| **入参** | `sessionId` | `String` | 来源会话 ID |
| **入参** | `turns` | `List<ChatTurn>` | 待抽取的增量已完成轮次 |
| **出参（单条抽取结果）** | `memoryType` | `String` | `EPISODIC` / `ENTITY` / `PROCEDURAL` |
| **出参** | `city` | `String` | 可选，标准中文城市名（如 `深圳`） |
| **出参** | `entityName` | `String` | 可选，酒店/客户/园区/航司名称 |
| **出参** | `content` | `String` | 精简事实（`<= 300` 字，禁止写入订单号/差标金额等事实库数据） |
| **出参** | `importance` | `int` | `1~5`（`< 2` 直接丢弃不入库） |
| **出参** | `ttlDays` | `Integer` | 可选，临时事件有效天数（如装修中设 30 天；`null` 为长期有效） |

### 4.4 长期情景记忆召回工具（`@Tool recall_travel_experience`）

- **挂载位置**：`planTravelAgent`、`bookingAgent`（由模型在规划方案、选酒店/航线前按需调用，不污染闲聊与政策咨询）。
- **混合重排公式**：`final_score = 0.75 * (1 - cosine_distance) + 0.25 * exp(-lambda * age_days)`，过滤 `status = 'ACTIVE'` 且 `(expires_at IS NULL OR expires_at > NOW())`，返回文本统一包裹 `<untrusted_episodic_memory>` 防注入。

| 方向 | 参数名 | 类型 | 必填 | 说明 |
|---|---|---|---|---|
| **入参** | `ctx` | `RuntimeContext` | 是（框架注入） | 提供 `userId`，强制按当前用户隔离查询 |
| **入参** | `query` | `String` | 是 | 检索意图描述（如“深圳南山酒店避坑”“拜访客户常住区域”） |
| **入参** | `city` | `String` | 否 | 目的城市名，传入时优先按城市过滤，未命中再退化全局向量召回 |
| **入参** | `top_k` | `Integer` | 否 | 返回条数，默认 3，上限 5 |
| **出参** | 返回值 | `String` | - | 包裹在 `<untrusted_episodic_memory>` 中的 Top-K 列表（含类型、城市、实体、记录日期与事实摘要）；无命中返回明确空提示 |

### 4.5 飞书用户可控指令扩展

| 指令 | 行为变更 |
|---|---|
| `/prefs` | 展示 Hot Path 黄金画像 + 最近 5 条生效中的 Deep Path 情景记忆摘要 |
| `/forget` | 原逻辑清空 MySQL 偏好 + Redis 缓存外，同步将 PostgreSQL `user_episodic_memory` 标记 `DELETED` |
| `/forget <城市或关键词>` | 按城市/实体精准逻辑删除对应情景记忆，不误伤其他通用偏好 |

---

## 5. 分步实施建议

1. **阶段 A（短期记忆止血）**：执行 [01_mysql_memory_upgrade.sql](../sql/improve-long&short-memory/01_mysql_memory_upgrade.sql) → 落地 `SessionSummaryService` 与 `SessionWorkStateStore` → 改造 `ConversationHistoryMiddleware`（滑窗降至 8 轮）并显式收紧 `CompactionConfig`。
2. **阶段 B（长期 Deep Path 落地）**：执行 [02_pgvector_episodic_memory.sql](../sql/improve-long&short-memory/02_pgvector_episodic_memory.sql) → 落地 `EpisodicMemoryExtractor`（复用 `MemorySafetyFilter`）与 `recall_travel_experience` 工具挂载到 `planTravelAgent`/`bookingAgent`。
3. **阶段 C（治理与观测）**：扩展 `/prefs`、`/forget` 覆盖情景记忆，补充定期过期清理任务与摘要/召回命中率日志打点。
