# Research: Google ADK for Kotlin/JVM Capabilities & Parity

**Ticket:** [01-research-kotlin-adk-capabilities.md](../issues/01-research-kotlin-adk-capabilities.md)
**Date:** 2026-12-09
**Primary Sources:** `google/adk-kotlin` (v2.0.0), `google/adk-java` (v1.16.0), `adk.dev` / `google.github.io/adk-docs/`, Google Developers Blog ("Announcing ADK for Kotlin 2.0").

---

## Executive Summary

**Critical architectural finding:** Google publishes **two** official JVM ADK SDKs:

1. **`google/adk-kotlin` (v2.0.0, released Dec 2026)** — First-party Kotlin-native SDK (JVM + Android) built end-to-end on Kotlin coroutines and `Flow`, featuring **Graph-Based Workflows**, KSP `@Tool` code generation, `requestInput(...)` HITL pauses, suspending callbacks, and a built-in Dev UI (`AdkDevServer`).
2. **`google/adk-java` (v1.16.0)** — Java SDK built on RxJava3 (`Flowable`/`Maybe`/`Single`) using legacy template workflow agents (`SequentialAgent`, `ParallelAgent`, `LoopAgent`) and `AdkWebServer`.

**Recommendation:** Target **`google/adk-kotlin:2.0.0`**, not `google/adk-java`. It matches the graph-based workflow architecture in `plan.md` directly and eliminates RxJava bridging overhead. The main gaps versus Python ADK in `plan.md` are CLI tooling: **`adk eval`** (no Kotlin CLI equivalent; use JUnit/Kotest + `google-adk-kotlin-testing`) and **`adk deploy`** (no Kotlin CLI equivalent; containerize `AdkApiServer` via Dockerfile and deploy with `gcloud run deploy` or GKE/Agent Runtime).

---

## 1. Workflow Orchestration

### ADK for Kotlin 2.0 (`google/adk-kotlin`) — Graph-Based Workflows
ADK for Kotlin 2.0 supersedes legacy template agents (`SequentialAgent` / `ParallelAgent`) with a **declarative graph-based workflow DSL** (`com.google.adk.kt.workflows`):

- **Everything is a `Node`:** `LlmAgent` extends `Node`, typed suspending Kotlin functions are wrapped with `node<In, Out>("name") { input, context -> ... }`, tools convert via `BaseTool.asNode()`, and nested `Workflow`s are themselves `Node`s.
- **Direct typed data flow:** `node<In, Out>` infers schemas and passes outputs directly as inputs to downstream nodes, reducing manual session-state key shuttling (`output_key`). Session state remains accessible via `Context` whenever shared state across branches or callbacks is needed.
- **Topology primitives:**
  - **Sequential pipelines:** `chain(Start, nodeA, nodeB, ...)` helper inside `workflow("name") { ... }`.
  - **Parallel fan-out & fan-in:** Wire multiple outgoing edges from a node (`startNode.to(branchA, branchB, branchC)`) and synchronize/aggregate results at a **`JoinNode`**.
  - **Conditional routing & bounded loops:** Dynamic routing via `context.routes`, supporting retry/refinement loops and dynamic sub-execution (`Context.runNode`).
  - **Resilience & agent modes:** Per-node timeouts and exponential-backoff retries via `NodeConfig`, plus `LlmAgent.mode` (`AgentMode.SINGLE_TURN`, `AgentMode.TASK`, `AgentMode.CHAT`).
- **Entry point:** Pass the root workflow into `App(appName = "...", rootNode = pipeline)` rather than a single `rootAgent`.

