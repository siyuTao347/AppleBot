# GoGo 差旅助手 · AgentScope Java 2.0 重构设计（总览）

> 目标：**保留 gogo-agent 的架构思想**（分层意图识别 → 主控路由 → 领域子智能体 → 人机协同 → 会话续跑），
> 底座从 AgentScope **1.0.12** 换成 **2.0.3（agentscope-harness）**；**砍掉 Web 前端**，交互全部走**飞书机器人**。
>
> API 基线：文中类名/方法名均已对照本地 `agentscope-core-2.0.3` / `agentscope-harness-2.0.3` 源码核实；标 **【POC】** 的点为框架行为未经实测，需在对应阶段先验证再展开。

## 1. 架构思想（保留什么）

| 思想 | 1.0 落地 | 2.0 落地 |
|---|---|---|
| 能不用大模型就不用 | L1 规则 → L2 向量 → L3 LLM，命中即短路；改写仅在 L1/L2 未命中时触发 | 不变，收敛为 Master 上的 `IntentRoutingMiddleware`（`onAgent`） |
| 主控 + 领域子智能体 | MasterAgent 通过 `SubAgentProvider` 把子 Agent 包装成工具 | MasterAgent = `HarnessAgent`，子 Agent 通过 `subagentFactory` 注册，由 `agent_spawn` 调用 |
| 多意图走固定计划 | `PlanNotebook` 预置子任务 | `enableTaskList()`（`todo_write` + `TaskReminderMiddleware`） |
| 人在回路（HITL） | `ask_user` 抛 `ToolSuspendException` + 自建 PendingTool 存储 | `ToolSuspendException` 保留；危险操作改用 **Permission ASK**；状态由 `AgentStateStore` 自动保存 |
| 会话可续跑、可中断 | `MysqlSession` + 4 个持久化 Hook + Redis 中断广播 | `RuntimeContext(userId, sessionId)` + `MysqlAgentStateStore` 自动存取；`HarnessAgent.interrupt(userId, sessionId)` |
| 横切能力不侵入业务 | 14 个 Hook | `MiddlewareBase`（`onAgent/onReasoning/onActing/onModelCall/onSystemPrompt`） |
| 业务确定性下沉到代码 | 规划打分、六维审核、政策校验都是 Java 工具 | 不变，业务层与 `@Tool` 类原样复用 |

## 2. 总体架构

```mermaid
flowchart TD
    U["飞书用户（单聊 / 群@）"] -->|"im.message.receive_v1 / card.action.trigger（长连接）"| FC["FeishuChannel（implements Channel）"]
    FC -->|"InboundMessage → MsgContext"| GW["Gateway（GatewayBootstrap）"]
    GW --> M["MasterAgent（HarnessAgent）"]
    M --> MW["中间件链：意图路由 / 时间注入 / 熔断 / 凭证注入 / 追踪"]
    M -->|"agent_spawn"| S1["ItineraryManageAgent"]
    M -->|"agent_spawn"| S2["ItineraryPlanAgent"]
    M -->|"agent_spawn"| S3["BookingAgent"]
    M -->|"agent_spawn"| S4["InfoAgent（RAG + MCP）"]
    S2 --> R["ItineraryReviewAgent / SubjectiveAssessor（并行审核）"]
    M -.->|"AgentEvent 流"| FC
    FC -->|"CardKit 流式卡片 / 交互卡片"| U
    M --- ST[("MysqlAgentStateStore")]
    S1 & S2 & S3 & S4 --- BIZ["业务层（复用）：差旅单 / 政策 / 预订 / 审批 / 用户"]
```

## 3. 1.0 → 2.0 组件映射（迁移索引）

