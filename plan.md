# Project Specification: GovTech Market-Gap & Build/Buy/Partner Intelligence Agent

## 1. Project Overview

**Objective:** Build a production-ready, auditable multi-agent system using **Google’s Agent Development Kit (ADK)** for internal GovTech Business Development (BD), Capture, and Forward Deployed Engineering (FDE) teams supporting Air Force, CDAO, and broader DoD customers.

**Core Value Proposition:**
Traditional market scans treat heavily funded DoD/AFWERX SBIR topics as "crowded." This agent flips **"SBIR Mill" detection into a market-gap signal**:

* If the government repeatedly funds SBIR Phase I/II awards in a technical domain, yet awardees have **no granted patents**, **recycled abstracts**, and **zero Phase III production contracts**, the space is not crowded—it is an **unsolved, funded market gap**.
* Conversely, if a small business holds **real IP** and an **active/expiring Phase II** (granting sole-source Phase III eligibility) but lacks prime scale, they are a high-value **teaming/partnering target**.

---

## 2. Strategic Decision Matrix

Given a user-supplied capability area (e.g., *"autonomous edge sensor fusion for Air Force ISR"* or *"automated RMF compliance for CDAO"*), the agent classifies the landscape into one of three recommendations:

| Market Signal | Quantitative & Qualitative Indicators | Recommendation |
| --- | --- | --- |
| **High Demand, Weak Execution** | Repeated DoD/AFWERX SBIR topics, high Phase I/II award counts, **$0 or minimal Phase III spend**, high intra-vendor abstract similarity, and weak/no USPTO patents ("SBIR Mills"). | **BUILD (Market Gap):** Active government funding without production delivery. Build an internal prototype or bid directly. |
| **Strong Tech, Small Footprint** | Small business holds **granted USPTO patents** and an active/expiring **SBIR Phase II**, with minimal broader federal contract volume. | **PARTNER / TEAM:** Leverage their sole-source Phase III eligibility and IP alongside internal FDE delivery and prime vehicles. |
| **Mature & Entrenched** | Significant Phase III obligations, active **IDV (Indefinite Delivery Vehicle)** production awards on USASpending, and strong patent moats. | **BUY / INTEGRATE:** Avoid reinventing the wheel; integrate the existing solution into the customer's stack. |

---

## 3. Real-World Data Stack & Ingestion Strategy

All data sources are unclassified, public federal datasets. The architecture separates deterministic data ingestion/caching from live LLM reasoning.

### A. SBIR/STTR Historical Awards (Local DuckDB + Vector Store)

* **Source:** Official SBIR.gov bulk award export (with abstracts).
* **Why Local:** Public SBIR.gov JSON APIs periodically experience maintenance/downtime. Ingesting the bulk dataset into **DuckDB** (for SQL filtering/aggregation) paired with a local vector index (for semantic search over abstracts) ensures fast, deterministic execution and zero API flakiness.
* **Key Normalization:** Bulk exports often lack UEIs; normalize company names deterministically (strip punctuation, legal suffixes like `LLC`/`INC`, lowercase) to enable cross-dataset joins.

### B. Intellectual Property & Prior Art (USPTO Open Data Portal)

* **Source:** USPTO Open Data Portal (`data.uspto.gov`) — specifically the **Patent File Wrapper API** and **Bulk Data Directory**.
* **Auth Requirement:** Requires a valid `USPTO.gov` account with all required profile fields completed to maintain an active ODP API key.
* **Usage:** Resolve top SBIR awardees against patent assignee records to verify granted patents, application volume, and technical depth.

### C. Production Spend & Contract Vehicles (USASpending.gov v2 API)

* **Source:** `[https://api.usaspending.gov/api/v2/](https://api.usaspending.gov/api/v2/)` (no API key required).
* **Key Endpoints:**
* `/search/spending_by_award/` — Check real production obligations and Phase III transition volume.
* `/idvs/activity/` — Identify active Indefinite Delivery Vehicles used by target Air Force/DoD offices.



---

## 4. Google ADK Architecture

Use ADK’s **graph-based workflow** architecture (the current recommended pattern in ADK Python over legacy template workflows) with shared session state (`output_key`) to pass structured artifacts between nodes.

### Workflow Topology

1. **Node 1 — Capability Scoping Agent (`IntakeAgent`)**
* **Input:** Natural-language capability query or uploaded AFWERX/CDAO solicitation text.
* **Action:** Expands the prompt into structured search parameters: technical keywords, semantic query strings, target DoD branches, and relevant NAICS/PSC codes.
* **State Output:** `state["scope_spec"]`