**Mapping to `plan.md`:**
- Node 1 (`IntakeAgent`): `LlmAgent` (`AgentMode.SINGLE_TURN`) outputting structured `ScopeSpec`.
- Node 2 (Parallel Fan-Out): Three concurrent sub-agents (`SbirMillDetectorAgent`, `IpVerificationAgent`, `SpendAndVehicleAgent`) fanned out via graph edges and converged at a `JoinNode`.
- Node 3 (Entity Resolution): Deterministic Kotlin `node<JoinedIntel, UnifiedVendorTable>` (pure Kotlin code node — no LLM needed).
- Node 4 (`SynthesizerAgent` + HITL): `LlmAgent` + workflow HITL node (`requestInput(...)`) with a conditional loop edge back to deterministic re-ranking.

### Comparison: ADK for Java (`google/adk-java` v1.16.0)
- Uses template workflow agents (`SequentialAgent`, `ParallelAgent`, `LoopAgent`) where sub-agents share an `InvocationContext` and pass data via session state keys (`outputKey`).
- Parallel branches run concurrently with isolated conversation history and shared session state.
- Does **not** have the Kotlin 2.0 Graph DSL.

*Sources: [google/adk-kotlin](https://github.com/google/adk-kotlin), [Google Developers Blog — Announcing ADK for Kotlin 2.0](https://developers.googleblog.com/), [adk.dev](https://adk.dev).*

---

## 2. Callbacks & Guardrails

### ADK for Kotlin 2.0 (`com.google.adk.kt.callbacks`)
Callbacks are Kotlin `interface`s inheriting from `Callback` with `suspend fun call(...)` and a `companion object { operator fun invoke(...) }` factory, enabling clean suspending lambda syntax. They are passed as lists to `LlmAgent(...)`:

- **Model callbacks (`BeforeModelCallback`, `AfterModelCallback`):**
  - `AfterModelCallback { context, response -> ... }` receives `(context, LlmResponse)` and returns an `LlmResponse` (either the original or a modified/blocked response).
  - **GovTech fit:** Enforce citation verification in `AfterModelCallback` by inspecting the synthesized dossier text against the set of contract IDs, patent numbers, and USASpending Award IDs recorded in session state during tool execution.
- **Tool callbacks (`BeforeToolCallback`, `AfterToolCallback`):**
  - `BeforeToolCallback { context, tool, args -> ... }` validates/mutates arguments and returns `CallbackChoice` (e.g., `CallbackChoice.Continue(args)` or short-circuiting with cached/blocked results).
  - `AfterToolCallback` signature:
    ```kotlin
    interface AfterToolCallback : Callback {
        suspend fun call(
            context: ToolContext,
            tool: BaseTool,
            args: Map<String, Any?>,
            result: Map<String, Any?>
        ): Map<String, Any?>
    }
    ```
  - **GovTech fit:** Use `BeforeToolCallback` + `AfterToolCallback` for latency/audit logging and deterministically collecting authoritative tool-returned IDs into `ToolContext` session state for the citation guardrail.
- **Agent callbacks:** `BeforeAgentCallback` / `AfterAgentCallback` wrap agent turns.
- **Observability:** ADK Kotlin 2.0 emits native **OpenTelemetry** spans (`invoke_workflow`, `invoke_node`) automatically.

### Comparison: ADK for Java (`com.google.adk.agents.Callbacks`)
- Defines `BeforeModelCallback`, `AfterModelCallback`, `OnModelErrorCallback`, `BeforeToolCallback`, `AfterToolCallback`, `OnToolErrorCallback`, `BeforeAgentCallback`, `AfterAgentCallback` in `core/src/main/java/com/google/adk/agents/Callbacks.java`.
- Async variants return RxJava3 `Maybe<...>`; sync variants (`...Sync`) return `java.util.Optional<...>`.

*Sources: [adk.dev — Kotlin Callbacks (`com.google.adk.kt.callbacks`)](https://adk.dev), [google/adk-kotlin](https://github.com/google/adk-kotlin), [google/adk-java `Callbacks.java`](https://github.com/google/adk-java).*

---

## 3. Human-in-the-Loop (HITL)

ADK supports HITL at two levels:

1. **Workflow-Level Pause/Resume (`requestInput(...)` in ADK Kotlin 2.0):**
   - Inside a workflow node, calling `requestInput(...)` pauses workflow execution and yields control back to the caller/UI while persisting state as `Event`s in the active `Session`.
   - When the user supplies input (e.g., updated scoring weights prioritizing Phase III eligibility over patent count), the next runner invocation resumes execution transparently from the paused node.
   - Paired with a conditional graph edge (`context.routes`), this cleanly supports an iterative weight-adjustment and re-ranking loop without restarting the expensive upstream fan-out.
2. **Tool-Level Confirmation (`requireConfirmation` / `ToolContext.request_confirmation` / `LongRunningFunctionTool`):**
   - For sensitive tool actions, tools can require explicit boolean or schema-typed confirmation before execution, or use `LongRunningFunctionTool` (returns an intermediate `pending` status and yields control until externally resolved; requires resumability configuration on the app/session service).

*Sources: [google/adk-kotlin v2.0.0 release notes](https://github.com/google/adk-kotlin), [adk.dev — Human-in-the-Loop / Confirmations](https://adk.dev).*

---

## 4. Built-in UI & Runner

### ADK for Kotlin 2.0
- **Programmatic Runner:**
  - `InMemoryRunner(app = workflowApp)` / `Runner` for local execution, CLI scripts, and tests.
  - `Runner.runLive` for single-connection real-time streaming workflows.
  - `PublisherRunner` for Reactive Streams (`Publisher<Event>`) interop with Reactor/WebFlux/RxJava.
- **Built-in Dev UI (`AdkDevServer`):**
  - Provided by `com.google.adk:google-adk-kotlin-webserver:2.0.0`:
    ```kotlin
    val server = AdkDevServer(AdkServerConfig.inMemory(workflowApp))
    server.start(wait = true)
    ```
  - Runs at `http://localhost:8080` (e.g., `./gradlew run -PmainClass=...`).
  - Visually renders **graph workflow topologies**, interactive chat, session state, and OpenTelemetry `invoke_workflow` / `invoke_node` traces.
  - **Production note:** Official docs explicitly mark `AdkDevServer` for local development/debugging only.
- **Production HTTP Server (`AdkApiServer`):**
  - Exposes production HTTP/SSE endpoints (`/run_sse`, `/run_live`) without the Dev UI. Spring Boot integration is also available via `google-adk-kotlin-integrations-spring:2.0.0`.

### Comparison: ADK for Java
- `com.google.adk:google-adk-dev:1.16.0` provides a Spring Boot-backed `AdkWebServer` Dev UI, alongside `InMemoryRunner`.

*Sources: [google/adk-kotlin](https://github.com/google/adk-kotlin), [adk.dev](https://adk.dev), [google/adk-java](https://github.com/google/adk-java).*

---

## 5. Evaluation & Deployment

### Evaluation (`adk eval` parity gap)
- **Python ADK** ships an `adk eval` CLI and `.evalset.json` trajectory/response evaluator.
- **ADK for Kotlin (`google/adk-kotlin`)** does **not** ship a standalone `adk eval` CLI or `.evalset.json` runner. Its `settings.gradle.kts` includes `:google-adk-kotlin-testing` (published as `com.google.adk:google-adk-kotlin-testing:2.0.0`) for unit and integration testing in JUnit/Kotest.
- **Recommended Kotlin approach for `plan.md`:**
  - Implement golden test cases (10–15 scenarios: SBIR-heavy domains, citation grounding assertions, prompt-injection refusal, graceful API-timeout degradation) as deterministic **JUnit 5 / Kotest** suites using `google-adk-kotlin-testing` and `InMemoryRunner` (run via `./gradlew test`).
  - Optionally integrate a JVM agent-eval library such as Dokimos (`dev.dokimos:dokimos-adk-kotlin`) for LLM-as-judge / trajectory metrics inside Gradle tests.

### Deployment (`adk deploy` parity gap)
- **Python ADK** provides `adk deploy cloud_run` / `adk deploy agent_engine` CLI commands.
- **ADK for Kotlin** does **not** ship an `adk deploy` CLI.
- **Recommended Kotlin approach for `plan.md`:**
  - Package `AdkApiServer` (or Spring Boot via `google-adk-kotlin-integrations-spring`) as a standard JVM container (`Dockerfile` using Gradle `installDist` or shadow/fat JAR).
  - Deploy via `gcloud run deploy` to **Google Cloud Run**, **GKE**, or **Vertex AI Agent Platform (Agent Runtime)** container hosting.

*Sources: [google/adk-kotlin `settings.gradle.kts`](https://github.com/google/adk-kotlin), [adk.dev — Evaluation & Deployment](https://adk.dev).*

---

## 6. Gradle Coordinates, Toolchain & Kotlin Ergonomics

### Latest Stable Coordinates (Maven Central, `com.google.adk`)

**ADK for Kotlin (Recommended — v2.0.0, released Dec 2026):**
```kotlin
plugins {
    kotlin("jvm") version "2.3.21" // or any Kotlin >= 2.1.x
    id("com.google.devtools.ksp") version "<matching-ksp-version>"
}

dependencies {
    // Core agent & graph workflow runtime
    implementation("com.google.adk:google-adk-kotlin-core:2.0.0")

    // Built-in Dev UI (AdkDevServer) and HTTP API server (AdkApiServer)
    implementation("com.google.adk:google-adk-kotlin-webserver:2.0.0")

    // Zero-reflection KSP processor for @Tool and @Param annotations
    ksp("com.google.adk:google-adk-kotlin-processor:2.0.0")

    // Unit & integration testing utilities
    testImplementation("com.google.adk:google-adk-kotlin-testing:2.0.0")

    // Optional integrations (all version 2.0.0):
    // implementation("com.google.adk:google-adk-kotlin-integrations-spring:2.0.0")
    // implementation("com.google.adk:google-adk-kotlin-a2a:2.0.0")
}
```

**ADK for Java (Alternative — v1.16.0, not recommended for Kotlin-first projects):**
```kotlin
dependencies {
    implementation("com.google.adk:google-adk:1.16.0")
    implementation("com.google.adk:google-adk-dev:1.16.0")
}
```

### Minimum JDK & Kotlin Versions
Verified from `google/adk-kotlin`'s root `build.gradle.kts`:
- **Minimum JDK:** **JDK 17+** (`jvmToolchain(17)` default).
- **Minimum Kotlin:** **Kotlin 2.1+** (`kotlinCompatVersion = KotlinVersion.KOTLIN_2_1`; built with Kotlin `2.3.21`).
- **KSP:** Required if using `@Tool` / `@Param` compile-time schema generation (`google-adk-kotlin-processor`).

### Kotlin Ergonomics & Coroutine/Flow Interop
- **Native Coroutines & `Flow`:** `google/adk-kotlin` is coroutine-native end-to-end (suspending nodes, suspending callbacks, `Flow`-based event streaming). **No RxJava3 (`kotlinx-coroutines-rx3`) bridging is required.**
- **Zero-reflection `@Tool` definitions:** Annotate Kotlin methods with `@Tool` and parameters with `@Param("...")`; the KSP processor generates tool wrappers and JSON schemas at compile time.
- **Java interop (if needed):** `google/adk-kotlin` also exposes `CompletableFuture` and Reactive Streams `Publisher` adapters (`PublisherRunner`, `CompletableFutureSessionService`, `BaseFutureTool`), so standard Java libraries (e.g., DuckDB JDBC) integrate cleanly inside suspending tool/node blocks (wrap blocking JDBC calls in `withContext(Dispatchers.IO)`).

*Sources: [google/adk-kotlin `build.gradle.kts` & `settings.gradle.kts`](https://github.com/google/adk-kotlin), [adk.dev](https://adk.dev), [google/adk-java](https://github.com/google/adk-java).*
