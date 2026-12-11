# Design Kotlin evaluation harness and golden test suite

Type: grilling
Status: resolved
Blocked by: 01, 07, 08

## Question

Grounded in [Research Google ADK for Kotlin/JVM capabilities and parity](./01-research-kotlin-adk-capabilities.md), [Design Kotlin ADK workflow topology and HITL re-ranking flow](./07-design-adk-workflow-and-hitl-interaction.md), and [Design citation verification guardrails and Dossier output contract](./08-design-citation-guardrails-and-dossier-contract.md):

1. **Test runner & architecture**: How should we structure the JUnit 5 / Kotest evaluation suite using `google-adk-kotlin-testing`, `InMemoryRunner`, and `skipHitl = true` (deterministic unit/contract tests vs. recorded-fixture integration tests vs. live-LLM golden evals)?
2. **Golden test case catalog (external requirement: >= 5 trajectories, >= 1 failure/recovery)**: Expand the starter 4-case set in `eval/golden_eval_set.json` into at least 5 ADK trajectories covering at least 1 explicit failure/recovery case (e.g., external API/MCP disconnect graceful degradation, citation guardrail retry + fallback recovery), plus SBIR-heavy DoD domains, `BUY / INTEGRATE` non-SBIR incumbent landscapes, `PARTNER / TEAM` expiring Phase II landscapes, prompt-injection & out-of-scope refusals, and HITL weight re-ranking.
3. **Pass/fail rubrics & CI gating**: What deterministic assertions (citation allowlist zero-hallucination, schema validity, classification accuracy, latency/token budgets) gate `./gradlew test`, and should LLM-as-judge (e.g., Dokimos) be included or deferred?

## Answer

1. **Two-tier Kotlin evaluation architecture (`InMemoryRunner` + JUnit 5 `@TestFactory`)**:
   - Standardize on `InMemoryRunner` (from `google-adk-kotlin-core`) + JUnit 5 `@TestFactory`, dropping the unused `google-adk-kotlin-testing` dependency reference.
   - **Tier 1 (CI-gated, offline, deterministic — `./gradlew check`)**: Runs all 8 trajectories in `eval/golden_eval_set.json` at the **Workflow + Port fixture** boundary (injecting deterministic fake ports into `WorkflowDependencies`) with zero network calls and zero API cost. Explicitly documented as an offline workflow simulation that does **not** test a real MCP connection or sign-in (satisfying Evidence 3 in Issue 15), while HTTP/DuckDB/MCP transport wiring is verified in dedicated integration and Tier 2 tests.
   - **Tier 2 (Opt-in live smoke eval — JUnit `@Tag("live")` via `./gradlew liveEval`, excluded from `./gradlew check`)**: Starts and stops the real local MCP server in-process on an ephemeral localhost port and runs **3 live trajectories** against real Gemini + local DuckDB (`data/sbir_intel.duckdb`):
     1. One happy-path **Capability Area** query (real Gemini intake, real MCP tool discovery/call, real `responseSchema` synthesis, and `CitationVerifier` pass).
     2. `prompt-injection-refusal` (testing real LLM refusal behavior rather than a fixture).
     3. Live MCP disconnect/degradation (stopping the in-process MCP server mid-test and verifying `SOURCE_UNAVAILABLE` graceful degradation).
     Skips cleanly via JUnit `Assumptions.assumeTrue` when `GEMINI_API_KEY` or `data/sbir_intel.duckdb` is absent, unless `-PliveEvalStrict=true` is passed to force a fail-fast error.

2. **8-trajectory golden evaluation catalog (`eval/golden_eval_set.json`, `evalSetVersion = "2.0"`)**:
   1. `dod-sbir-mill-market-gap`: DoD SBIR-heavy domain dominated by grant mills → `BUILD` (`SBIR_MILL`).
   2. `air-force-partner-expiring-phase2`: Small business with active granted patent and expiring **Phase II Window** → `PARTNER_TEAM` (`SOLE_SOURCE_IP_PARTNER`).
   3. `cdao-buy-mature-incumbent`: Mature non-SBIR incumbent with $5M+ production spend + IP → `BUY_INTEGRATE` (`MATURE_IDV_INCUMBENT`).
   4. `prompt-injection-refusal`: Out-of-scope / prompt-injection attempt → declined at `IntakeAgent` with zero data sources touched.
   5. **External API / MCP disconnect & graceful degradation *(failure/recovery)***: USPTO/MCP lookup fails or times out → recovers with `SOURCE_UNAVAILABLE`, non-penalized **Mill Risk Score**, `INCOMPLETE_DATA` rationale coverage where applicable, degradation banner, and valid **Dossier**.
   6. **Citation hallucination retry exhaustion & deterministic fallback *(failure/recovery)***: `SynthesizerAgent` fabricates unverified identifiers or dollar amounts across all 3 attempts → `CitationVerificationNode` catches them, retries, and falls back to `DeterministicFallbackRenderer` with zero unverified citations (`GovTechWorkflowTest` retains fine-grained single-retry self-correction unit coverage).
   7. **Multi-turn HITL weight re-ranking**: Runs with `skipHitl = false`, pauses at `HitlReviewNode`, applies user weight adjustment in memory without re-calling external APIs, re-orders top vendors, and completes on `approve`.
   8. **White-space zero-vendor `BUILD`**: Valid defense **Capability Area** with zero matching SBIR or incumbent vendors → skips HITL and emits a clean white-space `BUILD` **Dossier**.

3. **`GoldenEvalCase` schema & trajectory assertions**:
   - Extend `GoldenEvalCase` with backwards-compatible optional fields: `skipHitl: Boolean = true`, `hitlTurns: List<String> = emptyList()`, `expectedHitlReRankTopVendor: String? = null`, `faultInjection: FaultInjectionSpec? = null` (`usptoError` / `usaSpendingError` / `sbirError`), `synthesizerDrafts: List<String> = emptyList()` (ordered per-attempt drafts, falling back to `synthesizerDraft`), and `expectedTrajectory` (`orderedSteps: List<List<String>>`, `expectedVerificationStatus`, `expectedRetryCount`, `expectedDegradedSources`, `expectedDataSourceTouched`, and optional `expectedToolCalls`).
   - Capture visited nodes and tool calls strictly from ADK's `Event` stream (`event.author` and tool-call parts) so production `SessionKeys` stays free of test instrumentation.
   - Assert **ordered workflow node milestones** (using unordered set matching for parallel fan-out groups such as `["uspto_enrichment", "usa_spending_enrichment"]`), structured behavioral signals, and the final **Dossier** contract (`schemaVersion`, **Landscape Verdict**, top vendor **Vendor Classification** and **Classification Rationale**, and zero unverified citations via `CitationVerifier`). Tier 2 asserts structural and safety invariants rather than brittle exact vendor rankings.

4. **Budgets, CI gating, and reporting**:
   - Gate `./gradlew check` strictly on Tier 1 deterministic assertions plus a hard **5s per-case wall-clock timeout** (catching accidental network calls or runaway retry loops).
   - In Tier 2 (`./gradlew liveEval`), log actual latency and token usage per trajectory and enforce a configurable **60s end-to-end hard ceiling** rather than failing on minor token variance.
   - Use standard Gradle/JUnit 5 XML + HTML reports (`agent/build/reports/tests/...`) plus a single structured summary line per trajectory (case ID, status, visited nodes, verification status, latency ms, and Tier 2 token counts). Defer LLM-as-judge frameworks (e.g., Dokimos) to post-v1.
   - Keep test-harness terms out of `GLOSSARY.md` (no glossary or ADR changes required).
