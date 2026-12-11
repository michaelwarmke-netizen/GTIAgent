# Research: Typed Workflow Nodes vs. Main LLM Orchestrator + Sub-Agents

**Date:** 2026-12-10
**Primary Sources:** `google/adk-kotlin` (v2.0.0), Google ADK Documentation (`adk.dev` / `google.github.io/adk-docs` — Multi-Agent Systems, Workflow Agents, LLM Agents), Anthropic Engineering ("Building Effective Agents"), and this repository (`GovTechWorkflow.kt`, `GeminiLlmPorts.kt`, `HitlReplyParser.kt`, `CitationVerifier.kt`, `ScoringEngine.kt`, `GoldenEvalSetTest.kt`, `GLOSSARY.md`).

---

## Executive Summary

Building `GTIAgent` as a **Typed Workflow Nodes** graph (Google ADK for Kotlin 2.0's deterministic `workflow { ... }` DSL with LLMs confined to three narrow ports) is decisively better for this project than a traditional **Main LLM Orchestrator + Sub-Agents** architecture.

### Why Typed Workflow Nodes Fit `GTIAgent`

Every core requirement of `GTIAgent` favors deterministic code paths over runtime LLM orchestration:

1. **Auditable, repeatable recommendations:** High-stakes **Build / Partner / Buy** verdicts and vendor rankings must follow exact, version-controlled thresholds (`ScoringEngine.kt`) rather than probabilistic LLM judgment. Given identical evidence, the graph always produces the exact same scores, rankings, and verdict.
2. **Hard mathematical citation safety:** Federal acquisition teams have zero tolerance for invented contract IDs, patent numbers, or dollar amounts. Confining narrative generation to `SynthesizerLlmPort` and guarding it with `CitationVerifier` (plus a bounded 2-retry loop and a 100% verified template fallback) eliminates the multi-agent "telephone game" where facts drift across sub-agent handoffs.
3. **Predictable speed and low cost:** A typical `GTIAgent` run makes **2 LLM calls** on a fast, low-cost model (`gemini-3.5-flash-lite`) instead of **8–20+ calls** across a supervisor LLM and specialist sub-agents. Off-topic or unsafe prompts are refused after 1 call with zero database or web requests.
4. **Fair handling of flaky federal APIs:** Hard-wired parallel nodes with 60-second timeouts, local caching (`api_cache.duckdb`), and explicit `SOURCE_UNAVAILABLE` states guarantee that public API outages never silently turn into false `$0` spend or `0 patents` penalties.
5. **Instant human-in-the-loop (HITL) weight tuning:** Native `requestInput(...)` pauses let decision-makers adjust scoring priorities and re-rank in memory in milliseconds—with zero re-fetched APIs and zero risk of the LLM hallucinating new math.
6. **Fast, 100% offline automated testing:** Every external dependency sits behind a typed Kotlin interface, so `GoldenEvalSetTest` verifies the full end-to-end ADK workflow on every `./gradlew check` with zero API keys, zero network traffic, and zero flakiness.

### The Honest Trade-Off (and Future Escape Hatch)

Neither methodology is universally superior. **Main LLM Orchestrator + Sub-Agents** genuinely wins when the investigation path cannot be known upfront—such as open-ended research, dynamic tool discovery, or multi-turn exploratory conversations where users take the agent in unanticipated directions.

Crucially, choosing **Typed Workflow Nodes** today does **not** lock `GTIAgent` out of autonomous sub-agents tomorrow. Because ADK for Kotlin 2.0 treats `LlmAgent`, typed `node(...)`, and nested `Workflow`s uniformly as `Node`s, we can plug an optional exploratory sub-agent node downstream of `dossier_assembler` in the future if users ever want ad-hoc follow-up research—without compromising the determinism of the core scoring and verification pipeline.

> **Plain-English Note on Government Terms:** This document follows [`GLOSSARY.md`](../../../GLOSSARY.md). On first use, every federal contracting acronym is defined in everyday language: **DoD** (U.S. Department of Defense), **SBIR / STTR** (Small Business Innovation Research / Small Business Technology Transfer—public federal R&D grants for small U.S. businesses across Phase I feasibility, Phase II prototype, and Phase III production), **USPTO** (U.S. Patent and Trademark Office), **USASpending.gov** (the public federal contract spending database), **IDV** (Indefinite Delivery Vehicle—a pre-approved long-term government contract that lets agencies order quickly), and **DUNS / UEI** (9-digit legacy and 12-character modern company identification numbers used to match the same vendor across government databases).

---

## 1. Architecture Flow Diagrams

The two diagrams below compare the exact execution flow of our current system against a traditional Main LLM Orchestrator + Sub-Agents design solving the same GovTech market-gap problem.

### 1.1 Our Current Approach: Typed Workflow Nodes (Deterministic Graph)

Adapted from [`README.md`](../../../README.md). Control flow is wired in Kotlin (`GovTechWorkflow.kt`); AI is used only inside the three explicitly labeled nodes.

```mermaid
flowchart TD
    Start(["Your Question: Capability Area or Solicitation"]) --> Intake["1. Understand Scope (AI: IntakeLlmPort)"]
    Intake -- "Off-topic or unsafe prompt" --> Refusal["Decline Request (Zero database or web calls)"]
    Refusal --> EndNode(["Done"])

    Intake -- "Valid defense/govtech topic" --> Sbir["2. Search Federal R&D Grants (Local DuckDB, top 20 companies)"]
    Sbir --> Uspto["3a. Check Patent Records (USPTO API, Deterministic)"]
    Sbir --> Spend["3b. Check Government Spending & Major Vendors (USASpending API, Parallel)"]

    Uspto --> Join["JoinNode: Combine All Evidence"]
    Spend --> Join

    Join --> Score["4. Match Companies, Score Grant-Mill Risk & Rank Vendors (Pure Kotlin)"]

    Score -- "Review skipped or no vendors found" --> Synth
    Score -- "Default: human check-in" --> Hitl["5. Human Review Pause (requestInput: preview top 10 & adjust priorities)"]

    Hitl -- "Adjust scoring weights (max 5 loops)" --> Rescore["Re-Rank Instantly in Memory (Zero API calls)"]
    Rescore --> Hitl
    Hitl -- "Approve" --> Synth["6. Draft Final Report (AI: SynthesizerLlmPort)"]

    Synth --> Verify["7. Fact-Check Every Citation & Dollar Figure (CitationVerifier)"]
    Verify -- "Unverified claim found (up to 2 retries)" --> Synth
    Verify -- "Still unverified" --> Fallback["Use 100% Verified Deterministic Template"]
    Verify -- "All claims verified" --> Assemble["8. Save Structured Report & Show Summary"]
    Fallback --> Assemble
    Assemble --> EndNode
```

### 1.2 Traditional Approach: Main LLM Orchestrator + Sub-Agents

In a classic supervisor/coordinator design (Google ADK's Coordinator/Dispatcher or Anthropic's *Orchestrator-Workers*), a central LLM decides at runtime which specialist sub-agent to call, absorbs each sub-agent's text summary, and loops until it believes the report is ready.

```mermaid
flowchart TD
    O_Start(["Your Question: Capability Area or Solicitation"]) --> O_Coord["Main Orchestrator LLM (Plans & Routes Dynamically)"]

    O_Coord -- "transfer_to_agent / AgentTool" --> O_Intake["Intake Sub-Agent (LLM: Scope & Guardrail)"]
    O_Intake -- "Scope result" --> O_Coord

    O_Coord -- "Delegate research" --> O_Grant["Grant Research Sub-Agent (LLM + SBIR Tool)"]
    O_Coord -- "Delegate research" --> O_Patent["Patent Sub-Agent (LLM + USPTO Tool)"]
    O_Coord -- "Delegate research" --> O_Spend["Spending Sub-Agent (LLM + USASpending Tool)"]

    O_Grant -- "Text summary" --> O_Coord
    O_Patent -- "Text summary" --> O_Coord
    O_Spend -- "Text summary" --> O_Coord

    O_Coord -- "Delegate ranking" --> O_Score["Scoring & Ranking Sub-Agent (LLM + Math/Rules)"]
    O_Score -- "Ranked list" --> O_Coord

    O_Coord -- "Ask user for feedback" --> O_Chat["Conversational Turn (User Replies to Orchestrator)"]
    O_Chat -- "User changes priorities" --> O_Coord

    O_Coord -- "Delegate writing" --> O_Writer["Report Writer Sub-Agent (LLM: Drafts Dossier)"]
    O_Writer -- "Draft report" --> O_Coord

    O_Coord -- "Optional review" --> O_Reviewer["Reviewer Sub-Agent (LLM-as-Judge Fact Check)"]
    O_Reviewer -- "Pass or request revisions" --> O_Coord

    O_Coord -- "Final response" --> O_End(["Done"])
```

---

## 2. Head-to-Head Evidence Justifying the Conclusion

| Dimension | Typed Workflow Nodes (Current `GTIAgent`) | Main LLM Orchestrator + Sub-Agents |
|---|---|---|
| **Who controls execution order?** | Developer-authored Kotlin graph (`workflow { ... }`) | Central Orchestrator LLM at runtime |
| **Determinism & Repeatability** | High — identical evidence always yields identical scores, rankings, and verdict | Low — probabilistic planning, variable tool calls, and phrasing drift across runs |
| **Hallucination & Citation Safety** | Enforced by deterministic code (`CitationVerifier` + bounded 2-retry loop + verified template fallback) | Relies on prompt compliance or probabilistic LLM-as-judge review; numbers can drift across handoffs |
| **LLM Calls per Typical Run** | **2 calls** (Intake + Synthesizer), or 3 if user types free-form HITL text; capped at 4–5 even with max retries | **8–20+ calls** (orchestrator planning turns + each sub-agent's tool-calling loop + synthesis/review turns) |
| **Latency & Cost Predictability** | Tightly bounded; uses fast, low-cost `gemini-3.5-flash-lite` (`EnvironmentConfig.kt:27`) | Unpredictable; orchestrator typically requires a stronger/slower reasoning model plus compounding context tokens |
| **Parallelism & Failure Isolation** | Structural fan-out (`sbirDiscoveryNode.then(uspto, usaspending).joinTo(enrichmentJoin)`) + per-node 60s timeouts + explicit `SOURCE_UNAVAILABLE` states | Possible via `AgentTool` or `ParallelAgent`, but orchestrator may serialize calls or misinterpret API errors as `$0` / `0 patents` |
| **Human-in-the-Loop (HITL)** | Native `requestInput(...)` pause/resume + instant in-memory `LandscapeScorer.rerank` (zero API re-fetches, max 5 iterations) | Conversational back-and-forth; orchestrator may accidentally re-invoke research sub-agents or forget prior constraints |
| **Testability & Golden Evals** | 100% offline, deterministic JUnit 5 suite (`GoldenEvalSetTest`) with zero API keys or flakiness | Hard to unit-test trajectories; requires expensive LLM-as-judge evals and tolerates non-deterministic pass rates |
| **Open-Ended / Unplanned Tasks** | Rigid — only runs paths wired into the graph | High — orchestrator can improvise follow-up searches, combine unexpected tools, and pivot mid-task |

### 2.1 Determinism, Auditability & Repeatability

In `GTIAgent`, `LandscapeScorer.score` (`core/src/main/kotlin/com/govtech/intel/scoring/ScoringEngine.kt`, lines 123–147) and `MillRiskScorer.score` (lines 61–80) execute exact, version-controlled arithmetic:

- **Mill Risk Score** (0–100) combines non-transition SBIR volume (up to 50 points), proposal abstract similarity/recycling (up to 30 points), and patent absence (up to 20 points), capping vendors with fewer than 3 SBIR awards and fewer than 2 Phase II awards at 34 (`insufficientHistory`, lines 68–74).
- **Vendor Classification** (`classifyVendor`, lines 252–279) applies explicit thresholds: **BUY / INTEGRATE** requires at least `$5M` in non-grant DoD production spending or an active DoD IDV *plus* either an active granted patent or Phase III (`SR3`/`ST3`) spending; **PARTNER / TEAM** requires an `ACTIVE` or `RECENT` **Phase II Window**, at least 1 active granted patent, and a Mill Risk Score below 65; everything else classifies as **BUILD** with an explicit **Classification Rationale** (`SBIR_MILL`, `INCOMPLETE_DATA`, or `EARLY_STAGE_UNPROVEN`).
- Tie-breaking is deterministic (`compositeRankScore` descending, then `vendorId` ascending; line 291).
- Cross-database entity matching (`DUNS`, `UEI`, and `CompanyNameNormalizer`) plus cosine similarity over SBIR abstracts run in Kotlin + DuckDB rather than an LLM context window.

If a defense acquisition officer asks *"Why was Vendor X ranked #2 instead of #1?"*, every intermediate snapshot (`scope_spec`, `sbir_intel`, `ip_intel`, `spend_intel`, `scored_landscape`, `verified_citations`, `dossier_json`) is persisted in ADK session state (`SessionKeys`, `GovTechWorkflow.kt`, lines 93–112) and traceable to exact code lines.

In an **Orchestrator + Sub-Agents** design, even if you give a Scoring Sub-Agent a calculator tool, the upstream research sub-agents decide which vendors to include, which query parameters to pass, and how to summarize noisy JSON into prose. Running the exact same prompt twice can yield different vendor shortlists, different sub-scores, and even a different **Landscape Verdict**.

### 2.2 Hallucination Prevention & Citation Verification

In multi-agent hierarchies, information passes through multiple LLM summarization boundaries (Tool JSON → Sub-Agent prose → Orchestrator context → Writer Sub-Agent draft). Each handoff is a "telephone game" where a contract ID (`FA8649-21-C-0411`), patent number, or `$6.2M` figure can be rounded, conflated with another vendor, or fabricated. Relying on a *Reviewer Sub-Agent* (LLM-as-judge) to catch fabricated numbers only reduces—never eliminates—hallucinations, because the reviewer is itself probabilistic.

`GTIAgent` solves this structurally with **zero-trust deterministic verification**:

1. `VerifiedCitationRegistryBuilder.build` (`CitationVerifier.kt`, lines 21–56) harvests every authentic SBIR contract ID, USPTO patent number, USASpending award ID, and dollar figure directly from the typed tool outputs before the Synthesizer LLM ever runs.
2. `CitationVerifier.verify` (`CitationVerifier.kt`, lines 72–128) scans the AI-drafted Markdown for bracketed citations (`[SBIR:...]`, `[USPTO:...]`, `[USASpending:...]`), bare DoD contract numbers (`barePiidRegex`, line 68), bare patent numbers (`barePatentRegex`, line 69), and every dollar token (exact match or within 1% rounding tolerance, lines 179–183).
3. If *any* unverified token appears, `citation_verification` (`GovTechWorkflow.kt`, lines 438–480) feeds the exact offending tokens back to `synthesizer_agent` for up to **2 retries** (`MAX_SYNTH_ATTEMPTS = 3`, line 117).
4. If the LLM still fails on attempt 3, the graph deterministically routes to `deterministic_fallback_renderer` (`GovTechWorkflow.kt`, lines 482–507), which emits a **100% verified template Dossier** and records `VerificationStatus.FALLBACK_TEMPLATE` in the audit trail.

### 2.3 Latency, Token Cost & Predictability

- **Typed Workflow Nodes:** A standard run executes **exactly 2 LLM calls** (1 small JSON call in `intake_agent` + 1 narrative call in `synthesizer_agent`), plus at most 1 tiny call if a user enters free-form English during HITL review. Because the LLM is not asked to plan multi-step tool orchestration or do math, `GTIAgent` runs smoothly on a fast, low-cost model (`gemini-3.5-flash-lite` by default, `EnvironmentConfig.kt`, line 27). Out-of-scope or prompt-injection requests terminate at `refusal_node` after 1 call with **zero database or external API calls** (`GovTechWorkflow.kt`, lines 149, 186–192).
- **Main Orchestrator + Sub-Agents:** Every delegation round-trip costs at least two LLM turns (orchestrator decides to call sub-agent → sub-agent decides to call tool → sub-agent summarizes tool output → orchestrator absorbs summary and plans next step). Across 5–6 specialist sub-agents, a single query easily triggers **10–20+ LLM calls**, compounds context-window token costs at the orchestrator, and typically requires a heavier reasoning model for the coordinator to avoid delegation mistakes—multiplying both wall-clock latency and API spend.

### 2.4 Parallelism & Graceful Failure Isolation

Public federal APIs (especially USPTO Open Data Portal and USASpending v2) experience rate limits, transient 5xx errors, and slow responses.

- **Typed Workflow Nodes:** In `GovTechWorkflow.kt`, `sbir_discovery` fans out structurally to `uspto_enrichment` and `usaspending_enrichment` in parallel and synchronizes at `JoinNode("enrichment_join")` (line 152). Inside `usaspending_enrichment`, Kotlin coroutines (`coroutineScope` + `async`/`awaitAll`, lines 240–268) query all 20 vendors and up to 5 non-SBIR incumbents concurrently, while both enrichment nodes enforce explicit 60-second timeouts (`NodeConfig(timeout = 60.seconds)`, lines 211, 234). Caught exceptions map to `SourceStatus.SOURCE_UNAVAILABLE` (lines 218–223, 252–258), which `MillRiskScorer` guarantees contributes **0 penalty points** (`ScoringEngine.kt`, lines 83, 101) and `summarizeCompleteness` surfaces as a prominent data-completeness banner (lines 325–362)—never falsely reporting `$0` spend or `0 patents`.
- **Main Orchestrator + Sub-Agents:** Unless wrapped in a static `ParallelAgent`, an orchestrator LLM frequently calls sub-agents sequentially (adding 20–40+ seconds of latency). Worse, when a tool returns an HTTP 503 or timeout, an LLM sub-agent often either burns retries in a loop or writes *"No patents found"* in its summary—silently corrupting downstream scoring into a false zero.

### 2.5 Human-in-the-Loop (HITL) & Instant In-Memory Re-Ranking

`GTIAgent` pauses after scoring so a human decision-maker can inspect the top 10 vendors and adjust scoring weights (`mill_risk_avoidance`, `ip_strength`, `phase2_readiness`, `production_maturity`):

- **Typed Workflow Nodes:** `hitl_review` (`GovTechWorkflow.kt`, lines 354–407) uses ADK Kotlin 2.0's `requestInput(...)` with `ResumabilityConfig(isResumable = true)` (line 128). When the user adjusts weights, the graph routes to `deterministic_rescore` (lines 415–424), which calls `LandscapeScorer.rerank` directly on the in-memory `ScoredLandscape` in session state—**re-ranking in milliseconds with zero database queries, zero external API calls, and zero LLM calls** (when formatted as JSON or `key=value`), capped safely at `MAX_HITL_ITERATIONS = 5` (line 116).
- **Main Orchestrator + Sub-Agents:** Pausing mid-investigation in a conversational orchestrator is fragile. When a user says *"weight Phase II readiness higher,"* the orchestrator must decide whether to re-run scoring, re-fetch data, or manually reorder the Markdown table in its head—risking either redundant API calls or arithmetic hallucinations.

### 2.6 Testability, Golden Evals & Engineering Maintainability

- **Typed Workflow Nodes:** Because every dependency is injected via narrow Kotlin interfaces (`WorkflowDependencies`, `GovTechWorkflow.kt`, lines 68–79), `GoldenEvalSetTest` (`agent/src/test/kotlin/com/govtech/intel/agent/GoldenEvalSetTest.kt`, lines 64–175) runs the full ADK `Workflow` inside `InMemoryRunner` with **zero live API keys, zero network calls, and 100% deterministic assertions** across all 4 golden scenarios in `eval/golden_eval_set.json` (checking out-of-scope refusal, exact `LandscapeVerdict`, `VendorClassification`, `ClassificationRationale`, and zero unverified citations). Bugs are localized to a single typed Kotlin function with standard IDE debugging and stack traces.
- **Main Orchestrator + Sub-Agents:** Testing requires evaluating stochastic multi-turn trajectories. Changing one sub-agent's description can silently alter how the coordinator routes unrelated prompts. Regression testing usually requires live LLM calls and LLM-as-judge scoring, making CI slower, costlier, and noisier.

### 2.7 Where the Alternative Wins: Open-Ended & Unplanned Tasks

**Main Orchestrator + Sub-Agents** has one major structural advantage over a fixed graph:

- **Typed Workflow Nodes** can only execute paths explicitly wired into the graph. If a user asks an unanticipated follow-up—such as *"Wait, did Vendor X's founder previously spin out of MIT Lincoln Lab, and do they have any recent SAM.gov exclusions or press releases?"*—a fixed graph has no node or edge to pursue that tangent.
- **Main Orchestrator + Sub-Agents** thrives on open-ended, ill-structured tasks. Given a set of specialist agents and tools, the orchestrator can dynamically formulate hypotheses, follow newly discovered leads across arbitrary hops, and adapt its research plan based on intermediate findings.

---

## 3. Under the Hood: How Each Methodology Works

### Approach A: Typed Workflow Nodes (Our Current Architecture)

In Anthropic's taxonomy (*Building Effective Agents*), this is a **Workflow**: LLMs and tools are orchestrated through predefined, deterministic code paths. In Google ADK for Kotlin 2.0, the entire pipeline is declared as a strongly typed directed graph inside `GovTechWorkflowFactory.create` (`agent/src/main/kotlin/com/govtech/intel/agent/GovTechWorkflow.kt`, lines 131–168).

The graph wires **13 nodes** (12 typed `node<In, Out>` functions plus 1 `JoinNode("enrichment_join")`) with explicit, compile-time-checked transitions:

- **Deterministic control flow:** Every branch (`in_scope` / `out_of_scope`, `hitl` / `skip_hitl`, `approved` / `rescore`, `verified` / `retry` / `fallback`) is routed by Kotlin code setting `context.routes = listOf(Route.Tag(...))`. The LLM never decides which node runs next, how many API calls to make, or when to stop looping.
- **Typed data contracts & session state:** Nodes pass typed Kotlin data classes (`ScopeSpec`, `SbirIntel`, `IpIntel`, `SpendIntel`, `ScoredLandscape`) and persist canonical JSON snapshots under explicit `SessionKeys` (`GovTechWorkflow.kt`, lines 93–112).
- **LLMs strictly scoped to 3 narrow ports:**
  1. `IntakeLlmPort` (`GeminiIntakeLlmPort`, `GeminiLlmPorts.kt`, lines 14–55): Parses the user's **Capability Area** prompt into a structured `ScopeSpec` JSON (keywords, semantic query, DoD branches, industry codes, and an `inScope` safety flag). Even if the model returns malformed JSON, a deterministic fallback constructs a valid `ScopeSpec` (lines 46–53).
  2. `HitlReplyParser` (`HitlReplyParser.kt`, lines 15–85): During the human review pause, deterministic parsers handle `approve` tokens, JSON objects, and `key=value` pairs first (lines 27–30). Only if those fail does it call the optional `GeminiHitlFallbackParser` (`GeminiLlmPorts.kt`, lines 104–125) to translate free-form English (e.g., *"prioritize patents over Phase II timing"*) into normalized `ScoringWeights`.
  3. `SynthesizerLlmPort` (`GeminiSynthesizerLlmPort`, `GeminiLlmPorts.kt`, lines 57–102): Turns the already-computed `ScoredLandscape` and `VerifiedCitationRegistry` into a readable 6-section Markdown **Dossier**.
- **Deterministic core:** Everything else—local DuckDB grant search, company name normalization, USPTO patent lookup, USASpending contract lookup, **Mill Risk Score** math, **Phase II Window** timing, **Vendor Classification**, **Landscape Verdict**, and citation fact-checking—runs in pure Kotlin with zero LLM involvement.

### Approach B: Main LLM Orchestrator + Sub-Agents

In Google ADK's multi-agent documentation and Anthropic's *Orchestrator-Workers* pattern, a central coordinator `LlmAgent` sits at the top of a hierarchy of specialized `LlmAgent` sub-agents:

- **LLM-driven routing:** The coordinator holds a list of `sub_agents` (invoked via ADK's auto-injected `transfer_to_agent(agent_name=...)` action) or wraps specialist agents as `AgentTool` instances in its `tools` list. On every turn, the coordinator LLM reads the conversation history, decides which specialist to invoke next, formulates a natural-language task prompt for that sub-agent, and interprets the returned text.
- **Autonomous sub-agents:** Each sub-agent (Grant Researcher, Patent Analyst, Spending Researcher, Scorer, Report Writer) runs its own LLM reasoning loop—deciding which API queries to construct, how to handle empty or failed responses, and how to summarize findings back to the coordinator.
- **Dynamic loop termination:** There is no fixed execution graph. The coordinator decides at runtime whether it has enough evidence, whether to re-query a sub-agent, how to incorporate user feedback during a conversation, and whether the final report looks ready to send.

---

## 4. Decision Guide: When to Use Each Pattern

### Choose Typed Workflow Nodes When:
- **The pipeline shape is known upfront:** Every request follows a well-understood sequence of stages (scope → gather evidence → reconcile & score → human check → synthesize → verify).
- **Correctness, math, and compliance are non-negotiable:** Financial figures, legal/patent citations, risk scores, or procurement recommendations cannot tolerate probabilistic drift.
- **Latency, token budgets, and external rate limits are tight:** You need strict caps on LLM calls, retries, and external API traffic.
- **High-velocity engineering & deterministic CI matter:** You want fast, offline unit/integration tests and clear failure boundaries where code—not prompt engineering—enforces invariants.

### Choose Main LLM Orchestrator + Sub-Agents When:
- **The execution path cannot be predicted in advance:** Each user query may require a completely different combination of tools, follow-up hops, or domain specialists (e.g., an open-ended investigative analyst, a general-purpose software engineering agent, or a multi-department support concierge).
- **Dynamic decomposition is the core value:** The problem requires breaking an ambiguous goal into a variable number of subtasks at runtime (Anthropic's canonical *Orchestrator-Workers* case, such as editing an unknown set of files across a repository).
- **Multi-turn exploratory dialogue is primary:** Users iteratively steer the agent into new topics, ask ad-hoc follow-ups, and expect the agent to improvise new research angles without a developer adding new graph nodes.
- **Human review of approximate synthesis is acceptable:** Slight variation in trajectory or wording between runs is a minor trade-off compared to breadth of reasoning and adaptability.

> **Anthropic's Guiding Principle:** In *Building Effective Agents*, Anthropic explicitly advises teams to start with the simplest composable workflow pattern that solves the problem and only graduate to dynamic orchestrators or fully autonomous agents when fixed code paths cannot handle the task's variability.

---

## 5. Primary Sources

### External Architecture & SDK Documentation
- **Google ADK for Kotlin (`google/adk-kotlin` v2.0.0):** Graph-based workflow DSL (`workflow`, `node`, `JoinNode`, `Route`, `NodeConfig`, `requestInput`, `ResumabilityConfig`) — [github.com/google/adk-kotlin](https://github.com/google/adk-kotlin) and [adk.dev](https://adk.dev).
- **Google ADK Documentation — Multi-Agent Systems & Workflow Agents:** Coordinator/Dispatcher pattern, `sub_agents`, LLM-driven delegation (`transfer_to_agent`), explicit `AgentTool` invocation, and deterministic Workflow Agents vs. `LlmAgent` — [google.github.io/adk-docs/agents/multi-agents](https://google.github.io/adk-docs/agents/multi-agents/) and [google.github.io/adk-docs/agents/workflow-agents](https://google.github.io/adk-docs/agents/workflow-agents/).
- **Anthropic Engineering — "Building Effective Agents":** Workflows vs. Agents distinction, composable patterns (Prompt Chaining, Routing, Parallelization, Orchestrator-Workers, Evaluator-Optimizer), and guidance to prefer deterministic workflows over autonomous loops unless task variability demands dynamic planning — [anthropic.com/engineering/building-effective-agents](https://www.anthropic.com/engineering/building-effective-agents).

### Repository Codebase References
- **Workflow Graph & Node Definitions:** [`agent/src/main/kotlin/com/govtech/intel/agent/GovTechWorkflow.kt`](../../../agent/src/main/kotlin/com/govtech/intel/agent/GovTechWorkflow.kt) — `IntakeLlmPort` (L55–57), `SynthesizerLlmPort` (L59–66), `SessionKeys` (L93–112), `GovTechWorkflowFactory.create` (L131–168), parallel USPTO/USASpending fan-out & `JoinNode` (L152, L208–276), `hitl_review` & `requestInput` (L354–407), `deterministic_rescore` (L415–424), `citation_verification` retry/fallback loop (L438–507).
- **LLM Port Adapters:** [`agent/src/main/kotlin/com/govtech/intel/agent/GeminiLlmPorts.kt`](../../../agent/src/main/kotlin/com/govtech/intel/agent/GeminiLlmPorts.kt) — `GeminiIntakeLlmPort` (L14–55), `GeminiSynthesizerLlmPort` (L57–102), `GeminiHitlFallbackParser` (L104–125).
- **Deterministic HITL Reply Parser:** [`agent/src/main/kotlin/com/govtech/intel/agent/HitlReplyParser.kt`](../../../agent/src/main/kotlin/com/govtech/intel/agent/HitlReplyParser.kt) — `HitlReplyParser.parse` (L22–39).
- **Citation Guardrail:** [`core/src/main/kotlin/com/govtech/intel/dossier/CitationVerifier.kt`](../../../core/src/main/kotlin/com/govtech/intel/dossier/CitationVerifier.kt) — `VerifiedCitationRegistryBuilder.build` (L21–56), `CitationVerifier.verify` (L72–128).
- **Deterministic Scoring & Classification Engine:** [`core/src/main/kotlin/com/govtech/intel/scoring/ScoringEngine.kt`](../../../core/src/main/kotlin/com/govtech/intel/scoring/ScoringEngine.kt) — `Phase2WindowEvaluator` (L29–53), `MillRiskScorer` (L61–118), `LandscapeScorer.score` & `rerank` (L120–172), `classifyVendor` (L252–279), `computeLandscapeVerdict` (L296–313), `summarizeCompleteness` (L325–362).
- **Model Configuration:** [`core/src/main/kotlin/com/govtech/intel/config/EnvironmentConfig.kt`](../../../core/src/main/kotlin/com/govtech/intel/config/EnvironmentConfig.kt) — `DEFAULT_MODEL = "gemini-3.5-flash-lite"` (L27).
- **Offline Golden Evaluation Suite:** [`agent/src/test/kotlin/com/govtech/intel/agent/GoldenEvalSetTest.kt`](../../../agent/src/test/kotlin/com/govtech/intel/agent/GoldenEvalSetTest.kt) (L64–175) and [`eval/golden_eval_set.json`](../../../eval/golden_eval_set.json).
- **Project Vocabulary & Overview:** [`GLOSSARY.md`](../../../GLOSSARY.md) and [`README.md`](../../../README.md).
