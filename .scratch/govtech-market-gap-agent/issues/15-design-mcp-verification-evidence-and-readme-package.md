# Design MCP verification evidence package and README documentation updates

Type: grilling
Status: resolved
Blocked by: 09, 12, 14

## Question

Grounded in [Design Kotlin evaluation harness and golden test suite](./09-design-eval-harness-and-golden-suite.md), [Design registered ADK tools, MCP server boundary, and structured error contracts](./12-design-registered-tools-and-mcp-server-architecture.md), and [Design threat model document and code-level security mitigations](./14-design-threat-model-and-code-mitigations.md):

1. **Evidence 1 — Live MCP discovery & call record**: Where and in what format should we record the concrete names of the AI application, its MCP server, its MCP client, the discovered server tools, actual live tool calls, and the data sent?
2. **Evidence 2 — Disconnect, blocked-action, and disabled-token tests**: How should we design and document three separate live/integration verification tests—(a) calling a tool after stopping/disconnecting the MCP server (and how the design handles it), (b) blocked actions, and (c) disabled access tokens—plus an explicit list of which security controls the MCP server lacks?
3. **Evidence 3 — Earlier simulation disclosure**: How should the evidence record link to the earlier simulated evaluation and unit tests (`eval/golden_eval_set.json`, `GoldenEvalSetTest`, mocked `HttpTransport` tests) and explicitly state that they do not test a real MCP connection or sign-in?
4. **README completeness**: What sections must be added or updated in `README.md` so it clearly covers architecture, registered tool & MCP tool contracts (including structured error contracts), security posture (linking to the threat model and mitigations), and how to run the evals?

## Answer

### 1. Consolidated Evidence Record (`docs/mcp-verification-evidence.md`)
Store all three MCP verification evidence sections in a single self-contained document at **`docs/mcp-verification-evidence.md`**:
- **Evidence 1 (Live MCP Discovery & Call Record)**: Exact names (`GTIAgent`, `gti-patent-mcp-server`, `gti-adk-mcp-client`), live `tools/list` output showing both `lookup_uspto_patents` and `purge_patent_cache`, the client's filtered allowlist view (`lookup_uspto_patents` only), and a sanitized live `tools/call` request/response trace over Streamable HTTP.
- **Evidence 2 (Live Security & Failure Verification)**: Backed by a dedicated JUnit integration suite (`McpSecurityVerificationTest`, runnable via `./gradlew liveEval` or `./gradlew mcpVerify`) running against a real local `gti-patent-mcp-server` Ktor instance:
  1. **Server disconnect**: Start server → verify live call → stop server → invoke `lookup_uspto_patents` → assert `McpToolExecutionException` normalized to `ToolErrorPayload(code = MCP_DISCONNECTED, sourceStatus = SOURCE_UNAVAILABLE)` and graceful workflow degradation.
  2. **Blocked action**: Attempt `purge_patent_cache` via filtered `gti-adk-mcp-client` (blocked by `ToolFilter.allowList`) and directly against `/mcp` with a standard bearer token (rejected by server with `TOOL_BLOCKED`).
  3. **Disabled access token**: Disable/rotate `GTI_MCP_ACCESS_TOKEN` (or send revoked token) → assert HTTP `401 Unauthorized` → `McpServerRejectedException` → `ToolErrorPayload(code = AUTH_REJECTED, sourceStatus = SOURCE_UNAVAILABLE)`.
  - Followed immediately by the explicit list of 5 unsupported MCP server controls from Ticket 14.
- **Evidence 3 (Earlier Simulation Disclosure)**: Links to `eval/golden_eval_set.json`, `GoldenEvalSetTest`, and mocked `HttpTransport` unit tests, explicitly stating that those Tier 1 tests simulate tool ports in-memory and **do not test a real MCP connection or bearer-token sign-in**.

### 2. `README.md` Updates
Update `README.md` (in plain language per `AGENTS.md`) with 4 concrete sections:
1. **Architecture & Workflow Overview** (Graph DSL, DuckDB + local tools + `gti-patent-mcp-server`, HITL review, Gemini `responseSchema` + citation guardrails)
2. **Registered Tools & MCP Contracts** (table of all 4 ADK tools, MCP transport/auth, and `ToolErrorPayload` contract)
3. **Security Posture** (summary of the 5 code mitigations, linking to `docs/threat-model.md`, `docs/security-mitigations.md`, and `docs/mcp-verification-evidence.md`)
4. **Running Locally, Evals & Deployment** (`:ingest` CLI, `./gradlew check`, `./gradlew liveEval`, and link to `docs/deployment-cloud-run.md`)
