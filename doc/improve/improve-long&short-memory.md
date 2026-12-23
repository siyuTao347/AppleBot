# AppleBot 长短期记忆体系升级设计

> **基线**：AgentScope 2.0.3 (`agentscope-harness`) · MySQL 8.0 · PostgreSQL (`pgvector`) · Redisson 3.52.0  
> **目标**：在不新增存储组件的前提下，修复当前短期记忆重复压缩与跨轮失忆隐患，并将长期记忆从“单一偏好画像”升级为 **Hot Path + Deep Path 双通道**。

---

## 1. 现状痛点与升级目标

| 维度 | 当前实现与问题 | 升级后方案 |
|---|---|---|
| **短期跨轮历史** | `ConversationHistoryMiddleware` 每轮加载最多 50 轮（100 条消息）并 `delete` `RedisAgentStateStore`；超过 25 轮后每轮都会重复触发 Harness 默认 `CompactionConfig(triggerMessages=50)`，白烧 Token | **分段摘要与滑窗**。MySQL 保存分段目录、水位和原始问答。默认保留最近 8 轮，积压时最多加载 12 轮，超出滑窗的未摘要问答可分页回查 |
| **短期跨轮工作态** | 普通新消息清空 `AgentStateStore`，导致前序 `order_no`/`plan_no`/多意图 `TaskList` 丢失 | **Session Working State 黑板**：Redis Hash 独立存当前会话关键业务槽位与未完任务，每轮瞬时注入 |
| **单轮大工具结果** | Harness 默认 `ToolResultEviction(80K)` 阈过高且默认写本地 `large_tool_results/`，多节点不可读 | MCP 后置中间件裁剪冗余字段；若保留驱逐，切至 `RemoteFilesystemSpec(JdbcStore)` 或关闭本地落盘 |
| **长期记忆范围** | 仅有面向差旅偏好的 `UserGoldenProfile`（Hot Path），缺少城市避坑、客户地址等情景/实体记忆 | **Hot + Deep 双通道**：Hot Path 保留现有 MySQL + Dreaming；Deep Path 复用现有 `pgvector` 按需召回情景/实体记忆 |

> **事实库与记忆库边界**：差旅单号、审批状态、已订订单、公司差标**一律查确定性 MySQL 业务库/规则库**；长期记忆仅承载个人偏好、历史避坑经历、客户常去地点与个人惯例。

---

## 2. 总体架构图

```text
+--------------------------------------------------------------------------------------------------+
| 飞书接入层 (FeiShuChannel): 飞书单聊消息 / 控制指令 (/new, /resume, /prefs, /pref, /forget [词]) |
+--------------------------------------------------------------------------------------------------+
                   |                                                          |
                   v                                                          v
+-- 短期记忆层 (Working Memory) -----------------+  +-- 长期记忆层 (Long-Term Memory: Hot + Deep) -+
|                                                |  |                                              |
| [ConversationHistoryMiddleware (order=200)]    |  | [Hot Path: UserPreferenceMiddleware (20)]    |
|    |-> Redisson: AgentStateStore (24h 热态)    |  |    |-> Redisson: golden profile (30m 缓存)   |
|    +-> MySQL: chat_session / chat_turn (永久)  |  |    +-> 回源 MySQL: user_golden_profile       |
|            ^                                   |  |            ^                                 |
|            | 满12轮异步压旧4轮留近8轮          |  |            | 静默5m防抖合并 + 冲突仲裁       |
|   [SessionSummaryService (轻量模型 + 锁)]      |  |   [DreamingScheduler + MemoryDreamingSvc]    |
|                                                |  |            ^                                 |
| [SessionWorkStateMiddleware (order=25)]        |  |   MySQL: user_memory_note (碎片账本)         |
|    |-> Redisson Hash: workstate (轮内高频读写) |  |                                              |
|    +-> 轮末 finishTurn 捎带刷盘 / 冷启动回源   |  | [Deep Path: @Tool recall_travel_experience]  |
|            |                                   |  |    |-> 仅挂载 planTravelAgent / bookingAgent |
|            v                                   |  |    v                                         |
|   MySQL: chat_session.work_state_json (永久)   |  |   PostgreSQL pgvector: user_episodic_memory  |
|   (持久化业务槽位，ongoing_tasks 仅留Redis 24h)|  |            ^                                 |
|                                                |  |            | 静默5m防抖 -> 抽取+安全过滤     |
| [McpQueryGuardSupport (order=10)]              |  |            | -> 双路查重 -> NOOP/ADD/UPDATE/ |
|    +-> 16K 原地截断大工具结果 (关闭本地驱逐)   |  |            |    SUPERSEDE 仲裁入库           |
|                                                |  |   [EpisodicMemoryScheduler + Extractor]      |
+------------------------------------------------+  +----------------------------------------------+
```

