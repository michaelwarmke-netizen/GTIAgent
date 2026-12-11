# Design observability, tracing, and audit logging

Type: grilling
Status: resolved
Blocked by: 01, 07, 08

## Question

Grounded in [Research Google ADK for Kotlin/JVM capabilities and parity](./01-research-kotlin-adk-capabilities.md), [Design Kotlin ADK workflow topology and HITL re-ranking flow](./07-design-adk-workflow-and-hitl-interaction.md), and [Design citation verification guardrails and Dossier output contract](./08-design-citation-guardrails-and-dossier-contract.md):

1. **ADK callbacks & OTel spans**: How should we combine `google/adk-kotlin`'s native OpenTelemetry `invoke_workflow` / `invoke_node` spans with structured JSON logging across `IntakeAgent`, deterministic enrichment nodes, `HitlReviewNode`, and `SynthesizerAgent`?
2. **Audit log schema**: What fields must be recorded per run (session ID, `ScopeSpec` hash, DuckDB/USPTO/USASpending cache hit rates, per-node latency, token counts, HITL weight adjustments, guardrail violations/retries, and `data_completeness` summary) — and where are logs written (stdout JSON vs. local log file)?
3. **Redaction & safety**: What fields must never be logged (API keys, raw PII if any) and how should prompt-injection / out-of-scope refusals be audited?

## Answer

### 1. OpenTelemetry Spans & Structured JSON Logging
- **Native ADK OpenTelemetry**: Retain `google/adk-kotlin` v2.0.0's built-in OTel spans (`invoke_workflow`, `invoke_node`, tool, and LLM spans) with an optional OTLP exporter configured via `OTEL_EXPORTER_OTLP_ENDPOINT` (disabled by default locally so dev/CLI output stays clean).
- **Stdout-only structured JSON**: Emit structured JSON logs via SLF4J + Logback JSON encoder (`logstash-logback-encoder`) **exclusively to `stdout`** (Cloud Run's native logging channel; no local rotating log files in a stateless container).
- Every node-completion log line includes `traceId`, `sessionId`, `nodeName`, and `latencyMs`.

### 2. Run-Level Audit Log Schema (`RunAuditRecord`)
Emit a single structured `RunAuditRecord` JSON log event at workflow completion containing:
- `sessionId`, `traceId`, `scopeSpecHash` (SHA-256 of canonical `ScopeSpec`), `inScope`, and `rejectionReason` (when refused)
- `cacheStats`: hit/miss counts across DuckDB (`sbir_intel.duckdb`), USPTO cache, and USASpending cache
- `nodeLatenciesMs`: per-node duration map
- `tokenUsage`: input/output token counts per LLM node (`IntakeAgent`, `HitlFallbackParser`, `SynthesizerAgent`)
- `hitlIterations` and `appliedWeights`
- `citationAudit`: verification status, retry count, and rejected tokens
- `dataCompleteness`: overall status and per-source summary
- `mcpCallSummary`: MCP tool name, outcome code, and latency

### 3. Redaction & Refusal Auditing
- **Strict redaction**: Never log `GEMINI_API_KEY`, `USPTO_API_KEY`, `GTI_MCP_ACCESS_TOKEN`, `Authorization` headers, or raw pasted solicitations. Log only `scopeSpecHash` and a sanitized `capabilityAreaSummary` capped at `200` characters, passed through a secret/PII regex scrubber.
- **Security refusals**: Audit prompt-injection and out-of-scope rejections as `eventType = "SECURITY_REFUSAL"` with `rejectionReason` and `inputSha256`—never echoing raw attack payloads into logs.
