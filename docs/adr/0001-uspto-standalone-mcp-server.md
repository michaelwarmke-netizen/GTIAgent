# Isolate USPTO Patent Intelligence Behind a Standalone Streamable HTTP MCP Server

We run **only** USPTO Patent Intelligence behind a standalone Kotlin/Ktor Model Context Protocol (MCP) server (`gti-patent-mcp-server`, Streamable HTTP at `/mcp` with Ktor Bearer-token auth), while keeping local SBIR DuckDB search, USASpending v2 lookups, and deterministic landscape scoring as in-process KSP `@Tool` functions invoked from ADK Graph nodes.

USPTO's Open Data Portal requires both a secret API key (`USPTO_API_KEY`) and strict `concurrency = 1` request serialization, making it a natural security and rate-limit boundary. Using Streamable HTTP with Ktor `Authentication { bearer }` (rather than Stdio) also provides a genuine HTTP bearer-token layer and allows exposing a restricted admin tool (`purge_patent_cache`) alongside `lookup_uspto_patents` so disconnect, blocked-action, and disabled-token security checks test real protocol boundaries.

## Considered Options

- **Expose local DuckDB SBIR search over Stdio MCP**: Rejected because Stdio lacks an HTTP bearer-token auth layer (making disabled-token verification artificial) and couples the 351 MB-backed DuckDB file to a separate subprocess.
- **Put all 4 tools behind MCP servers**: Rejected as unnecessary operational overhead for v1, since USASpending v2 is keyless and scoring is pure in-memory Kotlin math.

## Consequences

- `USPTO_API_KEY` is isolated strictly to `gti-patent-mcp-server` (never exposed to the main agent container in Cloud Run sidecar deployments).
- Local development and live tests start `gti-patent-mcp-server` alongside the agent (or in-process via Ktor test/embedded server), while offline Tier 1 evals continue to mock tool ports in-memory.