### 单轮读写时序

```text
 飞书用户        中间件/工具        Master / SubAgent        MySQL            Redisson        PostgreSQL
(FeiShuCh)      (STM / LTM)        (多智能体编排)         (apple_bot)       (热态/黑板/锁)    (pgvector)
    |                 |                   |                    |                  |                |
    | 1. 发送业务消息 |                   |                    |                  |                |
    |---------------->|                   |                    |                  |                |
    |                 | 2. 权限、输入大小和注入检查通过后读热态 AgentState        |                |
    |                 |---------------------------------------------------------->|                |
    |                 | 3. 查分段目录和水位，回填黑板，冷启动加载近期问答        |                |
    |                 |--------------------------------------->|                  |                |
    |                 | 4. 路由参考精简历史，模型按预算读取摘要、滑窗和黑板      |                |
    |                 |------------------>|                    |                  |                |
+-- [opt 规划或预订需参考历史避坑/客户地点] -------------------------------------------------------+
    |                 |                   | 5. recall_travel_experience(city, query)               |
    |                 |                   |------------------------------------------------------->|
    |                 |                   | 6. Top-K 情景记忆 (0.75*余弦 + 0.25*时间衰减)          |
    |                 |                   |<.......................................................|
+--------------------------------------------------------------------------------------------------+
    |                 |                   | 7. 流式卡片回复    |                  |                |
    |<....................................|                    |                  |                |
    |                 |                   | 8. 工具/主控轮内写黑板(标 _dirty) & 保存运行热态       |
    |                 |                   |-------------------------------------->|                |
    |                 |                   | 9. finishTurn 落库 chat_turn + 捎带刷盘 work_state_json|
    |                 |                   |------------------->|                  |                |
    |                 |                   |                    |                  |                |
== 异步后台 (不阻塞用户回复) =======================================================================
    |  * 短期分段摘要  未摘要 COMPLETED 轮次 >= 12 -> 抢锁 -> 留近8轮 -> 同一事务写分段并推进水位
    |  * 长期情景抽取: 静默 5m 防抖到期 -> 抢锁 -> 抽取+安全过滤 -> 双路查重(同城同实体 / 余弦>=0.80)
    |                  -> 未命中直插 / 命中做 NOOP|ADD|UPDATE|SUPERSEDE 仲裁 -> 写 pgvector + 推水位线
```

---

## 3. 核心架构设置

### 3.1 存储职责划分（明确区分 MySQL / pgvector / Redisson）

| 存储引擎 | 承担表 / Key | 职责 | 对应脚本 |
|---|---|---|---|
| **MySQL** (`apple_bot`) | `chat_session`、`chat_summary_segment`、`chat_turn`、`user_memory_note`、`user_golden_profile`、`user_memory_dream_log`、`agentscope_store`(可选) | 短期分段摘要与原始对话、长期 Hot Path 偏好账本与黄金画像、做梦审计日志 | [01_mysql_memory_upgrade.sql](../sql/improve/improve-long&short-memory/01_mysql_memory_upgrade.sql) 和 [short_memory_mysql.sql](../sql/improve/improve-short-memory/short_memory_mysql.sql) |
| **PostgreSQL + pgvector** (`apple_bot`) | `user_episodic_memory`（`vector(1536)` + HNSW 索引） | 长期 Deep Path：情景避坑、客户/地点实体关系、个人惯例向量检索 | [02_pgvector_episodic_memory.sql](../sql/improve/improve-long&short-memory/02_pgvector_episodic_memory.sql) |
| **Redisson** | `applebot:stm:workstate:{sessionId}`、`applebot:stm:summary:lock:{sessionId}`、`applebot:ltm:episodic:lock:{userId}` 及既有 `applebot:ltm:*` | 会话黑板热态（TTL 24h）、黄金画像缓存、异步摘要/抽取分布式锁 | 枚举扩展 `FeishuRedisKey` |

