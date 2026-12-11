# Research Google ADK for Kotlin/JVM capabilities and parity

Type: research
Status: resolved

## Question

What is the current, official API surface of Google ADK for Java/Kotlin (`google/adk-java` / Kotlin support) compared to the Python ADK features referenced in `plan.md`?

Specifically investigate from primary sources (official ADK docs and `google/adk-java` GitHub repository):
1. **Workflow orchestration**: Does Kotlin/Java ADK support graph-based workflows, or `SequentialAgent` / `ParallelAgent` / `LlmAgent` with shared session state (`outputKey`)?
2. **Callbacks & guardrails**: Exact API for `afterModelCallback` / `beforeToolCallback` / `afterToolCallback` (or equivalents) to enforce citation verification and observability logging.
3. **Human-in-the-Loop (HITL)**: Supported patterns for pausing a workflow for user input/weight adjustment and resuming in Kotlin/Java ADK.
4. **Built-in UI & runner**: Availability and usage of ADK's built-in Dev/Web UI or CLI runner on JVM/Kotlin.
5. **Evaluation & deployment**: Current support in Kotlin/Java ADK for `adk eval` (or JVM evaluation APIs) and `adk deploy` (Docker, Cloud Run, Vertex AI Agent Engine).
6. **Gradle coordinates & Kotlin ergonomics**: Latest stable artifact coordinates, minimum JDK/Kotlin versions, and coroutine/Flow interop notes.

## Answer

Use **`google/adk-kotlin` v2.0.0** (released Dec 2026, `com.google.adk:google-adk-kotlin-core:2.0.0`, JDK 17+, Kotlin 2.1+) rather than `google/adk-java` (v1.16.0, RxJava3 + legacy template agents).

- **Workflow orchestration:** Native **Graph-Based Workflows** DSL (`workflow("name") { ... }`, `node<In, Out>`, `chain(...)`, parallel fan-out + `JoinNode`, conditional `context.routes`, bounded loops, `NodeConfig` timeouts/retries) with direct typed data flow and coroutine/`Flow` execution end-to-end.
- **Callbacks & guardrails:** Suspending callback interfaces in `com.google.adk.kt.callbacks` (`AfterModelCallback`, `BeforeToolCallback` returning `CallbackChoice`, `AfterToolCallback`) with `companion object` `invoke` factories, plus built-in OpenTelemetry `invoke_workflow`/`invoke_node` tracing.
- **HITL:** First-class workflow-level pause/resume via `requestInput(...)` inside a workflow node (backed by session events), plus tool-level confirmation (`requireConfirmation` / `LongRunningFunctionTool`).
- **Built-in UI & runner:** `InMemoryRunner` / `Runner` for programmatic execution; `com.google.adk:google-adk-kotlin-webserver:2.0.0` provides `AdkDevServer` (local Dev UI with graph visualization & traces) and `AdkApiServer` (production HTTP/SSE server). Zero-reflection `@Tool`/`@Param` codegen via KSP (`google-adk-kotlin-processor:2.0.0`).
- **Eval & deploy gaps vs. Python ADK:** No Kotlin CLI equivalents for `adk eval` or `adk deploy`. Replace `adk eval` with JUnit/Kotest golden suites using `google-adk-kotlin-testing:2.0.0` (optionally Dokimos), and replace `adk deploy` with a standard JVM `Dockerfile` running `AdkApiServer` deployed via `gcloud run deploy` / GKE / Agent Runtime.

Full cited findings: [01-kotlin-adk-capabilities.md](../research/01-kotlin-adk-capabilities.md).
