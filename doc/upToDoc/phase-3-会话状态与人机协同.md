# P3 · 会话状态与人机协同

## 目标

会话可续跑、可中断、可跨重启恢复；需要用户补充信息或确认高风险操作时，用飞书卡片完成交互。

## 1. 状态：从“手工存取”到“框架托管”

1.0 为了续跑，自建了 `SessionPersistenceHook`、`ActiveAgentPersistenceHook`、`PendingToolSessionStore`、`MultiIntentPlanSessionStore`、`ReviewResultSessionStore`，并在中断路径手动补存 memory。

2.0：Agent 配置 `stateStore(...)` 后，每次 `call/streamEvents` 按 `RuntimeContext` 的 `(userId, sessionId)` 自动加载与保存 `AgentState`（对话上下文、任务清单、权限上下文、挂起的工具调用）。

| 1.0 存储 | 2.0 |
|---|---|
| `MysqlSession`（`agentscope_session` 表） | `MysqlAgentStateStore(dataSource, db, table, ...)`（用法见 `ai-framework/agentscope2` 的 `MemoryDistributeDemo`） |
| Session / ActiveAgent / PendingTool / Plan 持久化 Hook | 删除，`AgentState` 自带 |
| `ReviewResultSessionStore`（业务中间结果） | 保留为业务数据：写业务表或自定义 `State` 存入 `AgentStateStore` |
| 中断后手动补存 memory | 删除 **【POC】** 验证中断路径下状态是否已自动保存 |

**集群一致性**：子智能体（ReActAgent）配置 `conflictPolicy(ConflictPolicy.FAIL)`，并发写同一会话时显式失败而非静默覆盖（默认 `OVERWRITE`）。`HarnessAgent.Builder` 未暴露该方法，Master 依赖 P5 的分布式 TurnGate 保证单写 **【POC】**。

## 2. 两类人机协同

| 类型 | 触发 | 机制 | 场景 |
|---|---|---|---|
| **补充信息** | LLM 主动调用 `ask_user` | 工具抛 `ToolSuspendException` → 返回 `GenerateReason.TOOL_SUSPENDED` | 缺出发日期、多方案选择、表单填写 |
| **操作确认** | 框架在执行危险工具前拦截 | Permission ASK → `RequireUserConfirmEvent` → `GenerateReason.PERMISSION_ASKING` | 出票、订房、提交审批、取消已审批单 |

**为什么拆成两类**：1.0 中“确认预订”也靠提示词让 LLM 先 `ask_user`，LLM 偶尔会跳过确认直接下单。2.0 的 Permission 是**框架级拦截**，不依赖 LLM 自觉，是资金类操作的安全底线。

### 2.1 补充信息（ask_user）

```mermaid
sequenceDiagram
    participant U as 飞书用户
    participant C as FeishuChannel
    participant A as Agent
    A->>A: 调用 ask_user，抛 ToolSuspendException
    A-->>C: Msg（TOOL_SUSPENDED，含 ToolUseBlock 参数）
    C->>U: 按 ui_type 渲染交互卡片
    U->>C: 点击/提交（card.action.trigger）
    C->>A: 携带同 id 的 ToolResultBlock 续跑
    A->>A: 从 AgentStateStore 恢复，继续推理
```

`ui_type` → 飞书卡片组件：

| ui_type | 卡片组件 |
|---|---|
| text / number | 表单容器 + 输入框（number 在服务端校验） |
| select | 按钮组（≤4 项）或下拉单选 |
| multi_select | 下拉多选 |
| confirm | “确认 / 取消”两个按钮 |
| date | 日期选择器 |
| form | 表单容器 + 多字段 + 提交按钮 |

用户若不点卡片而是**直接打字回复**，同样视为该 ask_user 的回答（文本即结果），避免会话卡死。

### 2.2 操作确认（Permission ASK）

```java
PermissionContextState perms = PermissionContextState.builder()
        .addAskRule("tuniu_create_order", new PermissionRule("tuniu_create_order", null, PermissionBehavior.ASK, "gogo"))
        .addAskRule("submit_travel_approval", ...)
        .build();
bookingAgentBuilder.permissionContext(perms);
```

- 卡片展示待执行工具及关键参数（金额、航班、日期），按钮“确认 / 拒绝”。
- 回传：构造 `Msg`，在 metadata `Msg.METADATA_CONFIRM_RESULTS` 中放 `List<ConfirmResult>`（`new ConfirmResult(confirmed, toolUseBlock)`），再次调用 Agent 即续跑；拒绝时配合 `stopOnReject(true)` 结束本轮。
- 工具名以 P4 实际注册名为准（Skill 下单命令若走 shell，需要规则匹配命令内容，见 P4）。

> **【POC-1 依赖】** 若子智能体内的挂起/确认无法冒泡到 Master，则按 P1 的方案 B：续跑消息用 `preferredAgentId` 直达子智能体。

## 3. 中断

| 场景 | 处理 |
|---|---|
| 用户点“停止” | `HarnessAgent.interrupt(userId, sessionId)`，返回 `GenerateReason.INTERRUPTED`，卡片标注“已停止” |
| 挂起中用户发新话题 | 视为放弃挂起：中断旧轮次后按新消息处理（中间件判定为非续跑） |
| 进程下线 | 配置 `GracefulShutdownManager` / `GracefulShutdownMiddleware`，在途轮次保存状态后退出 |

1.0 中“识别英文恢复文本来判断中断”的兜底逻辑删除，统一看 `GenerateReason.INTERRUPTED`。

## 4. 审计与历史

无前端后，不再需要 `chat_message` 来渲染历史。审计需求由 Harness transcript（`transcriptStore(...)`，默认开启）满足；业务关键事实（差旅单、预订、审批）本就在业务表中。

## 交付与验收

- [ ] ask_user 七种 ui_type 均可在飞书完成，且支持直接打字回答
- [ ] 出票/订房/提交审批未经卡片确认绝不执行（构造 LLM 跳过确认的提示词注入用例验证）
- [ ] 挂起状态下重启进程，点击旧卡片仍能续跑
- [ ] 1.0 的 5 个会话存储类全部删除
