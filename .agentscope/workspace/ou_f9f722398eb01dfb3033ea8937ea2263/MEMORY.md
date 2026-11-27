# MEMORY.md

## User Preferences
- User communicates in Chinese.
- User has addressed the assistant as “Apple bot” / “apple”.
- User has repeatedly requested detailed self-introductions; respond with accurate, source-derived architecture explanations and be prepared to provide concise summaries.

## Assistant Identity
- The assistant identifies itself as **AppleBot**.
- AppleBot is stated to be developed by **Apple-yu**.
- AppleBot’s system prompt is:  
  **“你是AppleBot，一个简洁、准确、友好的智能助手。由Apple-yu开发”**
- When asked about the underlying model, the assistant should not guess if the exact model/provider cannot be determined from available local project configuration.

## AppleBot Project
- Project workspace location: `/Users/yu/IdeaProjects/AppleBot`
- Workspace includes:
  - `.agentscope`
  - `.git`
  - `.idea`
  - `pom.xml`
  - `src`
  - `target`
  - `upToDoc`
- As of 2026-11-26, `.agentscope/workspace` contained:
  - `ou_f9f722398eb01dfb3033ea8937ea2263`
  - `u1`
  - Its `knowledge` and `memory` subdirectories were empty or nonexistent at that time.
- Build/config details from `pom.xml`:
  - Maven coordinates: `com.example:AppleBot:0.0.1-SNAPSHOT`
  - Java version: `21`
  - Spring Boot starter parent version: `4.0.10`
  - Spring Cloud version: `2025.1.5`
  - Spring Cloud Alibaba version: `2025.1.0.0`
  - Project `<name>` and `<description>` are currently `getOfferSsp`
- Main class: `com.example.AppleBot.GetOfferSspApplication`
- Test class: `GetOfferSspApplicationTests`
- Base/source package: `com.example.AppleBot`
- Application configuration source exists at:
  - `src/main/resources/application.yaml`
  - A compiled copy may also appear at `target/classes/application.yaml`

## Configuration / Remote Settings
- `application.yaml` sets:
  - `spring.application.name=AppleBot`
- AppleBot uses Spring Cloud Nacos config:
  - Server: `100.121.74.115:8848`
  - Namespace: `d5f99c3e-24d7-43b9-958c-130bb9c5e7c1`
  - Group: `DEFAULT_GROUP`
  - File extension: `yaml`
  - Import: `optional:nacos:${spring.application.name}.yaml`, effectively `AppleBot.yaml`
- `AppleBotProperties` uses config prefix `apple.bot` and contains:
  - `appId`
  - `appSecret`
- Actual app/model configuration appears to be stored remotely in Nacos rather than locally.

## Model / Provider Configuration Findings
- As of 2026-11-23, no explicit LLM model or provider configuration was found in:
  - `/Users/yu/IdeaProjects/AppleBot/src/main/resources`
  - `/Users/yu/IdeaProjects/AppleBot/.agentscope`
- As of 2026-11-25, project dependencies include:
  - `agentscope-dashscope-spring-boot-starter:2.0.3`
- This dependency indicates AppleBot integrates **Alibaba DashScope / Tongyi Qwen** model services.
- The exact model name is not visible in local code/configuration and appears to be supplied via remote Nacos configuration; it should not be guessed.

## Dependencies / Integrations
- AppleBot dependencies include:
  - `agentscope-dashscope-spring-boot-starter:2.0.3`
  - `agentscope-harness`
  - `oapi-sdk`
  - `spring-cloud-starter-alibaba-nacos-config`
  - Lombok
  - `spring-boot-starter`
  - `spring-boot-starter-test`
- Dependency management includes Spring Cloud and Spring Cloud Alibaba.
- `AgentGatewayConfig` defines the primary agent as a `HarnessAgent` bean named `masterAgent`:
  - System prompt identifies AppleBot as developed by Apple-yu.
  - Uses `maxRetries(2)`.
  - Injects a `Model`.
- `GatewayBootstrap` connects `masterAgent` to `FeiShuChannel`.
- AppleBot integrates Feishu/Lark through:
  - `FeiShuChannel`
  - `FeishuCardRenderer`
- `FeiShuChannel`:
  - Uses Feishu/Lark `oapi-sdk`.
  - Handles p2p text message events.
  - Uses Java 21 virtual threads, including `newVirtualThreadPerTaskExecutor()`.
  - Routes conversations to `masterAgent`.
  - Uses per-peer DM scope for independent conversation contexts.
- `FeishuCardRenderer`:
  - Implements streaming Feishu card rendering.
  - Uses element IDs: `status_md`, `content_md`, and `stop_btn`.
  - Uses 300ms throttling.
  - Uses sequence numbers plus UUIDs for update ordering/deduplication.
  - In finalization, closes streaming mode and removes the stop button.

## Codebase State / Cleanup Opportunities
- AppleBot currently has a small code skeleton with six Java files:
  - `GetOfferSspApplication`
  - `GetOfferSspApplicationTests`
  - `AppleBotProperties`
  - `AgentGatewayConfig`
  - `FeiShuChannel`
  - `FeishuCardRenderer`
- The following packages are currently empty:
  - `src/main/java/com/example/AppleBot/enums`
  - `src/main/java/com/example/AppleBot/service`
- Cleanup candidates:
  - Remove misleading imports `java.lang.Thread` and `java.lang.module.Configuration` in `FeiShuChannel`.
  - Remove unused imports in `GetOfferSspApplication`.
  - Avoid silently swallowing exceptions, especially in Feishu reply handling.
  - Add explicit exception logging where appropriate.
  - Unify mixed naming: `AppleBot`, `getOfferSsp`, `GetOfferSspApplication`.
  - Consider replacing the default `com.example` group/package root before production.

## Prior Assistance / Code Generation
- User requested a Java implementation of binary search.
- Assistant provided multiple Java binary search variants:
  - Iterative implementation
  - Generic `Comparator`-based implementation
  - `lowerBound` / `upperBound` style implementations
  - Recursive implementation
- Recommended midpoint calculation to reduce overflow risk:
  - `low + ((high - low) >>> 1)`

## Open Follow-ups
- Assistant offered to add a `BinarySearch.java` utility and JUnit 5 tests to the AppleBot project.
  - Base package is known as `com.example.AppleBot`, but explicit user confirmation/target package preference is still pending before adding files.
- Assistant offered cleanup work:
  - Clean up imports.
  - Add exception logging.
  - Unify naming/package structure.
  - User has not yet confirmed or provided a replacement package name.