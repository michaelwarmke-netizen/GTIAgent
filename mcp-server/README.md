# `:mcp-server`

Standalone Ktor Netty Model Context Protocol (MCP) server (`gti-patent-mcp-server`) exposing USPTO patent lookups and admin-only cache purging over Streamable HTTP with bearer-token authentication.

## Key Files
- `PatentMcpServerMain.kt` — Thin CLI entrypoint (`--port`, `--no-cache`).
- `PatentMcpServer.kt` — Embedded Netty bootstrap, `/healthz` probe, and `/mcp` route wiring.
- `McpAuth.kt` — Constant-time bearer-token validator and `/mcp` authentication gate.
- `PatentMcpTools.kt` — Registers `lookup_uspto_patents` and admin-only `purge_patent_cache` tools with sanitized error payloads.

## Usage & Testing
```bash
./gradlew :mcp-server:run
./gradlew :mcp-server:test
```
