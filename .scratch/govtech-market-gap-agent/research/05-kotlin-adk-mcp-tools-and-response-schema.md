# Research: Kotlin ADK MCP Client/Server, `@Tool` Contracts, and Gemini `responseSchema`

**Ticket:** [11-research-kotlin-adk-mcp-tools-and-response-schema.md](../issues/11-research-kotlin-adk-mcp-tools-and-response-schema.md)  
**Date:** 2026-12-10  
**Primary Sources:**
- Bytecode & POM inspection of `com.google.adk:google-adk-kotlin-core-jvm:2.0.0` (Maven Central / Gradle cache)
- Bytecode inspection of `com.google.genai:google-genai:2.7.0` and `com.google.genai:google-genai-kotlin-jvm:2.4.0`
- Official `google/adk-kotlin` repository and `adk.dev` documentation
- Official `modelcontextprotocol/kotlin-sdk` repository (v0.16.0) and `modelcontextprotocol.io` docs
- Official Google Gemini API Structured Outputs documentation (`ai.google.dev`)

---

## Executive Summary

1. **MCP client in `google/adk-kotlin` v2.0.0:** First-class, built directly into `com.google.adk:google-adk-kotlin-core:2.0.0` (`com.google.adk.kt.tools.mcp.McpToolset` & `RemoteMcpToolsetConfig`), backed at runtime by the Java MCP SDK (`io.modelcontextprotocol.sdk:mcp:2.0.0`). It supports **Stdio**, **SSE**, and **Streamable HTTP** transports; dynamic per-call header injection (`headerProvider: suspend (ReadonlyContext) -> Map<String, String>`) for bearer/access tokens; allow-list and predicate tool filtering (`ToolFilter.allowList(...)` / `ToolFilter.Predicate`); and built-in disconnect/retry handling (`LOAD_RETRY_COUNT = 3`, `CALL_RETRY_COUNT = 4`, `RETRY_DELAY_MS = 100L`) with typed exceptions (`McpToolLoadingException`, `McpToolExecutionException`, `McpServerRejectedException`). Attach it to an `LlmAgent` via `.toolsets(...)` (not `.tools(...)`).
2. **MCP server in Kotlin/JVM:** Use the official Kotlin MCP SDK **`io.modelcontextprotocol:kotlin-sdk:0.16.0`** (Ktor-based) for building our local/remote MCP server. It supports **Stdio** (`StdioServerTransport`) and **Streamable HTTP** (`StreamableHttpServerTransport` / Ktor `mcpStreamableHttp` and `mcpStatelessStreamableHttp`), with built-in Host-header DNS-rebinding protection and session limits (`sessionIdleTimeout`, `maxSessions`). However, **bearer-token validation, OAuth enforcement, and per-tool RBAC/access control are not enforced by default by the MCP transport** — they must be layered via Ktor's `Authentication` (`bearer` / `jwt`) plugin around the `/mcp` route and explicit authorization checks in tool handlers.
3. **Registered ADK tools in `google/adk-kotlin` v2.0.0:** Use zero-reflection compile-time **`@Tool` + `@Param`** with the KSP processor **`com.google.adk:google-adk-kotlin-processor:2.0.0`** (which generates `.generatedTools()` on annotated classes and extracts KDoc comments when `description` is omitted), or subclass **`FunctionTool`** directly for programmatic schemas. For structured error contracts, `FunctionTool` automatically treats a returned `Map` containing a truthy `"error"` key (`FunctionTool.ERROR_KEY = "error"`) as a `TOOL_ERROR` (`InternalToolHelpers.errorEntryFailure`), while unhandled exceptions can be intercepted by `OnToolErrorCallback` or `ReflectAndRetryToolPlugin`.
4. **Gemini `responseSchema` enforcement:** Two distinct `Schema` / `GenerateContentConfig` APIs exist in this stack and must not be confused:
   - **Inside ADK `LlmAgent`:** `LlmAgent.Builder.outputSchema(com.google.adk.kt.types.Schema)` (and `com.google.adk.kt.types.GenerateContentConfig.Builder.responseSchema(Schema)`). When `outputSchema` is combined with active tools on the same `LlmAgent`, ADK automatically injects `SetModelResponseTool` (`set_model_response`) to bypass Gemini's tool+schema restriction and validates output via `SchemaUtils`.
   - **Direct `com.google.genai:google-genai:2.7.0` calls:** `GenerateContentConfig.builder().responseMimeType("application/json").responseSchema(Schema)` (OpenAPI 3.0.3 subset — **no `additionalProperties`** on `Schema.Builder`, so arbitrary `Map<String, T>` fields must be modeled as arrays of `{key, value}` objects or passed via `responseJsonSchema(Object)`). Both APIs are subject to Gemini's constrained-decoding grammar limits (nesting depth, large enums, and heavy `anyOf` unions can trigger `400 INVALID_ARGUMENT`).

