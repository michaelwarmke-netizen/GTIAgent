# 08: Full-stack mocked-LLM integration test suite (`integrationTest`)

**What to build:** A dedicated, repeatable integration test suite runnable via a single Gradle task (`integrationTest`) that exercises the entire real agent harness stack end to end with only the LLM and embedding calls mocked. Rather than stubbing out in-memory ports, the suite ingests real multi-format fixture files into a real temporary DuckDB database (including incremental add and remove), queries real grant and document repositories, executes the real ADK workflow through the in-memory runner, connects over HTTP with a bearer token to a real in-process patent MCP server via the real MCP client, routes federal spending calls through a stubbed HTTP transport, and checks the headless API server's health endpoint. It verifies happy-path `Dossier` generation with grounded `[DOC]` citations alongside resilience and context-management behaviors across the full stack.

**Blocked by:** 02: Multi-format parsing, per-type chunking registry, and scanned-PDF OCR, 03: Side-by-side strategy overrides and incremental corpus management (`docs remove` & `docs sync`), 04: Supporting document retrieval in the Dossier workflow with verified `[DOC]` citations, 06: Resilient embedding calls and bounded single-layer tool retries, 07: Two-layer context management (token-threshold session compaction and priority prompt budgeting)

**Status:** ready-for-human

- [x] A root Gradle task (`integrationTest`) executes integration-tagged tests separately from fast unit tests (excluded from the default unit test task or cleanly tagged so CI can run them as a distinct stage)
- [x] Tests run completely offline with zero external API keys or network calls, mocking only LLM generation and embedding endpoints (and external spending HTTP responses at the transport boundary)
- [x] End-to-end happy path covers real DuckDB multi-format ingestion, real repository retrieval, real ADK workflow execution, real in-process patent MCP server communication with bearer-token auth, and verified `Dossier` output containing grounded `[DOC]` citations
- [x] End-to-end corpus lifecycle test confirms adding a document makes it retrievable and removing it prevents subsequent runs from retrieving or citing it without reindexing other documents
- [x] End-to-end resilience tests confirm transient LLM retry recovery, automatic failover to the fallback model after primary exhaustion, dual-exhaustion prominent error surfacing, and non-retriable error surfacing across the full workflow
- [x] End-to-end context-management test confirms multi-turn follow-up context and session compaction operate cleanly across invocations, and the headless API server health endpoint returns expected status for healthy and degraded states
- [x] All integration tests pass deterministically with reasonable timeouts and clean up temporary databases and in-process servers