### 3.2 AgentScope 2.0.3 Harness 配置调整

- 主控先检查访问权限、输入大小和直接注入，再加载历史和执行意图路由。拒绝的普通请求标为 `REJECTED`，不参加历史回放和摘要。L3 读取最近 6 条对话、精简目录和黑板，仅用于理解指代。
- 主控和四个子智能体使用 `ContextBudgetMiddleware`。关闭 Harness 默认压缩与本地工具驱逐，在临时注入参考资料之前调用 AgentScope 的 `ConversationCompactor`。原始消息达到 30 条或预估占预算 70% 时，按完整轮次压缩旧历史，保留当前请求及工具配对，不将回查正文或黑板写回热态。
- 单个工具结果正文最多保留 16,000 字符，累计最多保留输入预算数值的一半且不超过 32,000 字符。输入量取框架估算和 UTF-8 序列化字节数折半的较大值，另计工具定义。L3 和分段摘要也在调用模型前检查预算。超限时按整轮移除最早历史，再移除可选参考资料。当前请求和必要上下文仍超限时停止调用。
- 单份 Redis `AgentState` 超过 512 KiB 时只在副本中裁剪旧轮次和工具输出。仍超限会拒绝写入，保留上一次成功保存的断点。
- **连接池调整**：[PgVectorConfig.java](../../src/main/java/com/example/AppleBot/config/PgVectorConfig.java) 的 `maximumPoolSize` 建议从 `5` 提升至 `10~15`，避免 Deep Path 检索与 L2 意图向量查询争抢连接。

### 3.3 多智能体读写权限矩阵

| 智能体 | 短期摘要 + 滑窗 | Session 黑板 | Hot Path 偏好 | Deep Path 情景记忆 |
|---|---|---|---|---|
| `masterAgent` | 读（中间件） | 读 + 写（任务/单号） | 读 + 写（既有工具） | 读（可选） |
| `travelOrderAgent` | 继承轮次上下文 | 读 + 写（`order_no`/城市日期） | 只读 | 不挂载 |
| `planTravelAgent` | 继承轮次上下文 | 读 + 写（`plan_no`） | 只读 | **按需召回工具** |
| `bookingAgent` | 继承轮次上下文 | 读 + 写（`booking_no`、`booking_nos`） | 只读 | **按需召回工具** |
| `consultAgent` | 继承轮次上下文 | 只读 | 不挂载 | 不挂载 |

### 3.4 Nacos 核心配置项

```yaml
apple:
  conversation:
    recent-window-turns: 8        # 压缩时保留最近 8 轮
    summary-trigger-turns: 12     # 未摘要的已完成轮次达到阈值后分段
    summary-max-chars: 160        # 每个新分段的索引字数上限
    summary-model: qwen-flash
    max-input-tokens: 32768       # 估算输入上限，模型有更小窗口时还会为输出预留空间
  memory:
    episodic-enabled: true        # Deep Path 总开关
    episodic-top-k: 3             # 单次召回上限
    episodic-min-score: 0.72      # 综合得分门槛
    episodic-decay-lambda: 0.015  # 时间衰减系数（约 46 天半衰期）
```

---

## 4. 核心模块出入参数定义

### 4.1 短期分段摘要与回查