---

## 1. MCP Client in `google/adk-kotlin` v2.0.0

*Verified directly from `com.google.adk:google-adk-kotlin-core-jvm:2.0.0` bytecode and POM (`google-adk-kotlin-core-jvm-2.0.0.pom`).*

### Dependency & Architecture
`google-adk-kotlin-core:2.0.0` includes MCP client support out of the box in `com.google.adk.kt.tools.mcp`, declaring a runtime dependency on `io.modelcontextprotocol.sdk:mcp:2.0.0` (the official Java MCP SDK) and `kotlinx-coroutines-reactor:1.10.2`.

Two configuration entry points exist:
1. **`McpToolset.McpToolsetConfig`** (JVM full transport support: Stdio, SSE, Streamable HTTP) — builds an `McpToolset` (which implements `com.google.adk.kt.tools.Toolset`).
2. **`RemoteMcpToolsetConfig`** (multiplatform-friendly remote-only config using `McpTransportConfig.StreamableHttp`, including an explicit `allowInsecureHttp: Boolean` flag for local `http://` dev endpoints).

### Supported Transports (`McpConnectionParameters`)
`McpConnectionParameters` is a sealed hierarchy with three transport configs:
- **Stdio:** `McpConnectionParameters.Stdio(serverParameters: io.modelcontextprotocol.client.transport.ServerParameters, timeoutDuration: java.time.Duration)` — spawns a local subprocess communicating over stdin/stdout.
- **SSE (legacy HTTP+SSE):** `McpConnectionParameters.Sse(url: String, sseEndpoint: String, headers: Map<String, String>, timeout: Duration, sseReadTimeout: Duration)`.
- **Streamable HTTP (recommended for remote/containerized servers):** `McpConnectionParameters.StreamableHttp(url: String, headers: Map<String, String>, timeout: Duration, readTimeout: Duration)` (also has a Java/Kotlin `.builder()`).

### Tool Discovery & `LlmAgent` Wiring
- `McpToolset` implements `Toolset` (not `BaseTool`), so it must be attached via **`LlmAgent.Builder.toolsets(...)`** (not `.tools(...)`).
- During agent execution, `McpToolset.getTools(readonlyContext)` opens/reuses a session via `McpSessionManager` (mutex-guarded, keyed by resolved headers), calls `tools/list` on the MCP server, converts each MCP JSON Schema into ADK `FunctionDeclaration` via `McpSchemaConverter`, and wraps each tool as an `McpTool : BaseTool`.
- Optional MCP Resources support is available via `useMcpResources = true` and `maxMcpResourceLength`, exposing `ListMcpResourcesCoreTool`, `ListMcpResourceTemplatesCoreTool`, and `LoadMcpResourceCoreTool`.

### Authentication & Bearer Token Headers
- **Static headers:** Passed directly in `McpConnectionParameters.StreamableHttp(url = ..., headers = mapOf("Authorization" to "Bearer ..."))` or `McpTransportConfig.StreamableHttp`.
- **Dynamic per-invocation headers (preferred for short-lived/rotated tokens):** Pass a suspending `headerProvider` lambda to `toToolset(headerProvider = { readonlyContext -> ... })` with signature `suspend (ReadonlyContext) -> Map<String, String>`. `McpSessionManager` keys cached sessions by the resolved header map, so token rotation or per-session credentials isolate sessions cleanly.
- **Note on client-side validation:** `McpToolset` attaches headers to outbound HTTP requests; it does **not** perform local token validation or OAuth token minting automatically — token acquisition/refresh lives in `headerProvider`, and token verification lives on the MCP server.

