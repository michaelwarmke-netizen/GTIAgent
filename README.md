# GovTech Market-Gap & Build/Buy/Partner Intelligence Agent

This tool helps organizations quickly decide whether to build a new government technology product themselves, partner with an existing vendor, or buy an established solution. It automatically cross-checks public federal R&D grants, patent records, and actual government contract spending to separate companies that ship real products from "grant mills" that repeatedly win research funding without ever delivering usable technology. What looks like a crowded market on the surface is often an unsolved, well-funded opportunity, helping teams avoid wasted engineering budgets and bad partnerships. Instead of spending weeks manually digging through disconnected government databases, decision-makers get a clear, evidence-backed recommendation in minutes with every claim tied to a verifiable public record.

---

## How Decisions Are Made

For any technology area or government solicitation you enter, the tool evaluates the top companies in that space and recommends one of three paths:

| Recommendation | When It Applies | What It Means for Your Team |
|---|---|---|
| **BUY / INTEGRATE** | An established vendor already has major government production spending ($5M+ or an active long-term contract vehicle) **and** proven technology (an active granted patent or a formal commercialization contract). | A mature, fielded product already exists—buying or integrating is usually faster and less risky than rebuilding. |
| **PARTNER / TEAM** | A smaller company holds an active granted patent, has a recent or active federal prototype award that allows fast-track follow-on contracts, and shows low "grant mill" risk. | A promising specialist with real intellectual property and a streamlined contracting path—ideal for teaming. |
| **BUILD** | The space is dominated by companies that repeatedly win early-stage research grants without patenting technology or reaching production—or there are no proven vendors yet. | The market is funded but unsolved—a strong candidate to build internally or bid directly. |

---

## How the Workflow Runs

All data lookups, company matching, scoring math, and fact-checking are handled by **deterministic code** (the same inputs always produce the same numbers). AI is only used in three narrow places: understanding your initial question, interpreting optional plain-English adjustments to scoring priorities, and turning the verified facts into a readable report.

```mermaid
flowchart TD
    Start(["Your Question: Technology Area or Solicitation"]) --> Intake["1. Understand Scope (AI)"]
    Intake -- "Off-topic or unsafe prompt" --> Refusal["Decline Request (No database or web calls)"]
    Refusal --> EndNode(["Done"])

    Intake -- "Valid defense/govtech topic" --> Sbir["2. Search Federal R&D Grants (Local Database, top 20 companies)"]
    Sbir --> Uspto["3a. Check Patent Records (U.S. Patent Office)"]
    Sbir --> Spend["3b. Check Government Spending & Major Vendors (USASpending)"]

    Uspto --> Join["Combine All Evidence"]
    Spend --> Join

    Join --> Score["4. Match Companies, Score Grant-Mill Risk & Rank Vendors"]

    Score -- "Review skipped or no vendors found" --> Synth
    Score -- "Default: human check-in" --> Hitl["5. Human Review Pause (Preview top 10 & adjust priorities)"]

    Hitl -- "Adjust scoring weights" --> Rescore["Re-rank Instantly in Memory (No new API calls)"]
    Rescore --> Hitl
    Hitl -- "Approve" --> Synth["6. Draft Final Report (AI)"]

    Synth --> Verify["7. Fact-Check Every Citation & Dollar Figure"]
    Verify -- "Unverified claim found (up to 2 retries)" --> Synth
    Verify -- "Still unverified" --> Fallback["Use 100% Verified Template Report"]
    Verify -- "All claims verified" --> Assemble["8. Save Structured Report & Show Summary"]
    Fallback --> Assemble
    Assemble --> EndNode
```

### Built-In Safety Checks
- **No Made-Up Numbers or Citations:** Before a report is shown to you, every patent number, contract ID, and dollar amount in the AI-written draft is checked against the real records retrieved during the run. If the AI invents or alters a figure and fails to fix it after two retries, the system automatically falls back to a strictly verified template.
- **Fair Handling of Government API Outages:** If a public patent or spending website is temporarily down or rate-limited, affected companies are clearly labeled as unavailable (never falsely shown as `$0` or `0 patents`), their risk score is never penalized for missing data, and a notice banner is added to the top of the report.

---

## Quick Guide to Government Terms

If you are new to federal contracting, here are the only terms you need to understand the reports (see [GLOSSARY.md](GLOSSARY.md) for the complete project vocabulary):

- **Federal R&D Grants (`SBIR` / `STTR`):** Government programs that fund U.S. small businesses to develop new technology in three stages:
  - **Phase I:** Small feasibility study (~$50K–$250K).
  - **Phase II:** Working prototype (~$750K–$2M). Winning a Phase II award lets a government agency later buy the finished product from that company directly, without running a slow competitive bidding process from scratch.
  - **Phase III:** Full-scale production and commercialization funded by regular agency budgets. Because the public SBIR grant file only tracks Phases I and II, this tool checks **USASpending.gov** to see whether a company actually reached production.
- **Grant Mill (SBIR Mill):** A company that repeatedly wins Phase I and Phase II research grants—often recycling very similar proposal descriptions—without ever securing granted patents or real production contracts.
- **Patent Office (`USPTO`):** The U.S. Patent and Trademark Office. We check its public API to distinguish active granted patents from expired patents or unapproved pending applications.
- **Contract Spending (`USASpending.gov`):** The public federal spending database (no API key required). We use it to verify real Department of Defense production contracts and long-term pre-approved contract vehicles (often called **IDVs**), as well as to find major incumbents that never used small-business research grants.
- **Company IDs (`DUNS` / `UEI`):** Identification numbers used to match the same company across different government databases (`DUNS` is the older 9-digit number in grant files; `UEI` is the modern 12-character replacement used in spending records).

