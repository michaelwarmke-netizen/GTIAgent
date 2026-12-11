# Design threat model document and code-level security mitigations

Type: grilling
Status: resolved
Blocked by: 07, 12

## Question

Grounded in [Design Kotlin ADK workflow topology and HITL re-ranking flow](./07-design-adk-workflow-and-hitl-interaction.md) and [Design registered ADK tools, MCP server boundary, and structured error contracts](./12-design-registered-tools-and-mcp-server-architecture.md):

1. **Threat model document scope & location**: Where should the threat modeling document live (e.g., `docs/threat-model.md`) and what exact trust boundaries (User -> ADK Agent -> Gemini LLM -> Local DuckDB -> MCP Client/Server -> External Federal APIs), capability surfaces (registered tools, MCP server, LLM generation), and high-risk combinations (e.g., prompt injection + external tool calls, fabricated citations/financial claims, MCP unauthorized tool invocation or token misuse) must it document?
2. **Code-level mitigations (>= 2 implemented in code)**: Which at least 2 concrete security mitigations will be implemented and verified in Kotlin code (e.g., MCP tool allowlist / blocked-action guard + bearer-token validation, citation allowlist verification + deterministic fallback, prompt-injection / out-of-scope gate, read-only DuckDB boundary, secret redaction)?
3. **Residual risk & server control gaps**: Which controls remain intentionally out of scope or unsupported by the local MCP server (to align with the MCP evidence disclosure)?

## Answer

### 1. Threat Model Document (`docs/threat-model.md`)
Document **5 trust boundaries**:
1. `User / Pasted Solicitation` → `IntakeAgent` (untrusted natural language / prompt injection)
2. `ADK Workflow` → `Gemini LLM` (hallucinated IDs/dollars, schema bypass)
3. `ADK Workflow` → `Local DuckDB` (`sbir_intel.duckdb` read-only vs. `api_cache.duckdb` read/write)
4. `gti-adk-mcp-client` → `gti-patent-mcp-server` (Streamable HTTP `/mcp`, Bearer auth, tool allowlist)
5. `Local Tools / MCP Server` → `External Federal APIs` (USPTO ODP with `USPTO_API_KEY`, USASpending v2)

Analyze **4 high-risk combinations**:
- Prompt injection in a pasted solicitation attempting unauthorized/admin MCP calls (`purge_patent_cache`) or secret exfiltration
- LLM fabrication of federal contract IDs, patent numbers, or dollar figures in a **Dossier**
- Unauthorized or revoked-token access to `gti-patent-mcp-server`
- Secret or PII leakage via tool errors or structured audit logs

### 2. Five Code-Level Security Mitigations (Documented in `docs/security-mitigations.md`)
Implement and verify **5 concrete mitigations** in Kotlin code (summarized in [docs/security-mitigations.md](../../../docs/security-mitigations.md)):
1. **MCP dual-layer tool allowlist & auth gate**: Client `ToolFilter.allowList(setOf("lookup_uspto_patents"))` + server Ktor `bearer` auth + server-side admin check rejecting `purge_patent_cache`.
2. **Deterministic citation allowlist & fallback guardrail**: `CitationVerificationNode` + `DeterministicFallbackRendererNode`.
3. **Intake scope & prompt-injection gate**: `ScopeSpec.inScope == false` + `20,000`-character cap short-circuiting to `RefusalNode` before any DB/MCP/API call.
4. **Read-only DuckDB boundary**: `duckdb.read_only=true` on `data/sbir_intel.duckdb` + parameterized JDBC queries only.
5. **Secret & PII redaction filter**: Scrubber stripping API keys, bearer tokens, and sensitive patterns from `ToolErrorPayload.message` and `stdout` audit logs.

### 3. Accepted v1 Residual Risks (Unsupported MCP Server Controls)
Explicitly disclose in both `docs/threat-model.md` and `docs/mcp-verification-evidence.md` that `gti-patent-mcp-server` in v1 lacks:
- OAuth 2.1 / OIDC identity federation and short-lived rotating tokens (uses static `GTI_MCP_ACCESS_TOKEN`)
- Per-user RBAC / multi-tenant isolation
- Mutual TLS (mTLS) between MCP client and server
- Per-client rate limiting beyond the global USPTO `concurrency = 1` Mutex
- Cryptographic / tamper-evident audit-log signing