### Tool Filtering & Blocking
`McpToolsetConfig` and `RemoteMcpToolsetConfig` accept an optional `toolFilter: com.google.adk.kt.tools.ToolFilter`:
- **Static allow-list:** `ToolFilter.allowList("search_sbir_awards", "get_vendor_profile")` (backed by `ToolFilter.AllowList(Set<String>)`). Only listed tool names are exposed to the LLM; all other server tools are blocked at discovery time.
- **Dynamic predicate:** `ToolFilter.Predicate(ToolPredicate { baseTool, readonlyContext -> ... })` — allows blocking/allowing tools dynamically based on tool name, metadata, or session state.
- **Runtime call guardrails:** Combine `ToolFilter` (discovery-time allow-listing) with `LlmAgent`'s `BeforeToolCallback` (invocation-time argument/policy enforcement) for defense-in-depth.

### Server Disconnects, Retries & Error Handling
Inspecting `McpToolsetCore`, `McpTool`, and `McpToolException` reveals the exact resilience behavior:
- **Built-in retries:** `McpToolsetCore` defines `LOAD_RETRY_COUNT = 3`, `CALL_RETRY_COUNT = 4`, and `RETRY_DELAY_MS = 100L`, automatically retrying transient load/call failures and reopening stale sessions.
- **Typed exceptions:**
  - `McpToolException.McpToolLoadingException` — server unreachable, handshake failure, or `tools/list` failure after retries.
  - `McpToolException.McpToolExecutionException` — transport disconnect or execution failure during `tools/call`.
  - `McpToolException.McpToolDeclarationException` — invalid tool schema returned by server.
  - `McpServerRejectedException(message, cause, jsonRpcCode: Int?)` — explicit JSON-RPC error rejection from the server.
  - `McpToolsetCoreException` — core toolset/session lifecycle failure.
- **MCP tool-level error detection (`isError`):** `McpTool.detectErrorInResponse` calls `McpClientSessionKt.mcpResultFailure(result)`, which inspects returned `Map` payloads for truthy `"isError"` or `"is_error"` keys and classifies them as `"MCP_TOOL_ERROR"`.
- **Graceful agent recovery:** Attach an `OnToolErrorCallback` (or `ReflectAndRetryToolPlugin`) on the `LlmAgent` to catch `McpToolExecutionException` / `McpServerRejectedException` and return a structured degraded-status map (e.g., `SOURCE_UNAVAILABLE`) instead of crashing the workflow.

```kotlin
import com.google.adk.kt.tools.ToolFilter
import com.google.adk.kt.tools.mcp.McpConnectionParameters
import com.google.adk.kt.tools.mcp.McpToolset
import java.time.Duration

val mcpToolset = McpToolset.McpToolsetConfig(
    streamableHttpConnectionParams = McpConnectionParameters.StreamableHttp(
        url = "http://localhost:8081/mcp",
        timeout = Duration.ofSeconds(15),
        readTimeout = Duration.ofSeconds(30),
    ),
    toolFilter = ToolFilter.allowList("query_federal_intel"),
).toToolset(
    headerProvider = { _ ->
        mapOf("Authorization" to "Bearer ${System.getenv("MCP_BEARER_TOKEN")}")
    }
)

val agent = LlmAgent.builder()
    .name("intel_agent")
    .model(geminiModel)
    .toolsets(listOf(mcpToolset))
    .build()
```