---

## Getting Started

### What You Need
1. **Java 17 or newer** (the included `./gradlew` script handles building and dependencies automatically).
2. **Two free API keys** saved in a `.env` file (start by copying [.env.example](.env.example)):
   ```bash
   cp .env.example .env
   # Add GEMINI_API_KEY and USPTO_API_KEY to .env
   ```
   - `GEMINI_API_KEY`: From Google AI Studio (powers text understanding, search embeddings, and report drafting).
   - `USPTO_API_KEY`: From `data.uspto.gov` (used to look up patent records; new keys take ~3–5 minutes to activate).
3. **The public federal R&D awards file** saved to `data/raw/award_data.csv`:
   ```bash
   mkdir -p data/raw
   curl -L "https://data.www.sbir.gov/awarddatapublic/award_data.csv" -o data/raw/award_data.csv
   ```

### Step 1: Build the Local Search Database
Before launching the app, load the downloaded CSV into a fast local database (`data/sbir_intel.duckdb`). The app will stop immediately on startup if this file hasn't been created yet.

```bash
# Loads all ~207,000 historical awards and creates search embeddings for recent DoD awards (2020+)
./gradlew :ingest:run --args="--csv data/raw/award_data.csv"
```

Helpful options if you want to customize the load:
- `--skip-embeddings` — loads the database in ~16 seconds for keyword search and testing without calling Gemini
- `--agency all` / `--min-year 2022` / `--embed-all` — change which awards receive semantic search embeddings
- `--max-rpm 60` — limit embedding requests per minute

### Step 2: Launch the Web App
```bash
# Starts the interactive web UI at http://localhost:8080
./gradlew :agent:run
```

Open **`http://localhost:8080`**, select `govtech-market-gap`, and enter a technology area you want to evaluate. The agent will pause to show you the top 10 companies and current scoring priorities—reply `approve` to generate the full report, or adjust the priorities first (for example: `phase2_readiness=0.50, ip_strength=0.30`). You can inspect the structured JSON output under `dossier_json` in the **State** tab.

Optional launch flags (`--args="..."`):
- `--api` — run as a headless HTTP API server instead of the web UI
- `--port 9090` — run on a different port (default is `8080`)
- `--skip-hitl` — skip the interactive priority-review pause and go straight to the report
- `--no-cache` — ignore cached patent and spending responses and fetch fresh data
- `--inline-json` — include the structured JSON report directly in the chat output

---

## Running Tests

All automated tests run locally with temporary databases and simulated web responses—no live API keys or internet access required:

```bash
# Run the full test suite across all modules
./gradlew check

# Run the golden evaluation scenarios (eval/golden_eval_set.json)
./gradlew :agent:test --tests "com.govtech.intel.agent.GoldenEvalSetTest"
```

---

## Inside the Codebase (For Developers)

This is a three-module Kotlin/JVM Gradle project (JDK 17+, Kotlin 2.3+, Gradle 9.8) built on **Google ADK (Kotlin 2.0)**:

```text
GTIAgent/
├── core/                         # Shared data models, scoring rules, local database & API clients
│   └── src/main/kotlin/com/govtech/intel/
│       ├── config/               # .env loader and startup checks
│       ├── model/                # Serializable data contracts (scope, vendor evidence, final report)
│       ├── resolution/           # Company name normalization and cross-database matching
│       ├── scoring/              # Grant-mill risk, Phase II timing, and Build/Partner/Buy rules
│       ├── embedding/            # Gemini embedding client for semantic search
│       ├── storage/              # Read-only DuckDB search over federal R&D awards
│       ├── cache/                # Local DuckDB cache for public API responses
│       ├── clients/              # Patent Office (USPTO) and USASpending API clients
│       └── dossier/              # Citation verifier, fallback template renderer, report assembler
├── ingest/                       # Offline CLI that turns the bulk R&D CSV into a DuckDB database
│   └── src/main/kotlin/com/govtech/intel/ingest/
│       ├── SbirIngestionPipeline.kt
│       └── IngestMain.kt
├── agent/                        # Multi-step ADK workflow, human-in-the-loop pause & web server
│   └── src/main/kotlin/com/govtech/intel/agent/
│       ├── GovTechWorkflow.kt    # Workflow graph definition and session state
│       ├── HitlReplyParser.kt    # Parses user approval or priority weight updates
│       ├── GeminiLlmPorts.kt     # Gemini adapters for scoping and report drafting
│       └── AgentMain.kt          # Dev UI server and headless API server entry points
├── eval/
│   └── golden_eval_set.json      # Representative benchmark scenarios
├── data/
│   ├── raw/award_data.csv        # Downloaded federal R&D export (gitignored)
│   ├── sbir_intel.duckdb         # Pre-built read-only search database (gitignored)
│   └── api_cache.duckdb          # Cached patent and spending API responses (gitignored)
├── GLOSSARY.md                   # Canonical project terminology
└── .env.example                  # Template for required API keys
```

### Local Storage Design
- **`data/sbir_intel.duckdb`** (opened read-only at runtime): Holds all ~207,000 federal R&D awards, their search embeddings (keyed by content hash so re-importing never pays twice for unchanged records), and pre-computed company profiles.
- **`data/api_cache.duckdb`** (read-write at runtime): Stores successful (`HTTP 200`) responses from the Patent Office (cached 14 days) and USASpending (cached 7 days) to keep repeated lookups fast and respectful of public rate limits; errors and timeouts are never cached.
