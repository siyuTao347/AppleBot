# P4 · 工具、技能、知识与上下文治理

## 目标

补齐 1.0 的外部能力（Skill / MCP / RAG / 长期记忆），并把剩余 Hook 全部迁为中间件，token 消耗不高于 1.0。

## 1. Hook → Middleware 对照

2.0 中间件是“环绕式”：`next.apply(...)` 之前是前置逻辑，`doOnNext/doFinally` 是后置逻辑（**不要**把后置逻辑直接写在 `next.apply` 之后，那时尚未订阅）。

| 1.0 Hook | 2.0 方案 | 切点 |
|---|---|---|
| `ProgressNotifierHook` | 删除，事件流由 `FeishuCardRenderer` 消费（P1） | — |
| Session / ActiveAgent / ExecutionRegistry Hook | 删除，框架托管（P3） | — |
| `PendingToolRecoveryHook` | `enablePendingToolRecovery(true)` | builder |
| `AutoContextHook` + `AutoContextMemory` | `compaction(CompactionConfig)` + `toolResultEviction(ToolResultEvictionConfig.defaults())` | HarnessAgent 内置 |
| `PlanAwareThinkingHook` | `enableTaskList()`（P2） | builder |
| `DynamicTimeInjectionHook` | `TimeInjectionMiddleware`：**瞬时**追加当前时间到推理输入，不改 system prompt，保住百炼前缀缓存 | `onReasoning` |
| `ToolCircuitBreakerHook` | `CircuitBreakerMiddleware`：`onActing` 后置统计失败写 Redis；`onReasoning` 从 `ReasoningInput.tools()` 中剔除 OPEN 状态的工具 | `onActing` + `onReasoning` |
| `FlightApiKeyHook` / `TuniuApiKeyHook` | `CredentialMiddleware`：按 `ctx.getUserId()` 查 `user_api_key`，改写待执行的 shell 命令注入凭证 | `onActing` 前置 |
| `RghUserIsolationHook` | 每用户独立工作目录：Harness 远程/沙箱文件系统默认 `IsolationScope.USER` | filesystem |
| `BookingPersistenceHook` | `BookingRecordMiddleware`：解析下单/取消结果落 `booking_record`，对 LLM 透明 | `onActing` 后置 |
| `CliResultCompressHook` | 先用 `toolResultEviction`；仍偏大再加 `onActing` 后置压缩 | — |
| `SkillContentCollapseHook` | 先观察 compaction 效果，不足再补 `onReasoning` 中间件 | — |
| `AgentExecutionLoggerHook` / `TokenUsageHook` | `AgentTraceMiddleware` / `OtelTracingMiddleware` + `onModelCall` 统计用量（P5） | — |

> 中间件按 `order()` 排序。建议：追踪（最外）→ 熔断 → 凭证注入 → 业务落库（最内）。

## 2. Skill

| 1.0 | 2.0 |
|---|---|
| `new SkillBox(toolkit)` + 手动注册 | `skillRepository(new ClasspathSkillRepository("skills"))`，或放入 Harness workspace 的 skills 目录 |
| `ShellCommandTool` 执行 CLI | Harness 自带 shell/文件系统工具；生产用沙箱文件系统（`SandboxFilesystemSpec`），本地开发用 `LocalFilesystemSpec` |

- 按智能体裁剪：`enableSkills(...)` / `disableSkills(...)`，如 BookingAgent 只开 `tuniu-cli`、`flight-manager`、`rolling-go-hotel`。
- 关闭不需要的自进化能力（Skill 管理/策展默认不启用，保持不开）。
- **安全**：shell 类工具必须配合 P3 的 Permission 规则；下单类命令用 `PermissionRule.ruleContent` 匹配命令内容 **【POC】** 验证 shell 工具的规则匹配语义。

## 3. MCP

天气、签证 MCP 继续使用 core 的 `McpClientBuilder` → `toolkit.registerMcpClient(...)` 挂到 InfoAgent（2.0 仍保留 `io.agentscope.core.tool.mcp` 包）。Harness 也支持 `toolsConfig(...)` 以配置文件声明 MCP 服务，二选一，**本项目沿用代码方式**，与其余工具注册风格一致。

## 4. RAG

**事实**：2.0.3 core 仍有 `Knowledge` 接口、`RAGMode`、`ReActAgent.Builder.knowledge()/ragMode()`，但 `SimpleKnowledge`、`InMemoryStore`、`WordReader`、`BailianKnowledge`、embedding 实现**都不在 core 中**；`HarnessAgent.Builder` 没有 `knowledge()`。

**方案**：知识库统一托管到**百炼知识库**（已有 `bailian20231229` 依赖），文档解析与切分在百炼侧完成，`FixedWordReader` 等本地解析代码删除。

```java
// 自实现薄适配：只需实现两个方法
class BailianKnowledgeAdapter implements Knowledge {
    public Mono<Void> addDocuments(List<Document> docs) { return Mono.error(new UnsupportedOperationException("在百炼控制台维护")); }
    public Mono<List<Document>> retrieve(String query, RetrieveConfig cfg) { /* 调百炼检索 API → Document */ }
}
// InfoAgent（ReActAgent）
.knowledges(List.of(policyKb, guidelineKb, attractionKb)).ragMode(RAGMode.AGENTIC)
```

保留 1.0 的**双通道**思想：政策语义问答走 RAG；涉及“我能住多少钱的酒店”这类与身份绑定的精确判定，走 `PolicyTools`（职级 × 城市等级规则），不交给检索。

## 5. 长期记忆（差旅偏好）

| 方案 | 说明 | 选择 |
|---|---|---|
| A. Harness `memory(MemoryConfig)` | 工作区两层记忆 + 后台整理，自动提供记忆检索/保存工具；随文件系统按用户隔离 | **采用** |
| B. 自实现 `LongTermMemory` 适配百炼记忆，挂在 ReActAgent 上 | 可沿用百炼存量数据 | 仅在需迁移存量偏好时使用 |

- 记忆挂在 **MasterAgent**（与 1.0 一致），子智能体需要偏好时由 Master 在派发任务时带上，避免多处读写。
- 对话中“以后都给我订靠窗”即写入记忆，替代 1.0 的偏好设置页。
- 集群下需配合远程文件系统（`RemoteFilesystemSpec`）+ `distributedStore(...)`，见 P5。

## 交付与验收

- [ ] 1.0 的 14 个 Hook 均有去向（删除 / builder 配置 / 中间件），无遗漏
- [ ] tuniu 下单前凭证自动注入，日志中凭证已脱敏
- [ ] 熔断：模拟 MCP 连续失败后工具从推理输入中消失，冷却后恢复
- [ ] 三个知识库问答效果与 1.0 抽样对比不下降
- [ ] 同一组 20 个多轮用例，平均输入 token ≤ 1.0