*Sources: `com.google.adk:google-adk-kotlin-core-jvm:2.0.0` (`McpToolset.class`, `McpToolsetCore.class`, `McpConnectionParameters.class`, `RemoteMcpToolsetConfig.class`, `McpToolException.class`, `ToolFilter.class`), [google/adk-kotlin](https://github.com/google/adk-kotlin), [adk.dev](https://adk.dev).*

---

## 2. Official Kotlin/JVM MCP Server Library

*Verified from `modelcontextprotocol/kotlin-sdk` (GitHub / Maven Central) and `modelcontextprotocol.io`.*

### Library & Coordinates
The official Kotlin/JVM MCP SDK is **`io.modelcontextprotocol:kotlin-sdk`** (maintained under the `modelcontextprotocol` GitHub org with JetBrains/Ktor):
- **Latest stable Maven Central release:** **`0.16.0`** (`implementation("io.modelcontextprotocol:kotlin-sdk:0.16.0")`, or server-only module `kotlin-sdk-server`).
- **Alternative (already on ADK's runtime classpath):** `io.modelcontextprotocol.sdk:mcp:2.0.0` (the official Java MCP SDK, Reactor-based). For a pure-Kotlin coroutine codebase, **`io.modelcontextprotocol:kotlin-sdk:0.16.0`** is the idiomatic choice because it uses Kotlin coroutines, `kotlinx.serialization`, and Ktor natively, and speaks standard MCP JSON-RPC wire protocol compatible with ADK's `McpToolset` client.

### Supported Server Transports
1. **Stdio (`StdioServerTransport`):**
   - Coroutine-driven JSON-RPC framing over `System.in` / `System.out`.
   - Best for local single-process subprocess execution (`McpConnectionParameters.Stdio`).
   - **Trade-off:** No HTTP layer, so no bearer-token headers, network boundary, or multi-client access control; relies strictly on OS process isolation and environment variables.
2. **Streamable HTTP (`StreamableHttpServerTransport`, Ktor `mcpStreamableHttp` & `mcpStatelessStreamableHttp`):**
   - Modern MCP HTTP transport (superseding legacy SSE) integrated directly as Ktor routing extensions.
   - Stateful mode tracks sessions via the `Mcp-Session-Id` header and supports `sessionIdleTimeout` and `maxSessions` caps to mitigate resource exhaustion.
   - Stateless mode (`mcpStatelessStreamableHttp`) handles independent JSON-RPC POST requests without server-side session state — ideal for Cloud Run / horizontal scaling and stateless v1 tools.
   - **Built-in security:** Enforces DNS-rebinding protection by validating the HTTP `Host` header against an allowlist.

### Built-In Auth & Access-Control: Supported vs. Lacking
| Capability | Built into `kotlin-sdk:0.16.0`? | How to implement in Kotlin/Ktor |
|---|---|---|
| **DNS-rebinding `Host` header validation** | **Yes** (Streamable HTTP transport) | Configure allowed hosts on Streamable HTTP transport. |
| **Session resource caps (`maxSessions`, `sessionIdleTimeout`)** | **Yes** (Streamable HTTP transport) | Configure on `StreamableHttpServerTransport`. |
| **Bearer token / JWT / API key validation** | **No** (not enforced by MCP transport itself) | Wrap `mcpStreamableHttp` / `mcpStatelessStreamableHttp` inside Ktor `install(Authentication) { bearer("mcp-auth") { validate { ... } } }` and `authenticate("mcp-auth") { route("/mcp") { ... } }`. |
| **OAuth 2.1 Resource Server metadata & full auth server** | **Partial / Spec-level** (conformance schemas exist; no turnkey IdP/token validator) | Implement Ktor routes/plugins if full OAuth 2.1 is needed; for internal/v1 service-to-service auth, Ktor `bearer` plugin with constant-time secret/JWT check is sufficient. |
| **Per-tool RBAC / argument allow-listing / rate limiting** | **No** | Enforce explicitly inside tool handlers or Ktor interceptors (e.g., validate caller principal, read-only SQL/path bounds, per-IP/token rate limit). |
| **Stdio transport auth** | **No** (protocol has no auth header on stdio) | Process/OS boundary only; do not use stdio when demonstrating HTTP bearer-token auth. |

**Architecture implication:** To satisfy external requirements for MCP auth/token validation and disconnect/error verification cleanly, expose the MCP server over **Streamable HTTP** (`mcpStatelessStreamableHttp` or `mcpStreamableHttp`) wrapped in Ktor's `Authentication` (`bearer`) plugin, and connect from ADK using `McpConnectionParameters.StreamableHttp` + `headerProvider`.

*Sources: [modelcontextprotocol/kotlin-sdk](https://github.com/modelcontextprotocol/kotlin-sdk), [modelcontextprotocol.io](https://modelcontextprotocol.io).*

---

## 3. Registered ADK Tools (`@Tool` / `@Param` vs. `FunctionTool`)

*Verified from `com.google.adk:google-adk-kotlin-core-jvm:2.0.0` bytecode and `adk.dev` / `google/adk-kotlin` docs.*

### Registration Mechanisms in `google/adk-kotlin` v2.0.0
1. **KSP `@Tool` / `@Param` (Recommended — zero reflection):**
   - Add Gradle dependencies:
     ```kotlin
     plugins {
         id("com.google.devtools.ksp") version "2.1.20-2.0.1"
     }
     dependencies {
         implementation("com.google.adk:google-adk-kotlin-core:2.0.0")
         ksp("com.google.adk:google-adk-kotlin-processor:2.0.0")
     }
     ```
   - Exact annotation signatures (from `Tool.class` & `Param.class`):
     - `@Tool(name: String = "", description: String = "", requireConfirmation: Boolean = false, isLongRunning: Boolean = false, behavior: Behavior = ..., responseScheduling: FunctionResponseScheduling = ...)`
     - `@Param(description: String = "", name: String = "", required: Requiredness = Requiredness.AUTO)` where `Requiredness` is `AUTO | REQUIRED | OPTIONAL`.
   - At compile time, `google-adk-kotlin-processor` generates a `.generatedTools(): List<FunctionTool>` extension on the annotated class, synthesizing JSON parameter schemas and typed deserialization without JVM reflection.
2. **Direct `FunctionTool` subclassing (Programmatic):**
   - `com.google.adk.kt.tools.FunctionTool` is an `abstract class` extending `BaseTool`.
   - Implement `declaration(): FunctionDeclaration` and `suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any?`.
   - Useful when schemas are generated dynamically or when wrapping existing services without KSP.
3. **Other tool wrappers in v2.0.0:**
   - `NodeTool(node, name, description)` wraps any Graph Workflow `Node` as a `BaseTool`.
   - `ReflectiveTools.fromMethod(target, methodName)` exists in `com.google.adk.kt.interop` primarily for Java interop; prefer KSP `@Tool` in Kotlin.

### How KDoc / Javadoc Maps to Tool Metadata
- When `@Tool(description = "")` is omitted, **`google-adk-kotlin-processor` extracts the function's KDoc comment** as the tool's `description` sent to Gemini in `FunctionDeclaration`.
- For parameters, pass descriptions explicitly via `@Param("...")` (which maps directly into the parameter's `Schema.description`); explicit `@Tool(description = "...")` overrides KDoc when both are present.
- Generated `FunctionTool` instances also populate `customMetadata` with `FunctionTool.SOURCE_CLASS_METADATA_KEY` (`"adk_tool_source_class"`) and `FunctionTool.SOURCE_METHOD_METADATA_KEY` (`"adk_tool_source_method"`).

### Idiomatic Structured Error Return Contracts in Kotlin
Inspecting `FunctionTool.kt` and `InternalToolHelpers.kt` bytecode reveals how ADK Kotlin v2.0.0 detects and propagates tool errors:
- **Returning structured error maps (preferred for recoverable/expected failures):**
  - `FunctionTool.ERROR_KEY` is `"error"`.
  - `FunctionTool.detectErrorInResponse` delegates to `InternalToolHelpers.errorEntryFailure(response)`, which checks whether `response` is a `Map` containing a truthy `"error"` entry (non-empty `String`, `true`, non-zero `Number`, or non-empty `JsonPrimitive`) and flags it as `"TOOL_ERROR"` in telemetry/traces and retry plugins.
  - Idiomatic Kotlin contract: return a `@Serializable` data class (serialized to a map/JSON object) or `Map<String, Any?>` with explicit status + error metadata, e.g.:
    ```kotlin
    // Recoverable failure: model sees structured reason & ADK flags TOOL_ERROR
    mapOf(
        "status" to "SOURCE_UNAVAILABLE",
        "error" to "USPTO ODP rate limit exceeded (HTTP 429)",
        "retryable" to true,
        "source" to "USPTO_ODP",
    )
    ```
  - Including `"error"` ensures ADK's built-in `detectErrorInResponse`, OpenTelemetry error spans, and `ReflectAndRetryToolPlugin` automatically recognize the failure without crashing the turn.
- **Throwing exceptions + `OnToolErrorCallback` (for unexpected/infrastructure failures):**
  - If a tool throws an exception (or an `McpTool` throws `McpToolExecutionException`), `LlmAgent` invokes registered `OnToolErrorCallback`s (`suspend fun call(toolContext, tool, args, error): CallbackChoice<Unit, Map<String, Any?>>`), which can convert the exception into a safe structured fallback `Map<String, Any?>` returned to the model rather than aborting the workflow.
  - `ReflectAndRetryToolPlugin` (in `com.google.adk.kt.plugins`) can also wrap tool errors and prompt the model to self-correct up to `maxRetries`.

*Sources: `com.google.adk:google-adk-kotlin-core-jvm:2.0.0` (`Tool.class`, `Param.class`, `Requiredness.class`, `FunctionTool.class`, `InternalToolHelpers.class`, `OnToolErrorCallback.class`, `ReflectAndRetryToolPlugin.class`), [adk.dev](https://adk.dev).*

---

## 4. Gemini `responseSchema` Enforcement (`google-genai:2.7.0` & ADK `outputSchema`)

*Verified from `com.google.genai:google-genai:2.7.0` bytecode, `com.google.adk:google-adk-kotlin-core-jvm:2.0.0` bytecode, and `ai.google.dev` Structured Outputs docs.*

### Exact APIs: Two Layers in This Stack

#### A. Direct `com.google.genai:google-genai:2.7.0` API
For direct Gemini SDK calls (`client.models.generateContent(model, contents, config)`):
```kotlin
import com.google.genai.types.GenerateContentConfig
import com.google.genai.types.Schema
import com.google.genai.types.Type

val dossierSchema: Schema = Schema.builder()
    .type(Type.Known.OBJECT)
    .properties(
        mapOf(
            "schemaVersion" to Schema.builder().type(Type.Known.STRING).build(),
            "landscapeVerdict" to Schema.builder()
                .type(Type.Known.STRING)
                .enum_(listOf("BUILD", "BUY", "PARTNER"))
                .build(),
            "executiveSummary" to Schema.builder().type(Type.Known.STRING).build(),
            "vendors" to Schema.builder()
                .type(Type.Known.ARRAY)
                .items(vendorSchema)
                .build(),
        )
    )
    .required(listOf("schemaVersion", "landscapeVerdict", "executiveSummary", "vendors"))
    .propertyOrdering(listOf("schemaVersion", "landscapeVerdict", "executiveSummary", "vendors"))
    .build()

val config: GenerateContentConfig = GenerateContentConfig.builder()
    .responseMimeType("application/json")
    .responseSchema(dossierSchema)
    .build()
```
- `GenerateContentConfig.Builder` also provides **`responseJsonSchema(Object)`** (accepting a raw JSON Schema `Map`/object), which supports standard JSON Schema keywords (including `additionalProperties`, `$defs`/`$ref`) that the OpenAPI-3.0.3-based `com.google.genai.types.Schema` builder omits.
- Exact `com.google.genai.types.Schema.Builder` setters verified in v2.7.0: `type(Type | Type.Known | String)`, `properties(Map<String, Schema>)`, `required(List<String>)`, `propertyOrdering(List<String>)`, `items(Schema)`, `enum_(List<String>)`, `nullable(boolean)`, `anyOf(List<Schema>)`, `description(String)`, `format(String)`, `title(String)`, `pattern(String)`, `default_(Object)`, `example(Object)`, `minimum`/`maximum`, `minLength`/`maxLength`, `minItems`/`maxItems`, `minProperties`/`maxProperties`.
- **Important omission in `com.google.genai.types.Schema.Builder`:** There is **no `additionalProperties(...)` setter** on `com.google.genai.types.Schema.Builder` in v2.7.0.

#### B. Inside ADK `LlmAgent` (`com.google.adk:google-adk-kotlin-core:2.0.0`)
ADK Kotlin v2.0.0 uses its own **`com.google.adk.kt.types.Schema`** and **`com.google.adk.kt.types.GenerateContentConfig`** (converting to `google-genai-kotlin:2.4.0` internally):
- **`LlmAgent.Builder.outputSchema(com.google.adk.kt.types.Schema)`** + **`.outputKey("dossier_json")`**:
  - When the agent has **no tools**, ADK sets `responseMimeType = "application/json"` and `responseSchema = outputSchema` directly on the Gemini request.
  - When the agent has **both `outputSchema` and active tools**, ADK automatically injects **`SetModelResponseTool`** (`set_model_response`) so the model can invoke tools first and submit its final structured JSON through `set_model_response`, which ADK validates via `SchemaUtils.validateOutputSchema(...)` and stores in session state under `outputKey`.
- **`LlmAgent.Builder.generateContentConfig(com.google.adk.kt.types.GenerateContentConfig)`** also exposes `.responseMimeType("application/json")` and `.responseSchema(com.google.adk.kt.types.Schema)` directly.
- Unlike `com.google.genai.types.Schema`, ADK's `com.google.adk.kt.types.Schema.Builder` uses `.enumValues(...)` (not `.enum_(...)`) and includes `.additionalProperties(Any)`.

### Gemini Structured Output Schema Constraints & `Dossier` Design Implications
Because Gemini compiles `responseSchema` / `responseJsonSchema` into a constrained-decoding finite-state grammar, the following limits apply (`ai.google.dev`):
1. **Arbitrary `Map<String, T>` / dynamic-key objects:** `com.google.genai.types.Schema` has no `additionalProperties` field, and empty `OBJECT` schemas with no `properties` are rejected by Gemini. **Design rule for `Dossier`:** Never use open-ended `Map<String, ...>` fields in the Gemini-enforced schema — model key-value collections either as fixed-property `OBJECT`s (e.g., `SourceStatuses { sbir, uspto, usaSpending }`) or `ARRAY` of `{ key, value }` objects.
2. **Nesting depth & grammar complexity (`400 INVALID_ARGUMENT`):** Deeply nested object trees, large `enum` lists, and multi-branch `anyOf` unions multiply grammar states and can trigger `400 INVALID_ARGUMENT` ("schema produces a constraint that has too many states"). **Design rule:** Keep the Gemini-enforced `Dossier` schema shallow (<= 3–4 levels), keep enums small (e.g., 3–4 values like `BUILD`/`BUY`/`PARTNER` and `VERIFIED_MATCH`/`VERIFIED_ZERO`/`AMBIGUOUS_UNRESOLVED`/`SOURCE_UNAVAILABLE`), and avoid recursive `$ref` or deep `anyOf` unions.
3. **Nullable fields:** Supported via `nullable(true)` on `Schema.Builder` (or `type: ["string", "null"]` in `responseJsonSchema`). Prefer `nullable(true)` on optional scalar fields rather than `anyOf` unions to keep grammar state count low.
4. **Property ordering:** Use `propertyOrdering(...)` on `com.google.genai.types.Schema` when deterministic key ordering is desired in Gemini output (e.g., emitting `landscapeVerdict` and `citationIds` before free-form prose fields).
5. **Deterministic numeric integrity:** Even with `responseSchema` enforcing JSON structure, Gemini can still hallucinate numbers inside `NUMBER` fields. Keep all scoring math, obligation sums, and vendor tables assembled deterministically in Kotlin (per Ticket 08), and apply `responseSchema` / `outputSchema` to the structured `Dossier` synthesis contract (e.g., structured narrative sections, rationales, and cited executive/verdict fields) or validate/re-hydrate numeric fields from deterministic state post-synthesis.

*Sources: `com.google.genai:google-genai:2.7.0` (`GenerateContentConfig$Builder.class`, `Schema$Builder.class`, `Type$Known.class`), `com.google.adk:google-adk-kotlin-core-jvm:2.0.0` (`LlmAgent$Builder.class`, `SetModelResponseTool.class`, `SchemaUtils.class`, `com.google.adk.kt.types.Schema$Builder.class`), [Google AI for Developers — Structured Outputs](https://ai.google.dev/gemini-api/docs/structured-output).*
