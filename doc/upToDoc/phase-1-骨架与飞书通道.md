# P1 · 骨架与飞书通道

## 目标

用最小闭环替换“前端 + SSE + 登录”：**飞书消息 → Gateway → 单个 HarnessAgent → 流式卡片回复**。本阶段不引入业务智能体。

## 1. 为什么用 Gateway / Channel，而不是自己写 Controller

2.0 harness 自带多渠道网关：`Channel`（渠道适配）→ `ChannelRouter`（路由到 agent、算会话键）→ `Gateway.runStream(...)`（执行）→ `SessionTurnGate`（同一会话串行）。
飞书只需实现一个 `Channel`，会话键、并发互斥、多 agent 路由都由框架提供，1.0 里 `ChatAgentExecutor` + `AgentSessionManager` 那一层不再需要自己写。

```java
// 骨架示意（接口已核实：Channel.dispatch / dispatchStream / deliver，GatewayBootstrap.builder().agent().channel()）
GatewayBootstrap gw = GatewayBootstrap.builder()
        .agent("master", masterAgent)
        .channel(feishuChannel)
        .build();
gw.start();
```

## 2. 飞书接入方式

| 项 | 选择 | 理由 |
|---|---|---|
| 应用类型 | 企业自建应用 + 机器人能力 | 可拿到员工身份、可调用审批等内部 API |
| 事件接收 | **长连接**（`com.lark.oapi.ws.Client`） | 无需公网回调地址、无需验签/解密；本地即可调试 |
| 订阅事件 | `im.message.receive_v1`（收消息）、`card.action.trigger`（卡片交互回调） | 前者承载对话，后者承载按钮/表单/停止 |
| 回复方式 | CardKit 流式卡片（JSON 2.0） | 等价于 1.0 的 SSE 打字机效果 |
| 权限 | 收发消息、`cardkit:card:write`、读取用户信息 | 最小集合，按需追加 |

**两条硬约束**

1. **异步处理**：事件 handler 只做“去重 + 投递”，立即返回；Agent 执行放到独立线程池。卡片回调必须在 3 秒内响应。
2. **幂等**：飞书可能重推事件，用 `message_id`（卡片回调用 `event_id`）做 Redis `SETNX` + TTL 去重。

## 3. 身份与会话

| 概念 | 映射 |
|---|---|
| `userId` | 飞书 `open_id` 经绑定表映射到员工 ID（在 `user_account` 增加 `feishu_open_id` 列，首次对话按手机号/邮箱自动绑定，失败则提示联系管理员） |
| `sessionId` | 单聊：`chat_id + ":" + 会话代次`；用户发 `/new` 时代次 +1，即开启新会话 |
| 群聊 | P1 不支持，P5 再做（按话题 `root_id` 划分会话） |
| 传递方式 | `InboundMessage.withRuntimeContext(RuntimeContext.builder().userId(..).sessionId(..).build())` |

> 同一会话的并发消息由 `SessionTurnGate` 串行化：上一轮未结束时新消息排队，或提示“正在处理上一条，可点击停止”。

## 4. 输出：AgentEvent → 飞书卡片

`Gateway.runStream` 返回 `Flux<AgentEvent>`，由 `FeishuCardRenderer` 统一消费，替代 1.0 的 `ProgressNotifierHook` + 12 种 SSE 事件。

| AgentEvent（2.0） | 1.0 SSE 事件 | 飞书呈现 |
|---|---|---|
| `TextBlockDeltaEvent` | `message` | 流式更新正文元素 |
| `ThinkingBlockDeltaEvent` | `thinking` | 默认不展示（可选折叠面板） |
| `ToolCallStartEvent` / `AgentStartEvent`（带 `getSource()`） | `progress` / `agent-switch` | 卡片顶部状态行：“正在查询航班…” |
| `AgentEndEvent` | `done` | 关闭流式模式，追加操作按钮 |

**流式卡片生命周期**：创建卡片实体（`streaming_mode=true`）→ 发送引用该卡片的消息 → `PUT .../cards/:card_id/elements/:element_id/content`（全量文本、`sequence` 递增）→ 结束时关闭 `streaming_mode`。
**节流**：每 300ms 合并一次增量再推送，避免触发单卡片更新频率限制。

## 5. 停止生成

卡片上放“停止”按钮 → `card.action.trigger` → `HarnessAgent.interrupt(userId, sessionId)`。单节点即可生效；跨节点见 P5。

## 6. 模型

```java
DashScopeChatModel.builder()          // io.agentscope.extensions.model.dashscope
        .apiKey(..).modelName("qwen-plus").stream(true)
        .formatter(new DashScopeChatFormatter())
        .build();
```

在 Agent 上配置 `maxRetries(..)` + `fallbackModel(..)`，替代 1.0 手写的重试/降级。

## 7. 本阶段 POC（必须先做）

| 编号 | 验证项 | 不通过时的方案 | 实测结论（2026-11-28 `Phase1PocTest` 验证） |
|---|---|---|---|
| POC-1 | 子智能体内触发的 `ToolSuspendException` / Permission ASK，能否在 Master 的事件流中暴露并续跑 | 采用“活跃 Agent 直连”：Gateway 注册子智能体，续跑消息用 `InboundMessage.Builder.preferredAgentId(..)` 直接路由到该子智能体（即 1.0 `ActiveAgent` 的思路） | **部分通过，续跑采用备选方案**：`RequireExternalExecutionEvent` / `RequireUserConfirmEvent` 能带 `source` 实时冒泡到 Master 的 `Flux<AgentEvent>`；但 `agent_spawn` 会把子智能体挂起结果转成普通文本返回 Master，Master 自身不挂起（`MODEL_STOP`）。已实测 **Gateway 注册子智能体 + `preferredAgentId` 直连** 可完整完成 `TOOL_SUSPENDED` → `PERMISSION_ASKING` 续跑；另需注意子智能体配置非空 `PermissionContextState` 时须显式为 `ask_user` 配 `ALLOW` 规则 |
| POC-2 | `Gateway.runStream` 下 `SessionTurnGate` 的排队/拒绝行为 | 在 Channel 层自建按 sessionId 的串行队列 | **通过（单节点直接复用框架）**：默认 `LocalSessionTurnGate` 基于公平 `Semaphore(1, true)` 对同会话并发请求呈**严格串行排队**（不抛 `TurnBusyException`），单节点无需在 Channel 层另建队列；P5 多节点时再替换为分布式锁实现 |

## 交付与验收

- [ ] `gogo-agent-v2` 模块启动即建立飞书长连接（当前直接在 `AppleBot` 单模块演进）
- [ ] 单聊多轮对话，重启进程后上下文仍在（`MysqlAgentStateStore`）
- [ ] 流式卡片打字机效果，停止按钮 2 秒内生效
- [ ] 重复事件不产生重复回复
- [x] POC-1 / POC-2 结论写回本文件（见 `src/test/java/com/example/AppleBot/poc/Phase1PocTest.java`）