- 轮次完成后异步检查 `COMPLETED` 积压。默认满 12 轮时保留最新 8 轮，每批最多处理 20 轮，每次任务最多连续处理 3 批。每分钟扫描一次积压，每次最多选取 32 个会话，补偿排队失败、锁冲突和服务重启。
- 同会话加锁，生成摘要最多尝试两次。输出为空、被拦截或模型异常且重试失败时，仅写入带轮数的占位索引。`chat_summary_segment` 写入与 `chat_session` 版本及水位更新在同一事务提交。事务失败保留原水位。
- 主控默认看到最新 12 段的目录。`list_history_segments` 向前翻页，`recall_history` 每轮最多调阅两段，每段最多 20 轮、8,000 字符。`recall_pending_history` 从本轮开始时的水位向后翻页，每页最多 8 轮，每条提问和回答各取前 480 字。回查限定当前用户、会话和已完成轮次。
- 主控从确认或追问恢复时重新加载目录并按需回填黑板，保留框架挂起的工具调用。

### 4.2 短期会话黑板（`SessionWorkStateStore`）

- 每个会话在 `applebot:stm:workstate:{sessionId}` 下维护一份黑板，Redis TTL 为 24 小时。`active_order_no` 指向当前差旅单，`orders` 以单号为键保存各单的方案、预订、城市和日期。`ongoing_tasks` 属于整个会话，只保存在 Redis。
- 工具在会话锁内按 `order_no` 合并对应单据的字段。依次处理 A、B、A 时，切回 A 后可继续使用 A 的原有信息。每单独立保留最近 8 个预订号，取消时按差旅单号和预订号移除对应记录，保留当前活跃单。
- 用户明确切回已记录的差旅单时，主控可调用 `switch_session_order`。该工具仅切换本会话的活跃单，不修改业务订单。意图路由和 `<session_working_state>` 仅展示活跃单详情及最多 8 个其他单号。未展示的订单仍保留在集合中。
- 轮末把变更后的整份业务快照写入 `chat_session.work_state_json`。主控冷启动时按需回填。原有单订单 Redis Hash 和 MySQL JSON 均可读取，下次业务变更后写入新格式。

```json
{
  "active_order_no": "TRV-A",
  "orders": {
    "TRV-A": {"dest_city": "上海", "plan_no": "PLN-A", "booking_nos": ["BKG-1", "BKG-2"]},
    "TRV-B": {"dest_city": "成都", "plan_no": "PLN-B"}
  }
}
```

### 4.3 长期情景记忆异步抽取与写时冲突仲裁（`EpisodicMemoryExtractor`）

- **触发时机**：会话静默防抖（复用 Redisson ZSet 调度）或定时扫描 `chat_turn.id > chat_session.episodic_upto_turn_id`。先由轻量模型抽取 JSON，再逐条经 `MemorySafetyFilter.sanitizeAndCheck`（脱敏防投毒）与单据号边界拦截，随后批量调用 DashScope `text-embedding-v4`（1536 维）并执行**写时冲突消解**后写入 PostgreSQL `user_episodic_memory`。
- **写时冲突消解流程（避免盲写导致召回歧义与同义重复）**：
  1. **批量预计算向量**：对本批抽取出的候选记忆一次性批量计算 Embedding（后续走 `ADD` / `SUPERSEDE` 直接复用，避免重复向量化）。
  2. **双路初筛疑似冲突旧记忆（最多取 3~5 条）**：仅查询 `user_id = 当前用户 AND status = 'ACTIVE' AND (expires_at IS NULL OR expires_at > NOW())` 的记录，合并两路召回：
     - **同城同实体路**：`entity_name = ? AND (city = ? OR city IS NULL OR ? IS NULL)`（限定同城防止“全季/亚朵”等连锁品牌跨城误伤）；
     - **语义高相似路**：`1 - (embedding <=> ?::vector) >= 0.80` 的 Top-3（兜底实体名写法略有差异，如“深圳XX酒店”与“XX大酒店”）。
  3. **零开销快路径（约 80%~90% 场景）**：未命中任何候选旧记忆时，直接复用已算向量执行 `INSERT`，不触发二次模型调用。
  4. **轻量模型小仲裁（命中 1~5 条候选时）**：输入「1 条新候选 + 命中的旧记忆列表」，返回以下 4 种动作之一：