2. **Node 2 — Parallel Intelligence Fan-Out (3 Concurrent Sub-Agents)**
* **`SbirMillDetectorAgent`**
* *Tools:* `query_sbir_duckdb`, `semantic_search_abstracts`, `compute_mill_risk_score`.
* *Logic:* Retrieves matching awards and deterministically computes a **Mill Risk Score** per vendor (Phase I/II-to-Phase III ratio + cosine similarity across a vendor's own historical abstracts).
* *State Output:* `state["sbir_intel"]`


* **`IpVerificationAgent`**
* *Tools:* `search_uspto_patents_by_assignee`.
* *Logic:* Checks top candidate vendors from the domain for granted patents and filing recency.
* *State Output:* `state["ip_intel"]`


* **`SpendAndVehicleAgent`**
* *Tools:* `query_usaspending_awards`, `query_usaspending_idvs`.
* *Logic:* Verifies real federal revenue, prime/sub relationships, and active IDV contract vehicles for the target DoD office.
* *State Output:* `state["spend_intel"]`




3. **Node 3 — Entity Resolution & Citation Guardrail (Deterministic Python + ADK Callbacks)**
* Reconciles normalized vendor names across `sbir_intel`, `ip_intel`, and `spend_intel` into a unified vendor table.
* Enforces **ADK `after_model_callback` / guardrails** so the synthesizer cannot output a contract ID, patent number, or dollar figure that does not exist in the tool outputs.


4. **Node 4 — Trade-Study Synthesizer & Human-in-the-Loop (HITL) Gate (`SynthesizerAgent`)**
* Generates a structured **Market-Gap & Build/Buy/Partner Dossier** (Markdown + JSON).
* Pauses for a **Human-in-the-Loop** review step allowing an FDE or BD lead to adjust scoring weights (e.g., prioritizing Phase III eligibility over patent count) and re-rank the output.



---

## 5. Proposed Repository Structure

```text
govtech-market-gap-agent/
├── pyproject.toml
├── .env.example                  # GEMINI_API_KEY, USPTO_API_KEY
├── data/
│   ├── raw/                      # Downloaded SBIR.gov bulk CSV/JSON
│   └── processed/                # sbir.duckdb + local vector embeddings
├── scripts/
│   └── ingest_sbir.py            # Deterministic ETL: clean names, load DuckDB, embed abstracts
├── agent/
│   ├── __init__.py
│   ├── agent.py                  # Root ADK Graph Workflow definition
│   ├── sub_agents/
│   │   ├── intake.py
│   │   ├── sbir_detector.py
│   │   ├── ip_verifier.py
│   │   ├── spend_analyst.py
│   │   └── synthesizer.py
│   ├── tools/
│   │   ├── sbir_tools.py         # DuckDB + vector search + Mill Risk Score math
│   │   ├── uspto_tools.py        # USPTO ODP API client with local caching
│   │   └── usaspending_tools.py  # USASpending v2 API client
│   └── callbacks/
│       └── guardrails.py         # Citation verification & audit logging
├── eval/
│   ├── test_cases.evalset.json   # Golden test cases for `adk eval`
│   └── run_eval.py
└── Dockerfile                    # Containerized deployment (`adk deploy`)

```

---

## 6. Production-Readiness & Evaluation Plan (`adk eval`)

To satisfy FDE production standards, the build must include:

* **Deterministic Scoring:** Keep all math (Mill Risk Score, obligation sums, Phase II expiration windows) in Python tools—never rely on the LLM to calculate ratios or totals.
* **Citation Grounding:** Every vendor claim in the final dossier must cite an exact SBIR contract number, USPTO patent/application number, or USASpending Award ID.
* **Evaluation Harness (`adk eval`):** Create 10–15 golden test cases covering:
* Known SBIR-heavy DoD domains (verifying Mill Risk flagging and exact contract citations).
* Out-of-scope / prompt-injection refusal tests.
* Graceful degradation when an external API (e.g., USPTO or USASpending) times out or returns zero matches.


* **Observability:** Log all tool invocations, latency, and state transitions via ADK callbacks.

---

## 7. Implementation Milestones (Handoff Checklist)

1. **Phase 1 — Data Pipeline:** Write `scripts/ingest_sbir.py` to load SBIR bulk data into DuckDB, normalize vendor names, and verify deterministic Mill Risk SQL queries.
2. **Phase 2 — Tool Layer:** Implement and unit-test `sbir_tools.py`, `uspto_tools.py`, and `usaspending_tools.py` with local response caching.
3. **Phase 3 — ADK Graph Workflow:** Wire up the 5 agents, shared session state keys, and parallel execution fan-out.
4. **Phase 4 — Guardrails, HITL & Eval:** Add citation-checking callbacks, the HITL weight-adjustment pause, and the `adk eval` test suite.
5. **Phase 5 — Containerize & Deploy:** Package with Docker and deploy via `adk deploy`.
