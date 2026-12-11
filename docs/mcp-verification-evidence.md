# MCP Verification Evidence

This record documents how **GTIAgent** connects to its patent lookup service over the Model Context Protocol (MCP), how it handles real failures and blocked actions, and which earlier tests are offline simulations.

---

## 1. Live Discovery & Tool Call

- **Application:** `GTIAgent`
- **MCP Server:** `gti-patent-mcp-server` (Streamable HTTP at `/mcp`, protected by a Bearer access token)
- **MCP Client:** `gti-adk-mcp-client`

### Discovered Tools vs. Allowed Tools
- **Server advertises (2 tools):**
  - `lookup_uspto_patents` — Looks up active, expired, and pending U.S. patents for a company (holds the USPTO API key, enforces one request at a time, and caches responses for 14 days).
  - `purge_patent_cache` — Admin-only tool that clears cached patent records.
- **Client allows (1 tool):** `lookup_uspto_patents` only. `purge_patent_cache` is hidden by the client's allowlist and never exposed to the workflow or AI model.

### Sample Live Call (Sanitized)
Sent to `POST /mcp` with `Authorization: Bearer [REDACTED]`:
```json
{
  "method": "tools/call",
  "params": {
    "name": "lookup_uspto_patents",
    "arguments": { "normalizedName": "starlight autonomy systems" }
  }
}
```

Returned (`HTTP 200 OK`):
```json
{
  "ipSummary": { "activeGrantedPatents": 2, "expiredGrantedPatents": 0, "pendingApplications": 1, "sourceStatus": "VERIFIED_MATCH" },
  "citations": [{ "source": "USPTO", "identifier": "11450200", "label": "Low-SWaP Optical Odometry Engine" }]
}
```

---

## 2. Live Failure & Security Tests

Verified against a real local `gti-patent-mcp-server` instance via `./gradlew mcpVerify` ([McpSecurityVerificationTest.kt](../agent/src/test/kotlin/com/govtech/intel/agent/McpSecurityVerificationTest.kt)):

| Scenario | What Was Tested | Verified Outcome |
| :--- | :--- | :--- |
| **Server disconnect** | Made a live patent lookup, stopped the server, then ran the lookup and full workflow again. | Client returned `MCP_DISCONNECTED` (`SOURCE_UNAVAILABLE`) with no leaked secrets. The workflow completed normally with a data-completeness warning banner. |
| **Blocked action** | Checked client tool discovery, then sent a direct request for `purge_patent_cache` using a standard Bearer token. | Hidden on the client allowlist and rejected by the server with `TOOL_BLOCKED`. Cache purge ran `0` times. |
| **Disabled access token** | Verified a working token, disabled it on the server, then retried both directly and through the client. | Server rejected the request with `HTTP 401 Unauthorized`; client returned `AUTH_REJECTED` (`SOURCE_UNAVAILABLE`) and scrubbed the token from error text. |

### Security Controls Not Implemented on `gti-patent-mcp-server` (v1)
Because v1 runs as a stateless local/sidecar service, the MCP server intentionally lacks:
1. OAuth 2.1 / OIDC sign-in and short-lived rotating tokens (uses a static shared Bearer token).
2. Per-user role-based access control or multi-tenant isolation.
3. Mutual TLS (mTLS) between the client and server.
4. Per-client rate limiting beyond the global single-flight USPTO lock.
5. Cryptographic or tamper-evident audit-log signing.

See [docs/threat-model.md](threat-model.md) for the full risk analysis.

---

## 3. Earlier Simulation Disclosure

The offline test suites run by `./gradlew check` use in-memory test doubles rather than live network services:
- [eval/golden_eval_set.json](../eval/golden_eval_set.json) and [GoldenEvalSetTest.kt](../agent/src/test/kotlin/com/govtech/intel/agent/GoldenEvalSetTest.kt)
- [GovTechWorkflowTest.kt](../agent/src/test/kotlin/com/govtech/intel/agent/GovTechWorkflowTest.kt)
- [ApiCacheAndClientsTest.kt](../core/src/test/kotlin/com/govtech/intel/clients/ApiCacheAndClientsTest.kt)

**Note:** These offline suites simulate tool responses in memory and **do not test a real MCP connection or Bearer-token sign-in**. Live MCP transport and authentication are tested separately in [McpSecurityVerificationTest.kt](../agent/src/test/kotlin/com/govtech/intel/agent/McpSecurityVerificationTest.kt) (`./gradlew mcpVerify`) and [LiveEvalTest.kt](../agent/src/test/kotlin/com/govtech/intel/agent/LiveEvalTest.kt) (`./gradlew liveEval`).
