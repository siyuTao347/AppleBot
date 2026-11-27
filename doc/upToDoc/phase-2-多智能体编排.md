# P2 · 多智能体编排

## 目标

把 1.0 的“改写 → 三层意图 → MasterAgent 路由 → 子智能体”完整迁到 2.0，核心业务场景在飞书跑通。

## 1. 智能体清单

| 智能体 | 2.0 形态 | 说明 |
|---|---|---|
| MasterAgent | `HarnessAgent` | 唯一对用户的入口；挂意图路由中间件、任务清单、子智能体 |
| ItineraryManageAgent | `ReActAgent`（`subagentFactory` 注册） | 差旅单申请/修改/取消/查询、冲突检测 |
| ItineraryPlanAgent | `ReActAgent` | 交通/酒店搜索比价、`plan_itinerary` 多方案、调用审核 |
| BookingAgent | `ReActAgent` | 出票/订房/取消；危险工具走 Permission ASK（见 P3） |
| InfoAgent | `ReActAgent` | 政策/景点/准则 RAG + 天气/签证 MCP（见 P4） |
| ItineraryReviewAgent / SubjectiveAssessorAgent | `ReActAgent`，**不注册给 Master** | 仅由审核工具内部并行调用 |
| ReimbursementAgent | 暂缓 | 1.0 未完成，等 A2A 发票识别 |
| QueryRewritingAgent / IntentRecognitionAgent（L3） | **不再是 Agent**，降为单次 `Model.stream` 调用 | 1.0 中两者本就无工具、无多轮，包成 Agent 只有开销 |

**为什么子智能体用 `subagentFactory` 而不是 `SubagentDeclaration`**：业务子智能体依赖 Spring 注入的工具类（差旅单、政策、预订服务），需要在 Java 里构建 `Toolkit`；`subagentFactory(name, description, Function<String, Agent>)` 允许直接返回自建的 `ReActAgent`。`SubagentDeclaration`（纯声明 + 工具名列表）留给无业务依赖的通用子任务。

```java
HarnessAgent master = HarnessAgent.builder()
        .name("MasterAgent").model(model).sysPrompt(prompt("master-agent-system.md"))
        .subagentFactory("itinerary_plan", "行程规划、比价与方案审核", id -> planAgentFactory.create())
        .subagentFactory("booking", "确认方案后的实际预订与取消", id -> bookingAgentFactory.create())
        // ... manage / info
        .middleware(intentRoutingMiddleware)
        .enableTaskList()
        .stateStore(stateStore)
        .build();
```

> 子智能体工厂每次调用返回新实例（对应 1.0 的 `@Scope("prototype")`），避免中断状态跨会话污染。

## 2. 意图路由：从 Pipeline 服务变为中间件

1.0 的 `AgentPipelineService` 在 Master **外面**手工编排三段调用；2.0 把它收进 Master 的 `onAgent`，好处是 Gateway、中断、状态存储对它天然生效，Channel 只需面对一个 Agent。

```mermaid
flowchart TD
    A["onAgent(AgentInput msgs)"] --> B{"续跑消息？（卡片回答 / 确认结果）"}
    B -->|是| Z["直接 next.apply，不做识别"]
    B -->|否| C["L1 规则 IntentRuleMatcher"]
    C -->|命中| H["注入意图结果"]
    C -->|未命中| D["L2 向量 IntentVectorMatcher"]
    D -->|命中| H
    D -->|未命中| E["改写（单次 LLM，带最近 N 轮）"]
    E --> F["L1/L2/L3 全量识别"]
    F --> H
    H --> I{"多意图？"}
    I -->|是| J["预置任务清单"]
    I -->|否| K["next.apply(new AgentInput(增强后的 msgs))"]
    J --> K
```

- **注入方式**：在 `AgentInput.msgs()` 前追加一条 system 消息“意图识别结果：{json}”，与 1.0 `buildMasterInput` 一致。
- **续跑判定**：消息携带 `Msg.METADATA_CONFIRM_RESULTS`、或包含 `ToolResultBlock`（ask_user 的回答），即为续跑，跳过识别。替代 1.0 依赖 `activeAgentName` 的三条入口。
- **改写的历史来源**：1.0 读 `chat_message` 表；2.0 从 `RuntimeContext.getAgentState()` 中取最近 N 轮，不再单独维护消息表。
- **L2 向量**：2.0 core 已无 `DashScopeTextEmbedding` / `InMemoryStore`，改为 `dashscope-sdk-java`（已有依赖）计算 embedding + 内存余弦 Top-1；种子仍读 `intent-seed.yml`。

## 3. 多意图：PlanNotebook → 任务清单

2.0 core 已删除 `plan` 包。用 `enableTaskList()`：注册 `todo_write` 工具，`TaskReminderMiddleware` 每轮推理前把当前任务清单以瞬时 `<system-reminder>` 注入（不写入上下文、不被持久化）。

- **保持 1.0 的“确定性计划”**：多意图时由中间件把 `MultiIntentPlanFactory` 生成的步骤直接写入 `AgentState.getTasksContext()`，而不是让 LLM 自己规划。**【POC】** 验证 `TaskContextState` 可在 `onAgent` 中预置；不可行则退化为在 system 消息中给出步骤并要求首个动作调用 `todo_write`。
- 飞书侧：任务清单变化渲染为卡片中的勾选列表（替代 1.0 的 `plan_update` 事件）。

## 4. 并行审核：Pipelines.fanout → Reactor

`Pipelines` 在 2.0 已删除。`review_itinerary` 工具内部直接并行：

```java
Mono.zip(objectiveReview(plan), subjectiveAssessor.call(input), ...)
    .map(t -> reviewArbitrator.merge(t));
```

客观六维校验（`ObjectiveReviewEngine`）与仲裁（`ReviewArbitratorService`）原样复用。

## 5. 工具上下文：ThreadLocal → RuntimeContext

1.0 用 `AgentSessionContextHolder` + TTL 跨 Reactor 线程传递 userId/sessionId，是并发 bug 的高发点。2.0 工具方法可直接声明 `RuntimeContext` 参数，由框架注入（`ToolMethodInvoker` 支持 `RuntimeContext`、`ToolEmitter` 及按类型从 RuntimeContext 取自定义 POJO）：

```java
@Tool(name = "query_travel_order", description = "...")
public String query(RuntimeContext ctx, @ToolParam(name = "orderId") String orderId) {
    return service.query(ctx.getUserId(), orderId);   // 租户隔离靠 ctx，而不是 LLM 传参
}
```

**规则**：用户身份一律取自 `RuntimeContext`，不得作为 LLM 可填写的工具参数。

## 6. 子智能体事件透传

子智能体事件经 `SubagentEventBus` 进入父事件流，`AgentEvent.getSource()` 为 `"master/booking"` 形式路径。`FeishuCardRenderer` 据此更新状态行（“预订助手正在出票…”），子智能体的正文默认不直接流给用户，由 Master 汇总后输出（对应 1.0 `forwardEvents(false)`）。

## 交付与验收

- [ ] 4 个业务子智能体 + Master 在飞书可用
- [ ] L1/L2 命中的请求日志中无改写/L3 调用
- [ ] “帮我申请下周去上海出差并规划行程”产生 2 项任务清单并按序完成
- [ ] 所有业务工具不再引用 `AgentSessionContextHolder`
- [ ] 回归用例：沿用 1.0 `IntentRouterSeedExamplesTest` 等意图测试