| 1.0 | 2.0 归宿 | 阶段 |
|---|---|---|
| React 前端 + SSE（`ChatController` / `SseEmitterRegistry` / `ChatSseNotifier`） | `FeishuChannel` + 飞书卡片 | P1 |
| Sa-Token 登录 | 飞书 `open_id` → 员工绑定 | P1 |
| `AgentPipelineService`（改写 + 意图） | `IntentRoutingMiddleware` | P2 |
| `SubAgentProvider` / `SubAgentConfig` | `HarnessAgent.Builder.subagentFactory(name, desc, factory)` | P2 |
| `PlanNotebook` / `PlanAwareThinkingHook` | `enableTaskList()` | P2 |
| `Pipelines.fanout`（2.0 已删除） | 工具内 `Mono.zip` 并行调用 | P2 |
| `MysqlSession` + Session/ActiveAgent/PendingTool 持久化 | `MysqlAgentStateStore`（自动） | P3 |
| `AgentExecutionRegistry` + `AgentInterruptBroadcast` | `HarnessAgent.interrupt(userId, sessionId)` + Redis 广播（保留） | P3 |
| `UserInteractionTools`（ask_user） | 保留，渲染成飞书交互卡片 | P3 |
| `AutoContextMemory` / `AutoContextHook` | `compaction(CompactionConfig)` + `toolResultEviction(...)` | P4 |
| `SkillBox` | `skillRepository(...)` / workspace skills | P4 |
| `SimpleKnowledge` + `WordReader` + `DashScopeTextEmbedding`（2.0 core 中已不存在） | 自实现 `Knowledge` 适配百炼知识库；L2 向量用 `dashscope-sdk-java` | P4 |
| 百炼长期记忆 `BailianLongTermMemory` | Harness `memory(MemoryConfig)`（工作区两层记忆 + 记忆工具） | P4 |
| 其余 Hook | 对应中间件，见 [P4](phase-4-工具技能知识与上下文治理.md) | P4 |
| `TransmittableThreadLocal` 会话上下文 | `RuntimeContext` 作为 `@Tool` 方法参数注入 | P2 |
| 钉钉审批回调（未完成） | 飞书审批卡片 | P5 |

## 4. 明确砍掉

React 前端、SSE、登录页、会话侧边栏与标题生成（`ConversationTitleService`）、偏好设置页（改为对话中“记住我…”由记忆工具处理）、管理员审批页（改为审批卡片）、`chat_conversation` / `user_preference` 表。推荐问题（`QuestionRecommendationService`）默认砍掉，P5 视需要以卡片按钮恢复。

## 5. 阶段路线

| 阶段 | 文档 | 交付物 | 退出标准 |
|---|---|---|---|
| P1 | [骨架与飞书通道](phase-1-骨架与飞书通道.md) | 2.0 工程骨架、飞书收发、流式卡片、身份绑定 | 飞书单聊可与单个 HarnessAgent 多轮对话，可停止生成 |
| P2 | [多智能体编排](phase-2-多智能体编排.md) | 意图路由中间件、Master + 5 个子智能体、多意图任务清单 | 1.0 的核心场景（申请/规划/预订/咨询）在飞书跑通 |
| P3 | [会话状态与人机协同](phase-3-会话状态与人机协同.md) | 状态存储、ask_user 卡片、危险操作确认、中断续跑 | 重启/换节点后会话可续；预订前必经用户确认 |
| P4 | [工具、技能、知识与上下文治理](phase-4-工具技能知识与上下文治理.md) | Skill/MCP/RAG/记忆接入，Hook→中间件全部迁完 | 1.0 全部能力等价，token 消耗不高于 1.0 |
| P5 | [集群、可观测与上线](phase-5-集群可观测与上线.md) | 多节点、追踪、审批卡片、灰度 | 双节点灰度稳定运行 |

## 6. 工程约定

- 新建模块 `gogo-agent-v2`（与 1.0 并存，便于对照回归），JDK 21 / Spring Boot 3.5。
- 依赖：`io.agentscope:agentscope-harness:2.0.3`、`agentscope-dashscope-spring-boot-starter:2.0.3`、`com.larksuite.oapi:oapi-sdk`（版本取最新稳定版）。
- 复用：`business/*`、`apikey/*`、`agent/tools/*`（去掉 1.0 专有 import）、`prompts/*`、`skills/*`、`intent-seed.yml`、`db/schema.sql`。
