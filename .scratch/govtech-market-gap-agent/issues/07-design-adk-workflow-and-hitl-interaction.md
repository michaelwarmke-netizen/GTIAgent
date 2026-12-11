# Design Kotlin ADK workflow topology and HITL re-ranking flow

Type: grilling
Status: resolved
Blocked by: 01, 05

## Question

Grounded in [Research Google ADK for Kotlin/JVM capabilities and parity](./01-research-kotlin-adk-capabilities.md) and [Design vendor entity resolution and deterministic scoring model](./05-design-entity-resolution-and-scoring-model.md):

1. **Agent & workflow topology**: Using the actual primitives available in Google ADK for Kotlin/JVM, how should we wire `IntakeAgent`, parallel fan-out (`SbirMillDetectorAgent`, `IpVerificationAgent`, `SpendAndVehicleAgent`), deterministic entity resolution, and `SynthesizerAgent`?
2. **Session state contracts**: What exact Kotlin data classes / JSON structures live in shared session state (`scope_spec`, `sbir_intel`, `ip_intel`, `spend_intel`, unified vendor table, scoring weights)?
3. **Intake scoping & solicitation handling**: How does `IntakeAgent` expand a natural-language **Capability Area** or pasted solicitation text into structured keywords, semantic queries, DoD branches, and NAICS/PSC codes — and when should it reject out-of-scope or prompt-injection inputs?
4. **HITL weight-adjustment pause**: How exactly does the Human-in-the-Loop pause, weight adjustment, deterministic re-ranking, and resume work inside ADK's built-in UI/runner?


## Answer

### 1. Graph Workflow Topology (`google/adk-kotlin` v2.0.0)
Use the native Kotlin ADK 2.0 Graph DSL (`workflow("govtech-market-gap") { ... }`) with a **two-stage discovery-then-enrichment** topology and deterministic Kotlin `node<In, Out>` stages for all data retrieval and scoring, reserving `LlmAgent` strictly for `IntakeAgent` and `SynthesizerAgent`:

1. **`IntakeAgent` (`LlmAgent`, `AgentMode.SINGLE_TURN`)**:
   - Accepts a short **Capability Area** or pasted solicitation text (capped at `20,000` characters).
   - Emits a structured `@Serializable ScopeSpec` (`capabilityAreaSummary`, `semanticQuery`, `keywords`, `dodBranches`, `naicsCodes`, `pscCodes`, `inScope: Boolean`, `rejectionReason: String?`).
   - Conditional `context.routes`: if `inScope == false` (non-GovTech/non-defense topic or prompt-injection attempt), short-circuit directly to `RefusalNode` → `End` without touching DuckDB or external APIs.
2. **`SbirDiscoveryNode` (`node<ScopeSpec, SbirIntel>`)**:
   - Runs hybrid semantic (`array_cosine_distance` via `gemini-embedding-001` `RETRIEVAL_QUERY`) + keyword search against read-only `data/sbir_intel.duckdb` (`sbir_awards` + `vendor_entities`).
   - Selects the **top 20** domain-matched SBIR vendors and loads their full SBIR history and precomputed `intra_vendor_mean_sim`.
3. **Parallel Enrichment Fan-Out (`sbirDiscovery.to(usptoEnrichment, usaSpendingEnrichment)` → `JoinNode`)**:
   - **`UsptoEnrichmentNode` (`node<SbirIntel, IpIntel>`)**: Queries USPTO ODP for the 20 SBIR vendors (respecting `concurrency = 1` Mutex and 14-day `api_cache.duckdb` cache).
   - **`UsaSpendingEnrichmentNode` (`node<SbirIntel, SpendIntel>`)**: Queries USASpending v2 (Contracts and IDVs separately, `concurrency <= 4`, 7-day cache) for the 20 SBIR vendors **plus** a single landscape query using `ScopeSpec` NAICS/PSC/keywords to surface up to **5 non-SBIR DoD incumbents**.
4. **`EntityResolutionAndScoringNode` (`node<JoinedIntel, ScoredLandscape>`)**:
   - Runs a quick cached post-join USPTO ODP lookup for the `<= 5` non-SBIR incumbents (reusing the `concurrency = 1` Mutex + 14-day cache) so `BUY / INTEGRATE` applies uniformly.
   - Non-SBIR incumbents receive `millRiskScore = null` (rendered as `N/A — Non-SBIR`, with `mill_risk_avoidance = 100` for composite ranking) and `phase2Window = NONE`.
   - Deterministically joins datasets, computes **Mill Risk Score**, **Phase II Window**, sub-scores, **Vendor Classification**, **Landscape Verdict**, and populates `verified_citations` (`VerifiedCitationRegistry`).
5. **`HitlReviewNode` (pre-synthesis pause via `requestInput(...)`)**:
   - Bypassed when `skipHitl: Boolean = false` is overridden to `true` (for automated/golden tests).
   - Renders a concise Markdown preview of the top-10 ranked vendors, **Vendor Classifications**, current **Landscape Verdict**, and active scoring weights (`0.30 / 0.25 / 0.25 / 0.20`), then calls `requestInput(...)`.
   - Parses user replies with a **deterministic parser first** (`approve`/`ok`/`continue`, JSON, or `key=value` overrides with auto-normalization to sum `1.0`), falling back to a single-turn `LlmAgent` (`GTI_INTAKE_MODEL`) only for free-form natural language (re-prompting if unparseable).
   - On weight change, routes via `context.routes` back to deterministic re-scoring (never re-fetching DuckDB/USPTO/USASpending), bounded to **max 5 iterations**. On approval (or iteration cap), routes to `SynthesizerAgent`.
6. **`SynthesizerAgent` (`LlmAgent`)**:
   - Consumes `ScoredLandscape` and produces the cited Markdown + JSON **Dossier** (guardrails and output contract defined in [Design citation verification guardrails and Dossier output contract](./08-design-citation-guardrails-and-dossier-contract.md)).

### 2. Typed Graph Payloads & Session State Contracts
Pass `@Serializable` Kotlin data classes directly along typed `node<In, Out>` edges **and** mirror these 7 canonical keys into ADK `Session` state for `AdkDevServer` inspection and `AfterModelCallback` citation verification:
- `scope_spec` (`ScopeSpec`)
- `sbir_intel` (`SbirIntel`)
- `ip_intel` (`IpIntel`)
- `spend_intel` (`SpendIntel`)
- `scoring_weights` (`ScoringWeights`)
- `scored_landscape` (`ScoredLandscape` — verdict, ranked vendors, HITL iteration, data-completeness summary)
- `verified_citations` (`VerifiedCitationRegistry` — deterministic allowlist of every SBIR contract/tracking number, USPTO patent/application number, and USASpending Award ID/PIID returned by data nodes)

### 3. Resilience, Timeouts & Model Configuration
- **Startup fail-fast**: Abort application startup if `data/sbir_intel.duckdb` is missing or unreadable.
- **External API degradation**: Enforce `15s` per-HTTP-request timeout (max 2 exponential-backoff retries on `429`/`5xx`) and `60s` branch-level `NodeConfig` timeouts on `UsptoEnrichmentNode` and `UsaSpendingEnrichmentNode`. Partial or total external API failure never crashes the workflow; affected vendors are marked `PARTIAL` / `UNRESOLVED` (non-penalized per Ticket 05) and surfaced via a data-degradation banner in the **Dossier**.
- **Model configuration**: Parameterize `GTI_INTAKE_MODEL` and `GTI_SYNTH_MODEL` via environment variables, both defaulting to `gemini-3.5-flash-lite` for immediate out-of-the-box compatibility with verified credentials.
