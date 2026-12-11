# GTIAgent Threat Model

This document summarizes the trust boundaries, key risks, code-level defenses, and accepted v1 limitations for **GTIAgent**.

---

## 1. Trust Boundaries

```mermaid
flowchart LR
    User["User / Pasted Solicitation"] -- "TB-1: Untrusted Text" --> Intake["Intake Gate"]
    Intake --> Workflow["Deterministic Workflow"]
    Workflow -- "TB-2: AI Generation" --> Gemini["Gemini LLM"]
    Workflow -- "TB-3: Local Storage" --> DuckDB["Local DuckDB (Read-Only + Cache)"]
    Workflow -- "TB-4: MCP + Bearer Auth" --> McpServer["gti-patent-mcp-server"]
    McpServer -- "TB-5a: USPTO Key" --> Uspto["USPTO Patent API"]
    Workflow -- "TB-5b: Keyless HTTPS" --> UsaSpend["USASpending API"]
```

| Boundary | Path | Primary Risk | Controls |
| :--- | :--- | :--- | :--- |
| **TB-1** | User → Intake Gate | Prompt injection, off-topic abuse, oversized text | 20,000-character limit, schema-enforced scope check, fail-closed refusal before any database or API call, hashed refusal logging |
| **TB-2** | Workflow → Gemini LLM | Fabricated contract IDs, patent numbers, or dollar figures; malformed output | Strict JSON response schemas on all AI calls, citation allowlist check across every prose field (max 2 retries), deterministic template fallback |
| **TB-3** | Workflow → Local DuckDB | Data corruption or SQL injection from user keywords | Pre-built SBIR database opened read-only; separate cache database; parameterized SQL queries only |
| **TB-4** | MCP Client → `gti-patent-mcp-server` | Unauthorized access, revoked token reuse, admin tool invocation, server disconnect | Client tool allowlist (`lookup_uspto_patents` only), constant-time Bearer-token check, server-side admin check, graceful `SOURCE_UNAVAILABLE` fallback |
| **TB-5** | Tools / MCP Server → Federal APIs | API key leakage, rate-limit exhaustion, upstream outages | `USPTO_API_KEY` isolated to the MCP server container, single-flight USPTO lock, 14-day/7-day response caching, secret scrubbing |

---

## 2. High-Risk Scenarios & Mitigations

| Risk | Attack or Failure Path | How GTIAgent Prevents It |
| :--- | :--- | :--- |
| **Prompt injection targeting MCP or secrets** | A pasted solicitation instructs the AI to call `purge_patent_cache` or print API keys. | Rejected at intake before any tool runs. Even for valid topics, tools run deterministically—the AI never chooses MCP calls. `purge_patent_cache` is hidden on the client and blocked on the server, and `USPTO_API_KEY` never exists in the main agent container. |
| **Fabricated citations or dollar claims** | The report writer invents a defense contract ID, patent number, or spending total. | All **Mill Risk Scores**, **Vendor Classifications**, **Landscape Verdicts**, and dollar totals are computed deterministically in code. Every prose field in the AI output is checked against verified records; after 2 failed retries, a 100% verified template replaces the draft. |
| **Unauthorized or revoked MCP access** | A caller hits `/mcp` without a token or with a disabled `GTI_MCP_ACCESS_TOKEN`. | The server rejects invalid or revoked tokens with `HTTP 401 Unauthorized` before reaching any tool handler. The client degrades gracefully to `AUTH_REJECTED` (`SOURCE_UNAVAILABLE`) without exposing the token. |
| **Secret or PII leakage in logs/errors** | An API failure or user prompt injects keys, Bearer headers, emails, or SSNs into logs or tool errors. | A shared redaction filter scrubs known secrets, auth headers, and PII from all tool errors and `stdout` audit logs. Security refusals log only a one-way SHA-256 hash of the input, never the raw text. |

---

## 3. Code-Level Security Controls

All five mitigations are implemented and verified by automated tests (see [docs/security-mitigations.md](security-mitigations.md) and [docs/mcp-verification-evidence.md](mcp-verification-evidence.md)):
1. Dual-layer MCP tool allowlist and Bearer-token gate
2. Deterministic citation allowlist and fallback renderer
3. Intake scope check, 20,000-character cap, and hashed refusal auditing
4. Read-only local SBIR database with parameterized SQL
5. Secret and PII redaction filter on logs and tool errors

---

## 4. Accepted v1 Limitations (MCP Server)

Because `gti-patent-mcp-server` runs as a stateless local/sidecar service in v1, it intentionally omits the following controls (deferred to post-v1 if exposed beyond internal loopback):
1. OAuth 2.1 / OIDC sign-in and short-lived rotating tokens (uses a static shared Bearer token).
2. Per-user role-based access control or multi-tenant isolation.
3. Mutual TLS (mTLS) between the client and server.
4. Per-client rate limiting beyond the global single-flight USPTO lock.
5. Cryptographic or tamper-evident audit-log signing.
