# GovTech Market-Gap & Build/Buy/Partner Intelligence Agent

> **Resilience, Context Management, Evals & CI Guide:** See [RESILIENCE_AND_EVALS.md](RESILIENCE_AND_EVALS.md) for the resiliency strategy, context management approach, eval dataset rationale, CI gate logic, working comparisons, and manual trial. For a plain-language tour of all 10 tickets, see [docs/rag-ingestion-resilience-evals-walkthrough.md](docs/rag-ingestion-resilience-evals-walkthrough.md).

This tool helps organizations quickly decide whether to build a new government technology product themselves, partner with an existing vendor, or buy an established solution. It automatically cross-checks public federal R&D grants, patent records, and actual government contract spending to separate companies that ship real products from "grant mills" that repeatedly win research funding without ever delivering usable technology. What looks like a crowded market on the surface is often an unsolved, well-funded opportunity, helping teams avoid wasted engineering budgets and bad partnerships. Instead of spending weeks manually digging through disconnected government databases, decision-makers get a clear, evidence-backed **Dossier** in minutes with every claim tied to a verifiable public record.

---

## Reviewer Quick Guide

If you are reviewing this project against the assignment requirements, every criterion and piece of verification evidence is linked below:

| Requirement / Evidence | What We Built | Where to Inspect |
| :--- | :--- | :--- |
| **1. Google ADK & Cloud Run deployability** | Built with Google ADK (Kotlin v2.0) and packaged as a two-container Cloud Run service (`Dockerfile` + sidecar manifest). | [Dockerfile](Dockerfile), [cloud-run-service.yaml](deploy/cloud-run-service.yaml), [docs/deployment-cloud-run.md](docs/deployment-cloud-run.md) |
| **2. ≥ 3 registered tools (≥ 1 via MCP) with KDoc, typed params & structured errors** | 4 formal ADK tools (3 local + 1 remote patent lookup via a standalone MCP server), all with full KDoc (Kotlin's Javadoc equivalent), strongly typed inputs/outputs, and uniform `ToolErrorPayload` errors. | [Registered Tools & MCP Contracts](#registered-tools--mcp-contracts), [RegisteredTools.kt](agent/src/main/kotlin/com/govtech/intel/agent/RegisteredTools.kt), [PatentMcpServer.kt](mcp-server/src/main/kotlin/com/govtech/intel/mcp/PatentMcpServer.kt), [ADR 0001](docs/adr/0001-uspto-standalone-mcp-server.md) |
| **3. Gemini output schema enforcement (`Dossier`)** | Enforces Gemini `responseSchema` on every AI step (the Kotlin equivalent of Pydantic schema enforcement), producing a schema-validated `DossierSynthesisOutput` merged into the final `Dossier` JSON. | [GeminiResponseSchemas.kt](agent/src/main/kotlin/com/govtech/intel/agent/GeminiResponseSchemas.kt), [ADR 0002](docs/adr/0002-response-schema-synthesis-projection.md) |
| **4. Threat model & ≥ 2 code mitigations** | Full threat model (trust boundaries, capability surface, high-risk combinations) plus 5 security mitigations implemented in Kotlin code. | [docs/threat-model.md](docs/threat-model.md), [docs/security-mitigations.md](docs/security-mitigations.md) |
| **5. Eval set (≥ 5 trajectories, ≥ 1 failure/recovery)** | 8 automated trajectories covering Build/Partner/Buy decisions, prompt-injection refusal, human-in-the-loop re-ranking, white-space markets, and **2 failure/recovery cases** (MCP/API disconnect + citation retry/fallback). | [eval/golden_eval_set.json](eval/golden_eval_set.json), [Running Tests & Evaluations](#running-tests--evaluations) |
| **6. README (architecture, tool contracts, security, evals)** | Covers architecture, tool & error contracts, security posture, and exact commands to run tests and evals. | This document |
| **Evidence 1–3 (Live MCP discovery, disconnect/control tests & simulation disclosure)** | Records exact app/client/server/tool names and live calls; separate tests for server disconnect, blocked admin actions, and disabled tokens + controls the server lacks; and discloses that offline tests are simulations. | [docs/mcp-verification-evidence.md](docs/mcp-verification-evidence.md) |

---

## How Decisions Are Made

For any **Capability Area** or pasted government solicitation you enter, the tool evaluates the top companies in that space and recommends a **Landscape Verdict** alongside per-company **Vendor Classifications**:

| Recommendation | When It Applies | What It Means for Your Team |
|---|---|---|
| **BUY / INTEGRATE** | An established vendor already has major government production spending ($5M+ or an active long-term contract vehicle) **and** proven technology (an active granted patent or a formal commercialization contract). | A mature, fielded product already exists—buying or integrating is usually faster and less risky than rebuilding. |
| **PARTNER / TEAM** | A smaller company holds an active granted patent, has a recent or active federal prototype award (**Phase II Window**) that allows fast-track follow-on contracts, and shows low **Mill Risk Score**. | A promising specialist with real intellectual property and a streamlined contracting path—ideal for teaming. |
| **BUILD** | The space is dominated by companies that repeatedly win early-stage research grants without patenting technology or reaching production—or there are no proven vendors yet. | The market is funded but unsolved—a strong candidate to build internally or bid directly. |

---

## Architecture & Workflow Overview

All data lookups, company matching, scoring math, and fact-checking are handled by **deterministic Kotlin code** (the same inputs always produce the same numbers) orchestrated in a **Google ADK (Kotlin v2.0)** Graph Workflow. Gemini is used only in three schema-enforced places—understanding your initial question (`ScopeSpec`), interpreting optional plain-English priority adjustments (`ScoringWeights`), and drafting the cited narrative (`DossierSynthesisOutput`, merged into the final `Dossier` JSON)—with **Gemini `responseSchema`** enforced on every LLM call (see [GeminiResponseSchemas.kt](agent/src/main/kotlin/com/govtech/intel/agent/GeminiResponseSchemas.kt) and [ADR 0002](docs/adr/0002-response-schema-synthesis-projection.md)).

```mermaid
flowchart TD
    Start(["Your Question: Capability Area or Solicitation"]) --> Intake["1. Understand Scope (Gemini responseSchema -> ScopeSpec)"]
    Intake -- "Off-topic or prompt injection" --> Refusal["Decline Request (SECURITY_REFUSAL audit; zero DB/API calls)"]
    Refusal --> EndNode(["Done"])

    Intake -- "Valid defense/govtech topic" --> Sbir["2. search_sbir_awards (Local KSP @Tool -> read-only DuckDB, top 20)"]
    Sbir --> Uspto["3a. lookup_uspto_patents (MCP Client -> gti-patent-mcp-server)"]
    Sbir --> Spend["3b. lookup_usaspending_awards (Local KSP @Tool -> USASpending v2)"]

    Uspto --> Join["Combine All Evidence"]
    Spend --> Join

    Join --> Score["4. score_govtech_landscape (Local KSP @Tool -> Deterministic Scoring)"]

    Score -- "Review skipped or zero vendors" --> Synth
    Score -- "Default: human check-in" --> Hitl["5. Human Review Pause (Preview top 10 & adjust priorities)"]

    Hitl -- "Adjust scoring weights" --> Rescore["Re-rank Instantly in Memory (No new API calls)"]
    Rescore --> Hitl
    Hitl -- "Approve" --> Synth["6. Draft Final Narrative (Gemini responseSchema -> DossierSynthesisOutput)"]

    Synth --> Verify["7. CitationVerificationNode (Verify every prose field & dollar figure)"]
    Verify -- "Unverified claim found (up to 2 retries)" --> Synth
    Verify -- "Still unverified" --> Fallback["DeterministicFallbackRenderer (100% Verified Template)"]
    Verify -- "All claims verified" --> Assemble["8. DossierAssemblerNode (Merge into canonical Dossier JSON + emit RunAuditRecord)"]
    Fallback --> Assemble
    Assemble --> EndNode
```

### Observability & Structured Audit Logging
- **Native ADK OpenTelemetry spans** (`invoke_workflow`, `invoke_node`, tool, and LLM spans) with optional OTLP export via `OTEL_EXPORTER_OTLP_ENDPOINT` (disabled by default locally).
- **Stdout-only structured JSON logs** via SLF4J + Logback (`logstash-logback-encoder`) emitting per-node latency (`NODE_COMPLETE`), hashed prompt refusals (`SECURITY_REFUSAL`), and a run-end `RunAuditRecord` covering cache hit rates, token usage, HITL iterations, citation verification status, data completeness, and MCP call summaries.

---

## Registered Tools & MCP Contracts

GTIAgent registers **4 formal ADK tools** invoked deterministically from workflow nodes through ADK's tool execution path and `OnToolErrorCallback`. Every tool method is documented with complete **KDoc** (Kotlin's Javadoc equivalent), uses strongly typed request/response models, and returns a uniform structured error payload on failure (see [RegisteredTools.kt](agent/src/main/kotlin/com/govtech/intel/agent/RegisteredTools.kt) and [PatentMcpServer.kt](mcp-server/src/main/kotlin/com/govtech/intel/mcp/PatentMcpServer.kt)):

| Tool Name | Registration | Transport & Auth | Purpose |
| :--- | :--- | :--- | :--- |
| `search_sbir_awards` | Local KSP `@Tool` (`GovTechLocalTools`) | In-process (read-only `data/sbir_intel.duckdb`) | Hybrid semantic (768-dim cosine scan) + keyword search across ~207,000 federal R&D awards. |
| `lookup_usaspending_awards` | Local KSP `@Tool` (`GovTechLocalTools`) | Keyless HTTPS (`api.usaspending.gov`) + 7-day cache | Checks DoD production contracts, active long-term contract vehicles (IDVs), and top non-SBIR incumbents. |
| `score_govtech_landscape` | Local KSP `@Tool` (`GovTechLocalTools`) | In-process deterministic Kotlin | Computes **Mill Risk Score**, **Phase II Window**, **Vendor Classifications**, and **Landscape Verdict**. |
| `lookup_uspto_patents` | Remote MCP tool via ADK `McpToolset` (`gti-adk-mcp-client`) | Streamable HTTP (`POST /mcp`) + `Authorization: Bearer <GTI_MCP_ACCESS_TOKEN>` | Served by standalone Ktor server **`gti-patent-mcp-server`**, which isolates `USPTO_API_KEY`, enforces `concurrency = 1`, and caches responses for 14 days. |

- **Admin tool isolation:** `gti-patent-mcp-server` also defines an administrative `purge_patent_cache` tool that is hidden from the agent by `ToolFilter.allowList("lookup_uspto_patents")` and independently rejected by the server with `TOOL_BLOCKED` for non-admin tokens.
- **Uniform structured error contract (`ToolErrorPayload`):** Every recoverable tool failure and intercepted exception returns a sanitized payload under ADK's `"error"` key containing `code` (`RATE_LIMITED`, `UPSTREAM_TIMEOUT`, `UPSTREAM_5XX`, `AUTH_REJECTED`, `MCP_DISCONNECTED`, `TOOL_BLOCKED`, `INVALID_INPUT`), `retryable`, `message` (scrubbed of secrets/PII), and `sourceStatus` (`SOURCE_UNAVAILABLE` | `AMBIGUOUS_UNRESOLVED` | `VERIFIED_ZERO`).

---

## Security Posture

GTIAgent enforces **5 code-level security mitigations** across its trust boundaries:
1. **Dual-layer MCP tool allowlist & Bearer-token gate** (`ToolFilter.allowList` on `gti-adk-mcp-client` + Ktor constant-time Bearer auth and server-side admin check on `gti-patent-mcp-server`).
2. **Deterministic citation allowlist & fallback guardrail** (`CitationVerificationNode` checks every prose field in `DossierSynthesisOutput` across up to 2 retries before falling back to `DeterministicFallbackRendererNode`).
3. **Intake scope & prompt-injection gate** (`20,000`-character cap + `ScopeSpec.inScope == false` short-circuiting to `RefusalNode` with hashed-input `SECURITY_REFUSAL` auditing).
4. **Read-only local DuckDB boundary** (`duckdb.read_only=true` on `data/sbir_intel.duckdb` + parameterized JDBC SQL only).
5. **Secret & PII redaction filter** (`SecretRedactor` scrubbing API keys, Bearer headers, emails, and SSNs from all tool errors and `stdout` JSON audit logs).

See the full security documentation:
- Threat model & trust boundaries: [docs/threat-model.md](docs/threat-model.md)
- Detailed code mitigations: [docs/security-mitigations.md](docs/security-mitigations.md)
- Live MCP verification evidence & simulation disclosure: [docs/mcp-verification-evidence.md](docs/mcp-verification-evidence.md)

---

## Quick Guide to Government Terms

If you are new to federal contracting, here are the key terms used in every **Dossier** (see [GLOSSARY.md](GLOSSARY.md) for the full vocabulary):

- **Federal R&D Grants (`SBIR` / `STTR`):** Small Business Innovation Research / Small Business Technology Transfer awards in three stages—**Phase I** (feasibility study), **Phase II** (working prototype that unlocks streamlined sole-source follow-on contracting), and **Phase III** (full production, verified via **USASpending.gov**).
- **Grant Mill (SBIR Mill):** A company that repeatedly wins Phase I and Phase II grants without securing granted patents or achieving a **Production Transition**.
- **Patent Office (`USPTO`):** The U.S. Patent and Trademark Office Open Data Portal, used to distinguish active granted patents from expired patents or pending applications.
- **Contract Spending (`USASpending.gov`):** Public federal spending records used to verify DoD production contracts, active long-term contract vehicles (**IDVs**), and major non-SBIR incumbents.
- **Company IDs (`DUNS` / `UEI`):** Identification numbers used to match companies across datasets (`DUNS` is the legacy 9-digit number in SBIR files; `UEI` is the modern 12-character identifier in USASpending).

---

## Running Locally, Evals & Deployment

### Prerequisites
1. **Java 17 or newer** (the included `./gradlew` wrapper manages Gradle and dependencies).
2. **Configuration in `.env`** (copy [.env.example](.env.example)):
   ```bash
   cp .env.example .env
   # Set GEMINI_API_KEY and GTI_MCP_ACCESS_TOKEN (USPTO_API_KEY is optional; see below)
   ```
3. **Public federal R&D awards export** saved to `data/raw/award_data.csv`:
   ```bash
   mkdir -p data/raw
   curl -L "https://data.www.sbir.gov/awarddatapublic/award_data.csv" -o data/raw/award_data.csv
   ```

### Step 1: Build the Local SBIR Search Database
```bash
# Loads all ~207,000 historical awards and embeds recent DoD awards (2020+)
./gradlew :ingest:run --args="--csv data/raw/award_data.csv"
```
Optional flags: `--skip-embeddings`, `--agency all`, `--min-year 2022`, `--embed-all`, `--max-rpm 60`.

### Step 2: Start the Patent MCP Server & Launch the Agent
In terminal 1, start `gti-patent-mcp-server` (listens on `http://127.0.0.1:8081/mcp` and `/healthz`):
```bash
./gradlew :mcp-server:run
```

In terminal 2, launch the GTIAgent web UI at `http://localhost:8080`:
```bash
./gradlew :agent:run
```
Optional launch flags (`--args="..."`): `--api` (headless API server), `--port 9090`, `--skip-hitl`, `--no-cache`, `--inline-json`, `--direct-uspto` (local debug mode bypassing the MCP server).

#### Running Without a USPTO API Key
You do **not** need a `USPTO_API_KEY` to try the agent or run the test and evaluation suites:
1. In `.env`, set `GEMINI_API_KEY` and any non-empty placeholder for `GTI_MCP_ACCESS_TOKEN` (for example, `local-dev-token`). Leave `USPTO_API_KEY` blank or unchanged.
2. Skip `./gradlew :mcp-server:run` and start only the agent:
   ```bash
   ./gradlew :agent:run
   ```
3. When you run a query, patent lookups gracefully degrade to `SOURCE_UNAVAILABLE` (`MCP_DISCONNECTED`) and are noted in the Dossier's data-completeness summary, while local federal R&D grant search, live USASpending.gov contract lookups (keyless), scoring, human review, and cited Dossier generation all run normally.
4. None of the automated checks (`./gradlew check`, `./gradlew mcpVerify`, or `./gradlew liveEval`) require a `USPTO_API_KEY`.

### Running Tests & Evaluations

| Command | Scope | Requires Live Keys? |
| :--- | :--- | :--- |
| `./gradlew check` | All unit tests across `:core`, `:ingest`, `:mcp-server`, `:agent`, all **8 Tier 1 golden eval trajectories** ([eval/golden_eval_set.json](eval/golden_eval_set.json), including **2 failure/recovery cases**: patent/MCP disconnect degradation and citation-guardrail retry/fallback, 5s per-case timeout), and local MCP security verification. | No |
| `./gradlew mcpVerify` | Live local `McpSecurityVerificationTest` against a real in-process `gti-patent-mcp-server` (tool discovery, allowlist, server disconnect, blocked admin action, disabled access token). | No |
| `./gradlew liveEval` | **3 Tier 2 live trajectories** against real Gemini + local DuckDB + in-process `gti-patent-mcp-server` (60s ceiling; skips cleanly if keys/DB absent unless `-PliveEvalStrict=true`). | Yes (`GEMINI_API_KEY` + `data/sbir_intel.duckdb`) |

> **Note on the ADK Web UI Eval tab:** The **Eval** tab in the local ADK web UI (`http://localhost:8080`) will appear empty. In Google ADK (Kotlin v2.0), the dev server's eval backend endpoints (`/eval_sets`, `/eval_results`, `/run_eval`) are currently unimplemented (`501 Not Implemented`), so this project's evaluations are run via Gradle (`./gradlew check` and `./gradlew liveEval`) instead.

> **Simulation note:** The offline golden evals and unit tests in `./gradlew check` use in-memory test doubles and **do not test a real MCP connection or Bearer-token sign-in**. Real MCP transport, auth, and disconnect handling are verified separately by `./gradlew mcpVerify`—see [docs/mcp-verification-evidence.md](docs/mcp-verification-evidence.md#3-earlier-simulation-disclosure) for full details.

### Cloud Run Deployment
GTIAgent is packaged for **Google Cloud Run** as a two-container sidecar service (`Dockerfile` + `deploy/cloud-run-service.yaml`) using glibc-based `eclipse-temurin:21-jre`, with `USPTO_API_KEY` isolated strictly to the `gti-patent-mcp-server` sidecar. See [docs/deployment-cloud-run.md](docs/deployment-cloud-run.md) for the full architecture, Secret Manager setup, and `gcloud` deployment commands.

### Local-First CI (`cloudbuild.yaml`)
[cloudbuild.yaml](cloudbuild.yaml) defines the ordered Google Cloud Build pipeline using `eclipse-temurin:21-jdk`. Run the same default checks locally at $0 with no API keys:

```bash
./gradlew test               # Unit tests, golden evals, and 200-line file-length convention test
./gradlew integrationTest    # Full-stack offline mocked-LLM integration tests
./gradlew smokeEval          # Fast 5-case offline smoke eval (strict 100% pass gate)
./gradlew fullEval           # Optional 24-case offline scorecard (writes build/reports/eval/full/)
docker build -t gti-agent:local .
```

All mutating or cost-bearing Cloud Build steps default to disabled (`false`):

| Substitution | Default | Purpose |
| --- | --- | --- |
| `_RUN_FULL_EVAL` | `false` | Runs `./gradlew fullEval` and writes JSON/Markdown scorecards |
| `_FULL_EVAL_MIN_SCORE` | `""` | Optional minimum weighted score (`0.0`–`1.0`) to fail `fullEval` |
| `_RUN_LIVE_EVAL` | `false` | Runs `./gradlew liveEval` using Secret Manager keys (`_GEMINI_API_KEY_SECRET`, `_USPTO_API_KEY_SECRET`) |
| `_PUSH_IMAGE` | `false` | Pushes the built image to Artifact Registry (`_REGION`, `_ARTIFACT_REPO`, `_IMAGE_NAME`, `_IMAGE_TAG`) |
| `_DEPLOY_CLOUD_RUN` | `false` | Renders and applies `deploy/cloud-run-service.yaml` to Cloud Run (requires `_PUSH_IMAGE=true`) |

---

## Codebase Layout

```text
GTIAgent/
├── core/                         # Shared models, scoring, DuckDB search, API cache, redaction & audit logging
├── ingest/                       # Offline CLI turning award_data.csv into read-only data/sbir_intel.duckdb
├── mcp-server/                   # Standalone Ktor Streamable HTTP MCP server (gti-patent-mcp-server)
├── agent/                        # ADK Graph workflow, KSP @Tool functions, MCP client, HITL & eval suites
├── eval/golden_eval_set.json     # 8-trajectory Tier 1 golden evaluation suite (evalSetVersion 2.0)
├── deploy/cloud-run-service.yaml # Cloud Run multi-container sidecar manifest
├── Dockerfile                    # Multi-stage glibc-based OCI image packaging gti-agent + gti-patent-mcp-server
├── docs/                         # ADRs, threat model, security mitigations, MCP evidence & Cloud Run guide
└── GLOSSARY.md                   # Canonical plain-language project vocabulary
```
