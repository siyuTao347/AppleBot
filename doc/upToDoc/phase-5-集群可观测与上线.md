# P5 · 集群、可观测与上线

## 目标

多节点部署、全链路可观测、审批闭环，灰度替换 1.0。

## 1. 集群

| 问题 | 方案 |
|---|---|
| 飞书事件落到哪个节点 | 每个节点各建一条长连接；飞书把每个事件只投递给其中一个连接（非广播），天然负载均衡 |
| 同一会话两条消息落在不同节点 | 分布式 `SessionTurnGate`（Redis 锁实现）+ `conflictPolicy(FAIL)`，同一 `(userId, sessionId)` 同时只有一个轮次在跑 |
| 会话状态跨节点 | `MysqlAgentStateStore`，任一节点都能加载 |
| 记忆 / 工作区跨节点 | `filesystem(new RemoteFilesystemSpec())` + `distributedStore(JdbcDistributedStore.create(dataSource))`（同 `agentscope2` 的 `MemoryDistributeDemo`） |
| “停止”按钮落到非执行节点 | 保留 1.0 的 Redis Pub/Sub 广播：收到后各节点执行本地 `HarnessAgent.interrupt(userId, sessionId)`，幂等 |
| 卡片回调与流式输出不在同一节点 | 卡片 `card_id` / `sequence` 存 Redis，由执行节点负责更新，回调节点只转发指令 |
| 滚动发布 | `GracefulShutdownManager`：停止接收新轮次，在途轮次保存状态后退出 |

## 2. 可观测

| 维度 | 手段 |
|---|---|
| 链路追踪 | `OtelTracingMiddleware`（OpenTelemetry），span 覆盖 agent / 推理 / 工具 / 子智能体 |
| 执行日志 | `enableAgentTracingLog(true)`（`AgentTraceMiddleware`）；本地排查可用 `JsonlTraceExporter` |
| Token 与成本 | `onModelCall` 中间件读取 `ModelCallEndEvent` 用量，按 userId / agent / intent 维度打点 |
| 业务指标 | L1/L2/L3 命中率、改写触发率、ask_user 次数、确认拒绝率、熔断次数、平均轮次耗时 |
| 敏感信息 | 沿用 `SensitiveMasker`；飞书卡片输出同样走脱敏（证件号、手机号、卡号） |

## 3. 审批闭环（替代未完成的钉钉回调）

```mermaid
sequenceDiagram
    participant E as 员工
    participant Bot as GoGo 机器人
    participant L as 审批人
    E->>Bot: 提交差旅申请（submit_travel_approval，经确认卡片）
    Bot->>L: 发送审批卡片（行程、预算、超标项）
    L->>Bot: 点击 同意 / 驳回（card.action.trigger）
    Bot->>Bot: 更新 approval_record / travel_order 状态
    Bot->>E: 通知结果；同意后提示“是否开始规划行程”
```

- 审批人由 `user_profile` 的上级关系决定；审批人身份同样经 `open_id` 绑定校验，**只有指定审批人点击才生效**。
- 若公司已使用飞书审批应用，可改为调用飞书审批 API 创建实例并订阅审批状态事件，业务层只需替换 `ApprovalService` 的实现。

## 4. 群聊与菜单（可选）

- 群聊：仅在被 @ 时响应，会话按话题（`root_id`）划分。
- 机器人菜单：“我的差旅”“新会话（/new）”“我的偏好”，直接调用对应只读工具渲染卡片，不经过 LLM。

## 5. 灰度与回滚

1. 内部小组白名单（按 `open_id`）走 v2，其余用户继续用 1.0 Web 版。
2. 两套共用业务库（差旅单、预订、审批），**不共用** agent 会话表（1.0 `agentscope_session` 与 2.0 状态表分开）。
3. 对比指标：任务完成率、平均轮次、token 成本、错误率；达标后扩大白名单。
4. 回滚：移出白名单即可，业务数据无需迁移。

## 交付与验收

- [ ] 双节点部署，随机杀一个节点，进行中的会话可在另一节点续跑
- [ ] 跨节点“停止”生效
- [ ] 审批卡片闭环，非审批人点击无效
- [ ] 追踪面板可看到单次请求的完整 agent / 工具调用树与 token 成本
- [ ] 白名单灰度一周，核心指标不劣于 1.0
