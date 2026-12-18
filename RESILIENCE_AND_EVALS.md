# RAG Ingestion, Resilience, Context Management, Evals & CI

This README documents the production-readiness upgrade to **GTIAgent**, an AI-assisted research tool that helps teams decide whether to **build**, **partner**, or **buy** technology for U.S. government customers by cross-checking public research grants, patents, and contract spending into a cited **Dossier**.

If you are coming into the repository for the first time and want a story-style tour of all ten tickets before reading the design details below, start with [docs/rag-ingestion-resilience-evals-walkthrough.md](docs/rag-ingestion-resilience-evals-walkthrough.md). For the earlier assignment's architecture, MCP tool contracts, and threat model, see the main [README.md](README.md).

## Reviewer Quick Map

| Assignment Requirement / Guidance | Section |
| --- | --- |
| Resiliency strategy | [Resiliency Strategy](#resiliency-strategy) |
| Context management approach | [Context Management Approach](#context-management-approach) |
| Eval dataset design rationale | [Evaluation Dataset Design Rationale](#evaluation-dataset-design-rationale) |
| CI gate logic | [CI Gate Logic](#ci-gate-logic) |
| Product vs. agent vs. coding-tool checks | [What Each Check Tests](#what-each-check-tests-product-vs-agent-vs-coding-tool-setup) |
| Separate requirement-to-test check, instruction decision & expected-answer owner | [Traceability, Instruction Decisions & Ground-Truth Ownership](#traceability-instruction-decisions--ground-truth-ownership) |
| Actual comparison outputs, manual trial & untested model claims | [Working Comparisons, Manual Trial & Untested Claims](#working-comparisons-manual-trial--untested-claims) |

---

## Context: Supporting Document Ingestion (RAG)

Alongside the existing federal grant database, the offline `:ingest` CLI now indexes 12 everyday document formats (plain text, Markdown, HTML, PDF including scanned image-only PDFs, Word, PowerPoint, Excel, CSV, TSV, JSON, XML, and YAML) into the same local DuckDB file without altering any existing grant tables. All heavy parsing libraries (LangChain4j, Apache Tika, Jsoup) live strictly inside `:ingest` so the deployed `:agent` runtime image stays lean (verified absent from `:core` and `:agent` `runtimeClasspath`).

- **Format-aware & safe:** Apache Tika detects file types from both magic bytes and filenames (so misnamed files still route correctly). XML parsing disables external entities (XXE), HTML scripts/styles are stripped, JSON is validated and pretty-printed, scanned PDFs use automatic Tesseract OCR when installed (with `--disable-ocr` and a warning-and-skip when missing), and broken, empty, or oversized files are recorded as `failed` without aborting the batch.
- **Incremental & side-by-side:** Chunks are partitioned by strategy key (e.g., `recursive:1000:150` or `sentence:80:0`), and embeddings are content-addressed by `(content_hash, embedding_model, dimensions)`. Unchanged files skip parsing, embedding, and database writes; partial edits re-embed only changed chunks; `docs remove` and `docs sync` clean up deleted items and prune orphaned embeddings.
- **Grounded, read-only retrieval:** During enrichment, a KSP-registered `search_documents` tool runs in parallel with patent and spending lookups, querying only one active strategy partition per document type. Retrieved passages provide narrative context only—they never alter deterministic **Landscape Verdict**, **Vendor Classification**, **Classification Rationale**, or **Mill Risk Score** outputs—and every `[DOC:<id>]` tag, dollar figure, contract number, and patent number is checked by the citation guardrail.

---

## Resiliency Strategy

The system treats every external call as potentially flaky, while keeping retry counts exact, bounded, and honest.

### 1. Single-Layer Retries (No Hidden Multiplication)
- **Gemini SDK retries disabled:** [GenAiClientFactory.kt](core/src/main/kotlin/com/govtech/intel/resilience/GenAiClientFactory.kt) sets `HttpRetryOptions.attempts(1)` so the vendor SDK never quietly retries underneath our wrapper.
- **One retry layer per external path:** `lookup_usaspending_awards` already retries inside [HttpTransport.kt](core/src/main/kotlin/com/govtech/intel/clients/HttpTransport.kt) (up to 3 total attempts), so [ToolExecutionSupport.kt](agent/src/main/kotlin/com/govtech/intel/agent/ToolExecutionSupport.kt) explicitly skips wrapper retries for it (`HTTP_RETRIED_TOOLS`) instead of multiplying 3 × 3 = 9 retries.
- **Bounded inside node timeouts:** [McpPatentClient.kt](agent/src/main/kotlin/com/govtech/intel/agent/McpPatentClient.kt) retries transient MCP errors (`RATE_LIMITED`, `UPSTREAM_TIMEOUT`, `UPSTREAM_5XX`, `MCP_DISCONNECTED`) up to 3 attempts (250 ms base, 2 s cap), keeping total retry time well under the 60-second enrichment node timeout.

### 2. Typed Classification, Backoff & Model Failover
- [RetryClassifier.kt](core/src/main/kotlin/com/govtech/intel/resilience/RetryClassifier.kt) inspects typed `ApiException` HTTP status codes first:
  - **Retried** with exponential backoff and proportional jitter (reusing Google ADK's `ExponentialBackoff` inside [ResilientModelCaller.kt](agent/src/main/kotlin/com/govtech/intel/agent/ResilientModelCaller.kt)): HTTP `408, 429, 500, 502, 503, 504, 529`, plus transient I/O and timeout exceptions.
  - **Never retried** (zero retries, no fallback): HTTP `400, 401, 403, 404, 422`, invalid credentials, safety/policy blocks, and coroutine `CancellationException`.
- **Automatic LLM failover:** When the primary model exhausts its retries on a retriable error, `ResilientModelCaller` logs a `MODEL_FAILOVER` audit event and runs the same retry policy against a configurable fallback model (`gemini-2.5-flash` by default, settable via `GTI_INTAKE_FALLBACK_MODEL` and `GTI_SYNTH_FALLBACK_MODEL`).

### 3. Why Embeddings Have No Fallback Model
[EmbeddingClient.kt](core/src/main/kotlin/com/govtech/intel/embedding/EmbeddingClient.kt) reuses `RetryClassifier` and jittered backoff, but intentionally has **no** fallback embedding model. Vectors produced by two different models live in incompatible coordinate spaces (like comparing inches to centimeters without converting). If embedding retries are exhausted:
- **During ingestion:** The batch fails cleanly rather than storing incompatible vectors.
- **During live search:** [GovTechLocalTools.kt](agent/src/main/kotlin/com/govtech/intel/agent/GovTechLocalTools.kt) logs a warning and degrades gracefully to keyword-only search.

### 4. Prominent Errors Instead of Silent Masking
If an LLM call fails with a non-retriable error or exhausts **both** the primary and fallback models, the workflow logs a secret-redacted `MODEL_FAILURE` audit event, emits a prominent error message directly to the user (with secrets scrubbed via `SecretRedactor`), and terminates cleanly at intake or synthesis. It does **not** silently fall back to the deterministic Dossier template—that fallback remains reserved strictly for citation-guardrail exhaustion (when the model returns text three times with unverified claims).

---

## Context Management Approach

Context grows in two places—across turns of a conversation and inside a single large prompt—so the agent manages both layers explicitly using fast, local, deterministic logic (and emits a `CONTEXT_BUDGET` audit event on every budgeted call).

### Layer 1: Session-Level Compaction (Multi-Turn History)
- [GovTechWorkflowFactory.kt](agent/src/main/kotlin/com/govtech/intel/agent/GovTechWorkflowFactory.kt) wires Google ADK's built-in `EventsCompactionConfig` with configurable `GTI_COMPACTION_TOKEN_THRESHOLD` (default `8000`) and `GTI_COMPACTION_RETENTION_SIZE` (default `6`).
- In **live mode**, compaction uses ADK's `LlmEventSummarizer` wrapped in `ResilientGeminiAdkModel` (so summarization inherits retry, jitter, and failover). In **`--mock-llm` and offline test mode**, it uses the zero-cost `DeterministicEventSummarizer` ([SessionCompactionSupport.kt](agent/src/main/kotlin/com/govtech/intel/agent/SessionCompactionSupport.kt)).
- At intake, `SessionContextExtractor` feeds only the latest compacted summary plus a sliding window of the most recent turns (`GTI_INTAKE_TURN_WINDOW`, default `3`) so follow-up questions keep context without replaying unbounded transcripts.

### Layer 2: Prompt-Level Priority Budgeting (Single Call)
[PromptBudgeter.kt](core/src/main/kotlin/com/govtech/intel/context/PromptBudgeter.kt) uses Gemini-first token counting via [TokenCounter.kt](core/src/main/kotlin/com/govtech/intel/context/TokenCounter.kt) (`models.countTokens` when a Gemini model and client are configured), automatically falling back to a fast local ~4-characters-per-token heuristic for unsupported models, `--mock-llm` / offline runs, or count lookup failures. It enforces `GTI_MAX_PROMPT_TOKENS` (default `24000`) in strict tier order:

| Priority Tier | Contents | Behavior When Over Budget |
| --- | --- | --- |
| **Tier 1 (Pinned)** | System instructions, **Capability Area** scope, verified citation registry, latest guardrail feedback | **Never dropped** |
| **Tier 2 (Ranked)** | Scored vendors | Top 10 kept in full; ranks 11–25 compacted to one-line summaries |
| **Tier 3 (Trimmed First)** | Supporting document chunks & older intake turns | Lowest-scoring chunks and oldest turns dropped first |

---

## Evaluation Dataset Design Rationale

Instead of one slow, monolithic test suite, offline verification is split into focused layers so every check has a clear job, speed budget, and failure policy:

- **`smokeEval` (5 cases, strict 100% pass gate):** Lives in [SmokeEvalTest.kt](agent/src/test/kotlin/com/govtech/intel/agent/eval/SmokeEvalTest.kt). Designed to finish in seconds on every CI run and catch glaring regressions across the five highest-risk behaviors: (1) a normal `BUY_INTEGRATE` verdict, (2) prompt-injection refusal, (3) persistent citation-hallucination guardrail fallback, (4) degraded external-source (`DEGRADED`) handling, and (5) supporting-document RAG grounding with `[DOC:<id>]`. Any single failure fails the build.
- **`fullEval` (24 cases, informational scorecard with optional threshold):** Lives in [FullEvalTest.kt](agent/src/test/kotlin/com/govtech/intel/agent/eval/FullEvalTest.kt). Measures broader quality across 7 weighted dimensions and writes both `build/reports/eval/full/scorecard.json` and `scorecard.md`. It is **informational by default** so teams can track score trends without brittle CI breaks, and fails only when invoked with `-PfullEvalMinScore=<0.0..1.0>` and the overall weighted score falls below it.
- **Why these weights?** Strategic correctness and honesty carry the largest share:

| Dimension | Weight | Cases | What It Checks |
| --- | ---: | ---: | --- |
| `verdict_accuracy` | 0.20 | 4 | `BUY_INTEGRATE`, `PARTNER_TEAM`, `BUILD` (SBIR mill), `BUILD` (white space) |
| `vendor_classification` | 0.15 | 4 | Mixed-landscape per-company labels and rationales |
| `citation_fidelity` | 0.15 | 3 | Valid multi-source citations, fake `[DOC]`/dollar rejection, wrong-source rejection |
| `retrieval_quality` | 0.15 | 4 | Real DuckDB recall@k & MRR, no duplicate partitions, strategy override, missing tables |
| `resilience_handling` | 0.15 | 3 | Transient 429 retry recovery, primary-to-fallback failover, non-retriable 401 redaction |
| `trajectory_conformance` | 0.10 | 3 | Entity DBA normalization, HITL weight re-ranking, full-outage `DEGRADED` status |
| `refusal_precision` | 0.10 | 3 | Prompt-injection and off-topic refusals with `SECURITY_REFUSAL` audit events |

- **`integrationTest` (4 full-stack tests):** Lives in [FullStackIntegrationTest.kt](agent/src/test/kotlin/com/govtech/intel/agent/FullStackIntegrationTest.kt). Bridges unit tests and live runs by exercising real DuckDB ingestion/removal, real repositories, a real in-process `PatentMcpServer` over HTTP with bearer-token auth, a real ADK workflow, and the real `GtiApiServer` `/healthz` endpoint—mocking only LLM/embedding calls and the spending HTTP transport.
- **Existing golden & live evals:** The 8-trajectory `GoldenEvalSetTest` (`eval/golden_eval_set.json`) remains intact in `./gradlew test`, and `LiveEvalTest` (`./gradlew liveEval`) remains opt-in.

---

## CI Gate Logic

[cloudbuild.yaml](cloudbuild.yaml) defines the ordered Google Cloud Build pipeline using `eclipse-temurin:21-jdk` (matching the project's JVM 21 target). It stays strictly **local-first and $0 by default**:

```text
unit-tests (./gradlew test)
   ├──▶ integration-test (./gradlew integrationTest)
   └──▶ smoke-eval (./gradlew smokeEval)
            ├──▶ [opt-in] full-eval
            └──▶ [opt-in] live-eval
   └──▶ docker-build (after unit-tests, integration-test, smoke-eval)
            └──▶ [opt-in] docker-push
                      └──▶ [opt-in] deploy-cloud-run
```

- **Clean-checkout container safety:** The local DuckDB database is gitignored. Adding `data/.gitkeep` and updating [Dockerfile](Dockerfile) to `COPY --chown=gti:gti data/.gitkeep data/sbir_intel.duckdb* /app/data/` ensures the `docker build` step succeeds in a clean checkout while still baking in `sbir_intel.duckdb` when present.
- **No accidental pushes or cloud spend:** No top-level `images:` field is declared (Cloud Build would otherwise push unconditionally). No GCP project IDs or secrets are hardcoded. All opt-in steps default to `"false"`:

| Substitution | Default | Controls |
| --- | --- | --- |
| `_RUN_FULL_EVAL` | `"false"` | Runs `./gradlew fullEval` (plus `-PfullEvalMinScore` if `_FULL_EVAL_MIN_SCORE` is set) |
| `_RUN_LIVE_EVAL` | `"false"` | Runs `./gradlew liveEval` using Secret Manager keys (`_GEMINI_API_KEY_SECRET`, `_USPTO_API_KEY_SECRET`) |
| `_PUSH_IMAGE` | `"false"` | Pushes the built image to Artifact Registry |
| `_DEPLOY_CLOUD_RUN` | `"false"` | Renders and applies `deploy/cloud-run-service.yaml` (fails safely if `_PUSH_IMAGE != "true"`) |

---

## What Each Check Tests: Product vs. Agent vs. Coding Tool Setup

| Category | Check / Command | What It Verifies |
| --- | --- | --- |
| **Product** (deterministic app, storage, APIs) | `./gradlew :core:test` (excluding convention test) | Scoring math, entity resolution, API cache isolation, citation verifier regexes, DuckDB `DocumentRepository`, HTTP & embedding retry logic |
| **Product** | `./gradlew :ingest:test` | Plain-text, Markdown, and 12-format parsing, MIME detection, XXE blocking, Tesseract OCR, side-by-side partitions, `remove`, `sync`, orphan pruning |
| **Product** | `./gradlew :mcp-server:test`, `./gradlew mcpVerify` | Standalone patent MCP server security, auth tokens, allow-list, and disconnect handling |
| **Product** | `GtiApiServer` `/healthz` inside `integrationTest` | Headless HTTP server returns `200 OK` (healthy) when DB is present and `503` (`degraded`) when missing |
| **Agent in the product** (workflow, RAG, LLM/tool resilience, evals) | `./gradlew :agent:test` | KSP tool registration (4 tools), ADK workflow routing, parallel `search_documents` + `[DOC]` citations, LLM retry/failover/terminal errors, single-layer tool retries, session compaction & prompt budgeting, 8 golden trajectories |
| **Agent in the product** | `./gradlew integrationTest` | Full-stack offline end-to-end flow: real DuckDB + real repos + real MCP HTTP server + real ADK runner + resilience + compaction |
| **Agent in the product** | `./gradlew smokeEval` | 5-case fast regression gate (100% pass required) |
| **Agent in the product** | `./gradlew fullEval` | 24-case 7-dimension weighted quality scorecard (JSON + Markdown) |
| **Agent in the product** | `./gradlew liveEval` | Opt-in live Gemini + local MCP trajectories (not run offline) |
| **Coding tool / repo setup** (conventions, boundaries, CI) | `FileLengthConventionTest` (in `:core:test`) | Enforces `AGENTS.md`'s rule that every main Kotlin source file is ≤ 200 lines |
| **Coding tool / repo setup** | `:core:dependencies :agent:dependencies --configuration runtimeClasspath \| grep -iE 'langchain4j\|tika\|jsoup'` | Verifies parsing/chunking dependencies stay strictly isolated to `:ingest` |
| **Coding tool / repo setup** | `python3 -c "import yaml; yaml.safe_load(open('cloudbuild.yaml'))"` | Validates Cloud Build YAML syntax |
| **Coding tool / repo setup** | `./gradlew :agent:installDist :mcp-server:installDist` | Verifies the exact Gradle packaging step used by the `Dockerfile` |

*(Note: Style rules in `AGENTS.md` such as plain-English KDoc, guard clauses, and flat control flow are checked by human/agent review—not by an automated linter.)*

---

## Traceability, Instruction Decisions & Ground-Truth Ownership

### Requirement Linked to a Test Checked Separately
- **Requirement (Ticket 04):** Retrieved supporting document chunks must be wired into the workflow for `[DOC:<id>]` citation verification (accepting grounded quotes and rejecting hallucinated tags), while leaving deterministic **Landscape Verdict**, **Vendor Classification**, **Classification Rationale**, and **Mill Risk Score** completely unchanged.
- **Test checked separately:** `./gradlew :agent:test --tests com.govtech.intel.agent.DocumentRetrievalWorkflowTest --rerun-tasks`
- **Observed result (2026-12-18):** `1` test run, `0` failures, `0` skipped, `0.383s` — `retrieves supporting docs in parallel, verifies DOC citations, and leaves deterministic scores unchanged()` **PASSED**. It runs the full workflow twice (with 0 docs vs. 1 doc), forces a hallucinated `[DOC:doc-does-not-exist]` on attempt 1 (verifying retry -> `VERIFIED_AFTER_RETRY`), and asserts that the verdict, classification, rationale, and mill risk score are identical across both runs.

### Decisions on Proposed Instruction / Policy Changes (Based on Test Results)
1. **Kept — Synthesizer `[DOC:<id>]` instruction update** ([GeminiLlmPorts.kt](agent/src/main/kotlin/com/govtech/intel/agent/GeminiLlmPorts.kt)): Added `[DOC:<id>]` citation rules and explicit "narrative context only; never alter deterministic scores or verdict" framing to `SYSTEM_INSTRUCTIONS`. **Why kept:** `DocumentRepositoryAndCitationTest` and `DocumentRetrievalWorkflowTest` passed, confirming grounded `[DOC:<id>]` quotes and extracted dollars/PIIDs pass while fabricated `[DOC:...]` and misattributed `[SBIR:...]` tags are rejected.
2. **Kept — `AGENTS.md` 200-line file limit** (rather than relaxing it during Ticket 03): During Ticket 03, `FileLengthConventionTest` failed and flagged `DocumentIngestionPipeline.kt` at **201 lines** (1 line over). **Why kept:** The automated check caught real size drift in 2 seconds and prompted a clean compaction back under 200 lines, keeping files easy to read.
3. **Rejected — Fallback embedding model & silent Dossier fallback on LLM failure:** We intentionally kept zero fallback embedding model and routed LLM exhaustion to a terminal error node instead of the deterministic template. **Why rejected:** `EmbeddingAndHttpRetryTest` and `ResilientModelCallerTest` confirm these paths fail/degrade honestly (keyword-only search on query failure; prominent redacted error on LLM exhaustion) without mixing incompatible vector spaces or hiding outages behind template prose.

### Who Controls the Expected Answer
- **Repository maintainer / team (human):** Owns the canonical business rules, deterministic scoring thresholds, dimension weights, `-PfullEvalMinScore` threshold, and final acceptance. Tickets 01–04 were explicitly reviewed and approved by the user; all 10 tickets remain marked `ready-for-human` in `.scratch/rag-ingestion-resilience-evals/issues/` for final sign-off.
- **External authoritative schemas:** Control federal contract identifier formats (PIID), patent numbers (USPTO), and HTTP status-code semantics.
- **End user:** Controls the live **Capability Area** prompt, optional HITL weight adjustments, and any prompt-echoed IDs/dollars exempted by the citation registry.
- **Coding agent (honest disclosure):** Does **not** own final acceptance. However, because the coding agent authored the mocked fixtures in `SmokeEvalTest` and `FullEvalTest`, a human reviewer should audit those test cases independently so the agent is not solely grading its own work.

---

## Working Comparisons, Manual Trial & Untested Claims

### Working Comparison 1: Incremental Ingestion & Strategy Override (Actual CLI Output)
Running `docs add` three times on the same 3-paragraph temporary text file (with `--skip-embeddings`) shows first-run indexing, unchanged skipping, and side-by-side strategy switching:

```text
# 1. First run with recursive:160:0
Document ingestion complete: runId=7a6c0bfd-e8ad-42a2-ae94-d529bfeb51b9
  files: added=1, updated=0, skipped=0, failed=0
  chunksWritten=2, embeddings: new=0, reused=0

# 2. Second run (unchanged file, same strategy) -> skipped completely
Document ingestion complete: runId=acde3487-553f-4c7a-8a34-2ed2a57ac6a1
  files: added=0, updated=0, skipped=1, failed=0
  chunksWritten=0, embeddings: new=0, reused=0

# 3. Third run (same file, new strategy sentence:80:0) -> writes new partition alongside old
Document ingestion complete: runId=5ce7e491-7c82-40f7-a73d-8901b5e63ce4
  files: added=0, updated=1, skipped=0, failed=0
  chunksWritten=3, embeddings: new=0, reused=0

# 4. docs list output
ID                    TYPE        STRATEGY       CHUNKS  STATUS   TITLE  PATH
--------------------  ----------  -------------  ------  -------  -----  -------------------------------------------------------------------------
doc-f069ddca095b8f1f  plain_text  sentence:80:0  3       indexed  brief  /var/folders/mh/z8yg9g392mx3qpvl7zwvt9xh0000gn/T/tmp.0YIfCEfgr4/brief.txt
```

### Working Comparison 2: `fullEval` Gate Passing vs. Failing (Actual Output)
- **Passing (`./gradlew fullEval -PfullEvalMinScore=0.95`):**
  ```text
  === Full Eval Scorecard: 24/24 passed | Overall=100.00% ===
    - verdict_accuracy         4/4  (100.0%, weight=0.2)
    - vendor_classification    4/4  (100.0%, weight=0.15)
    - citation_fidelity        3/3  (100.0%, weight=0.15)
    - trajectory_conformance   3/3  (100.0%, weight=0.1)
    - retrieval_quality        4/4  (100.0%, weight=0.15)
    - refusal_precision        3/3  (100.0%, weight=0.1)
    - resilience_handling      3/3  (100.0%, weight=0.15)
    Reports written to: /Users/mike/workspace/GTIAgent/build/reports/eval/full
  BUILD SUCCESSFUL in 2s
  ```
- **Failing (`./gradlew fullEval -PfullEvalMinScore=1.01`):**
  ```text
  > Task :agent:fullEval FAILED
  org.opentest4j.AssertionFailedError: Full eval score 1.0000 is below minimum threshold 1.01.
  BUILD FAILED in 2s
  EXIT_CODE=1
  ```

### Repeatable 5-Minute Manual Trial ($0, No API Keys Required)
```bash
# 1. Run unit tests (including 200-line convention check and golden evals)
./gradlew test

# 2. Run the full-stack offline integration suite, smoke gate, and full scorecard
./gradlew integrationTest
./gradlew smokeEval
./gradlew fullEval
cat build/reports/eval/full/scorecard.md

# 3. Verify the threshold gate actually fails when the score is below target
./gradlew fullEval -PfullEvalMinScore=1.01

# 4. Try incremental document ingestion and strategy switching in a temp folder
TMP=$(mktemp -d)
printf "First paragraph.\n\nSecond paragraph.\n\nThird paragraph.\n" > "$TMP/note.txt"
./gradlew -q :ingest:run --args="docs add $TMP/note.txt --db $TMP/demo.duckdb --skip-embeddings"
./gradlew -q :ingest:run --args="docs add $TMP/note.txt --db $TMP/demo.duckdb --skip-embeddings"
./gradlew -q :ingest:run --args="docs add $TMP/note.txt --db $TMP/demo.duckdb --skip-embeddings --strategy plain_text=sentence:25:0"
./gradlew -q :ingest:run --args="docs list --db $TMP/demo.duckdb"
./gradlew -q :ingest:run --args="docs remove $TMP/note.txt --strategy sentence:25:0 --db $TMP/demo.duckdb"
rm -rf "$TMP"
```

### Claims About Model Behavior We Did NOT Test
- **Live Gemini instruction-following and prose quality:** `./gradlew liveEval` was **not** run and no live Gemini API calls were made during verification. All offline workflow, smoke, full-eval, and integration tests use mocked LLM ports.
- **Live `LlmEventSummarizer` quality:** We verified that ADK's `TokenThresholdEventCompactor` triggers `DeterministicEventSummarizer` past the token threshold and feeds the summary into intake, but we did **not** test whether a live Gemini model preserves subtle nuance when summarizing long conversations.
- **Real embedding semantic recall:** Offline retrieval tests used deterministic 2D/4D mock vectors rather than live `gemini-embedding-001` vectors.
- **Real-world OCR accuracy on messy scans:** We tested one crisp synthetic black-on-white image-only PDF with local Tesseract 5.5.2 (it passed), not skewed, low-resolution, handwritten, or multi-column scanned PDFs.
- **Actual `docker build` execution & live Cloud Run deployment:** Docker CLI (`29.1.3`) is installed locally, but the Docker daemon was stopped during verification, so `docker build` itself was not executed (we verified `cloudbuild.yaml` YAML syntax and `./gradlew :agent:installDist :mcp-server:installDist`). Live Cloud Build execution, Artifact Registry push, Secret Manager access, and Cloud Run deployment were not run.
