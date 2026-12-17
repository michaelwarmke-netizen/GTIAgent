# `:agent`

Google ADK (Kotlin) workflow application and HTTP server exposing the GovTech Market-Gap & Build/Buy/Partner intelligence agent.

## Key Files
- `AgentMain.kt` — CLI/server entrypoint (`--api`, `--port`, `--no-cache`, `--skip-hitl`, `--inline-json`, `--direct-uspto`, `--mock-llm`).
- `GovTechWorkflowFactory.kt` — Wires the resumable ADK workflow graph.
- `WorkflowContracts.kt` & `WorkflowStateHelpers.kt` — Ports, `WorkflowDependencies`, session keys, timing, and audit emission.
- `IntakeAndDiscoveryNodes.kt`, `EnrichmentAndScoringNodes.kt`, `HitlReviewNode.kt`, `SynthesisNodes.kt` — Individual graph node builders.
- `GovTechLocalTools.kt` & `ToolExecutionSupport.kt` — KSP-registered local ADK tools and sanitized error callback.
- `McpPatentClient.kt` & `McpResponseParser.kt` — Streamable HTTP MCP client adapter for USPTO patent lookups.
- `GeminiLlmPorts.kt`, `GeminiResponseSchemas.kt`, `LocalMockLlmPorts.kt` — Gemini adapters and `$0` local `--mock-llm` implementations.

## Usage & Testing
```bash
./gradlew :agent:run --args="--mock-llm --skip-hitl"
./gradlew :agent:test
./gradlew mcpVerify
```