| 仲裁动作 | 适用场景 | 落库执行方式 |
|---|---|---|
| **`NOOP`** | 语义重复（如“隔音差”与“晚上吵”） | 跳过插入，仅刷新命中旧记录的 `updated_at` |
| **`ADD`** | 同实体但不冲突的新维度，或需独立过期时间（如长期“有免费早餐”+ 临时“年底前施工 `ttlDays`”） | 复用已算向量直接新增，与旧记录并存 |
| **`UPDATE`** | 需合并为一条更完整的事实（如补充细节或限定条件） | 合并文本二次过 `MemorySafetyFilter` 与单据号拦截、重算向量与 `content_hash`；采用「下线旧行 + `ON CONFLICT (user_id, content_hash) DO UPDATE` 写新行」避免原地改哈希撞唯一键 |
| **`SUPERSEDE`** | 事实更新或观点反转（如从“避坑”改为“装修完成推荐”、客户搬迁） | 将旧行标为 `SUPERSEDED`（不愿扩表约束时可退化复用 `EXPIRED`），再复用已算向量写入新记录 |

- **仲裁安全约束**：
  - 仲裁输出的 `targetIds` 必须强校验属于本次查出的候选 ID 白名单，且下线 SQL 强制带 `WHERE id = ? AND user_id = ?` 防止幻觉删错或跨租户越权；
  - 若采用独立 `SUPERSEDED` 状态，需同步扩展 PostgreSQL `user_episodic_memory.ck_episodic_status` 约束为 `('ACTIVE', 'EXPIRED', 'DELETED', 'SUPERSEDED')`。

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
| **出参（仲裁结果，命中时）** | `action` | `String` | `NOOP` / `ADD` / `UPDATE` / `SUPERSEDE` |
| **出参（仲裁结果，命中时）** | `targetIds` | `List<Long>` | 仅限本次候选集内的待刷新或待下线旧记录 ID |
| **出参（仲裁结果，命中时）** | `mergedContent` | `String` | 仅 `UPDATE` 时返回合并后的最新事实文本（`<= 300` 字） |

### 4.4 长期情景记忆召回工具（`@Tool recall_travel_experience`）

- **挂载位置**：`planTravelAgent`、`bookingAgent`（由模型在规划方案、选酒店/航线前按需调用，不污染闲聊与政策咨询）。
- **混合重排公式**：`final_score = 0.75 * (1 - cosine_distance) + 0.25 * exp(-lambda * age_days)`，过滤 `status = 'ACTIVE'` 且 `(expires_at IS NULL OR expires_at > NOW())`，返回文本统一包裹 `<untrusted_episodic_memory>` 防注入。
- **召回端冲突兜底**：每条结果标注最近更新日期（`updated_at`），并在前置提示中显式声明「若同一酒店/客户/路线存在多条矛盾经验，严格以日期更新的一条为准，忽略旧判断」。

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

1. **阶段 A（短期记忆止血）**：执行 [01_mysql_memory_upgrade.sql](../sql/improve/improve-long&short-memory/01_mysql_memory_upgrade.sql) → 落地 `SessionSummaryService` 与 `SessionWorkStateStore` → 改造 `ConversationHistoryMiddleware`（接入分段摘要表和按需回查）并启用上下文预算。
2. **阶段 B（长期 Deep Path 落地）**：执行 [02_pgvector_episodic_memory.sql](../sql/improve/improve-long&short-memory/02_pgvector_episodic_memory.sql) → 落地 `EpisodicMemoryExtractor`（复用 `MemorySafetyFilter` 并内置双路查重 + `NOOP/ADD/UPDATE/SUPERSEDE` 写时冲突仲裁）与 `recall_travel_experience` 工具挂载到 `planTravelAgent`/`bookingAgent`。
3. **阶段 C（治理与观测）**：扩展 `/prefs`、`/forget` 覆盖情景记忆，补充定期过期清理任务与摘要/召回命中率日志打点。
