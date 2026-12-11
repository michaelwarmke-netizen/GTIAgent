# Research Kotlin ADK MCP client/server, @Tool contracts, and Gemini responseSchema

Type: research
Status: resolved

## Question

What are the exact, official APIs in `google/adk-kotlin` v2.0.0, the Kotlin MCP SDK, and `com.google.genai:google-genai:2.7.0` needed to satisfy external requirements for registered tools, MCP integration, and Gemini response schema enforcement?

Specifically investigate from primary sources:
1. **MCP client in `google/adk-kotlin` v2.0.0**: Does `google-adk-kotlin` provide `McpToolset` or an MCP client integration (stdio, SSE, or Streamable HTTP)? How does it discover server tools, attach/validate bearer or access tokens, filter/block tools, and surface server-disconnect or transport errors?
2. **MCP server in Kotlin/JVM**: What is the current official Kotlin/JVM MCP server library (e.g., `io.modelcontextprotocol:kotlin-sdk`) and supported transports (stdio vs. Streamable HTTP)? What built-in auth, token validation, and access-control hooks does it provide vs. lack?
3. **Registered ADK tools (`@Tool` / `FunctionTool`)**: How are typed tools registered in `google-adk-kotlin` v2.0.0 (KSP `@Tool` / `@Param` vs. `FunctionTool`), how do KDoc/Javadoc comments surface in tool metadata, and what is the idiomatic structured error return contract in Kotlin?
4. **Gemini `responseSchema` enforcement**: What is the exact `com.google.genai:google-genai:2.7.0` `GenerateContentConfig.responseSchema(Schema)` API for enforcing a structured JSON schema (equivalent to Python's Pydantic `output_schema` / `response_schema`) on the agent's final `Dossier` output, including any schema limitations (nested objects, maps, enums, nullable fields)?

## Answer

Verified directly against `com.google.adk:google-adk-kotlin-core-jvm:2.0.0` and `com.google.genai:google-genai:2.7.0` JAR bytecode/POMs plus official `adk.dev`, `modelcontextprotocol/kotlin-sdk`, and `ai.google.dev` docs:

- **MCP client (`google/adk-kotlin` v2.0.0):** Built into `com.google.adk.kt.tools.mcp.McpToolset` (and `RemoteMcpToolsetConfig`), backed by `io.modelcontextprotocol.sdk:mcp:2.0.0`. Supports **Stdio**, **SSE**, and **Streamable HTTP** (`McpConnectionParameters.StreamableHttp`); attaches to `LlmAgent` via `.toolsets(...)`; injects per-call bearer headers via `toToolset(headerProvider = { ctx -> mapOf("Authorization" to "Bearer ...") })`; filters/blocks tools via `ToolFilter.allowList(...)` or `ToolFilter.Predicate`; retries disconnects (`LOAD_RETRY_COUNT = 3`, `CALL_RETRY_COUNT = 4`, `100ms` delay) before raising `McpToolLoadingException`, `McpToolExecutionException`, or `McpServerRejectedException` (and detects `"isError"`/`"is_error"` maps as `MCP_TOOL_ERROR`).
- **MCP server (Kotlin/JVM):** Use **`io.modelcontextprotocol:kotlin-sdk:0.16.0`** (Ktor + coroutines), which supports `StdioServerTransport` and Streamable HTTP (`mcpStreamableHttp` / `mcpStatelessStreamableHttp`) with built-in `Host` DNS-rebinding protection and session caps (`maxSessions`, `sessionIdleTimeout`). Bearer-token validation, OAuth, and per-tool RBAC are **not** built into the MCP transport itself — wrap the `/mcp` route in Ktor `Authentication` (`bearer`/`jwt`) and enforce tool-level checks in handlers.
- **Registered ADK tools (`@Tool`/`@Param` vs. `FunctionTool`):** Prefer KSP **`@Tool` + `@Param`** (`com.google.adk:google-adk-kotlin-processor:2.0.0`, zero reflection, generates `.generatedTools()`) — KDoc on `@Tool` functions populates tool `description` when omitted, and `@Param("...")` populates argument descriptions. For recoverable failures, return a `Map` (or serialized object) with a truthy `"error"` key (`FunctionTool.ERROR_KEY = "error"`), which `FunctionTool.detectErrorInResponse` flags as `TOOL_ERROR`; handle uncaught exceptions via `OnToolErrorCallback` or `ReflectAndRetryToolPlugin`.
- **Gemini `responseSchema` enforcement:** For direct `google-genai:2.7.0` calls, use `GenerateContentConfig.builder().responseMimeType("application/json").responseSchema(Schema)` (OpenAPI 3.0.3 subset — **no `additionalProperties`**, so avoid arbitrary `Map<String, T>` fields or use `responseJsonSchema(Object)`). Inside ADK `LlmAgent`, use `.outputSchema(com.google.adk.kt.types.Schema)` + `.outputKey(...)` (which automatically injects `SetModelResponseTool` when combined with active tools). Keep the `Dossier` schema shallow (<= 3–4 levels), enums small, and prefer `nullable(true)` over deep `anyOf` unions to avoid `400 INVALID_ARGUMENT` grammar-state rejections.

Full cited findings: [05-kotlin-adk-mcp-tools-and-response-schema.md](../research/05-kotlin-adk-mcp-tools-and-response-schema.md).
