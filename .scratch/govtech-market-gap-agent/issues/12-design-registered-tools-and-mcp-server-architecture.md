# Design registered ADK tools, MCP server boundary, and structured error contracts

Type: grilling
Status: resolved
Blocked by: 07, 11

## Question

Grounded in [Design Kotlin ADK workflow topology and HITL re-ranking flow](./07-design-adk-workflow-and-hitl-interaction.md) and [Research Kotlin ADK MCP client/server, @Tool contracts, and Gemini responseSchema](./11-research-kotlin-adk-mcp-tools-and-response-schema.md):

1. **Registered ADK toolset (>= 3 tools)**: Which at least 3 capabilities should be registered as formal ADK tools (e.g., local SBIR search, USPTO patent lookup, USASpending contract lookup, deterministic scoring) and how should they be invoked inside the Graph Workflow without losing deterministic scoring/guardrail guarantees?
2. **MCP server tool (>= 1 tool consumed via MCP client)**: Which tool(s) should be exposed through a real MCP server that our ADK agent consumes via an MCP client? What transport (stdio vs. Streamable HTTP), server/client naming, and auth/token mechanism should be used?
3. **KDoc/Javadoc, typed parameters, and structured error contracts**: What uniform KDoc/Javadoc convention, typed request/response parameter models, and structured error return contract (error code, retryable flag, message, source status) should every registered tool implement?

## Answer

### 1. Registered ADK Toolset (4 Formal Tools) & Deterministic Graph Invocation
Register **4 formal ADK tools**:
- **3 local KSP `@Tool` functions** (`com.google.adk:google-adk-kotlin-processor:2.0.0`):
  1. `search_sbir_awards` — hybrid semantic + keyword search against read-only `data/sbir_intel.duckdb`
  2. `lookup_usaspending_awards` — USASpending v2 Contracts & IDVs lookup (with 7-day cache)
  3. `score_govtech_landscape` — deterministic entity resolution, **Mill Risk Score**, **Phase II Window**, **Vendor Classification**, and **Landscape Verdict** computation
- **1 MCP-backed tool** discovered via ADK's `McpToolset`:
  4. `lookup_uspto_patents` — USPTO patent intelligence served by `gti-patent-mcp-server`

All 4 tools are invoked **deterministically from Graph workflow nodes** via ADK's tool execution path (`BaseTool.run` with `ToolContext` and `OnToolErrorCallback`), preserving Ticket 07's deterministic execution order, parallelism, and scoring math while routing every call through registered ADK schemas, callbacks, and OpenTelemetry tool spans.

### 2. MCP Server Boundary, Transport, Naming & Auth
- **Server**: Standalone Kotlin/Ktor MCP server (`io.modelcontextprotocol:kotlin-sdk:0.16.0`) named **`gti-patent-mcp-server`** serving **Streamable HTTP** at `/mcp`, wrapped in Ktor `Authentication { bearer }` validating `Authorization: Bearer <GTI_MCP_ACCESS_TOKEN>`.
- **Client**: ADK `McpToolset` named **`gti-adk-mcp-client`** injecting the bearer token via `headerProvider` and enforcing `ToolFilter.allowList(setOf("lookup_uspto_patents"))`.
- **Exposed server tools**:
  1. `lookup_uspto_patents` (allowed) — owns `USPTO_API_KEY`, the `concurrency = 1` USPTO Mutex, and the 14-day USPTO cache.
  2. `purge_patent_cache` (admin-only, blocked by default) — blocked on the client by `ToolFilter.allowList` and rejected on the server unless an admin scope is present, providing a real blocked-action verification target.

### 3. Uniform KDoc, Typed Contracts & Structured Error Payload
- Every registered tool (`@Tool` and MCP) documents a one-line KDoc summary, `@param` entries matching `@Param`, and `@return` contract, using typed `@Serializable` request/response DTOs.
- All recoverable tool failures return a shared **`ToolErrorPayload`** under ADK's `"error"` key (`FunctionTool.ERROR_KEY`):
  - `code: ToolErrorCode` (`RATE_LIMITED`, `UPSTREAM_TIMEOUT`, `UPSTREAM_5XX`, `AUTH_REJECTED`, `MCP_DISCONNECTED`, `TOOL_BLOCKED`, `INVALID_INPUT`)
  - `retryable: Boolean`
  - `message: String` (sanitized; never raw stack traces or secrets)
  - `sourceStatus: SourceStatus` (`SOURCE_UNAVAILABLE` | `AMBIGUOUS_UNRESOLVED` | `VERIFIED_ZERO`)
- Uncaught exceptions are intercepted by an ADK `OnToolErrorCallback` and normalized into `ToolErrorPayload`.

Recorded in [ADR-0001](../../../docs/adr/0001-uspto-standalone-mcp-server.md).
