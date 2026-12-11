# Design vendor entity resolution and deterministic scoring model

Type: grilling
Status: resolved
Blocked by: 03, 04

## Question

Grounded in the real schemas and sample data from [Research SBIR.gov bulk export, USPTO ODP, and USASpending v2 APIs](./03-research-federal-data-apis-and-schemas.md) and [Provision USPTO ODP & Gemini API keys and download SBIR bulk sample](./04-provision-credentials-and-sample-sbir-data.md):

1. **Vendor entity resolution**: How should we deterministically normalize and join vendor identities across SBIR.gov, USPTO assignees, and USASpending recipients (handling missing UEIs, legal suffix stripping, punctuation, DBAs, subsidiaries, and ambiguous matches)? What confidence threshold or fallback behavior applies when a join is uncertain?
2. **Deterministic Mill Risk Score**: What is the exact mathematical formula, normalization, and threshold bands for **Mill Risk Score** (Phase I/II-to-Phase III ratio, intra-vendor abstract cosine similarity, minimum award count floor)?
3. **Phase II expiration & sole-source eligibility**: How is an "active/expiring Phase II" window defined deterministically from SBIR award dates?
4. **Classification & Landscape Verdict logic**: What exact deterministic rules map vendor metrics to each **Vendor Classification** (`BUILD`, `PARTNER / TEAM`, `BUY / INTEGRATE`) and aggregate them into the primary **Landscape Verdict** — and which weights are user-adjustable during the HITL pause?

## Answer

### 1. Deterministic Vendor Entity Resolution
- **Company Name Normalization**:
  - Lowercase, trim, collapse whitespace, strip punctuation, and strip trailing legal suffixes (`inc`, `llc`, `corp`, `corporation`, `ltd`, `limited`, `co`, `company`, `lp`, `llp`, `pllc`, `pc`, `gmbh`), while preserving domain words (e.g., `systems`, `technologies`, `labs`, `defense`).
  - **DBA Splitting**: When an SBIR `Company` contains `DBA` / `D/B/A`, split and index both the legal name and the DBA alias.
  - **No corporate-tree merging in v1**: Subsidiaries and parent entities remain distinct vendors.
- **DUNS Validation** (since `award_data.csv` has no `UEI` column):
  - Strip surrounding single quotes, spaces, and hyphens; require exactly 9 ASCII digits.
  - Reject repeated-digit/sentinel values (`000000000`–`999999999`, `123456789`) **and** any DUNS associated with `> 3` distinct normalized company names in `award_data.csv`.
- **Cross-Source Join Order**:
  - **USASpending v2**: Query by validated 9-digit DUNS first (`recipient_search_text`), capturing canonical `UEI` from the response; fall back to normalized company name (and DBA alias) when DUNS is missing/invalid.
  - **USPTO ODP**: Query by normalized company name (and DBA alias) across both `applicationMetaData.applicantBag.applicantNameText` and `assignmentBag.assigneeBag.assigneeNameText`.
- **Match Confidence & Incomplete Data Handling**:
  - Every cross-source join carries a deterministic **Match Confidence**: `HIGH` (validated DUNS or exact normalized name), `MEDIUM` (token/prefix/DBA match), or `UNRESOLVED` (ambiguous multi-recipient hit).
  - Each vendor carries a `data_completeness` flag (`COMPLETE`, `PARTIAL`, `UNRESOLVED`).
  - **Non-penalization rule**: An `UNRESOLVED` join or external API timeout never substitutes `0 patents` or `$0 spend` into **Mill Risk Score**; the affected penalty component contributes `0` and is surfaced transparently in the **Dossier**.

### 2. Architectural Placement & Production Transition Definition
- **Node 3 Scoring (shift from `plan.md`)**: Because SBIR.gov has zero Phase III rows, `SbirMillDetectorAgent` computes only SBIR-native signals (Phase I/II counts, total SBIR dollars, intra-vendor abstract cosine similarity, **Phase II Window**). The full **Mill Risk Score** and vendor classifications are computed deterministically in **Node 3 (Entity Resolution & Scoring)** after joining SBIR, USPTO, and USASpending results.
- **Production Transition**: Recognized when a vendor has **either** (a) any explicit FPDS `SR3`/`ST3` Phase III award on USASpending, **or** (b) post-first-Phase-II non-SBIR DoD contract/IDV obligations `>= $1,000,000`. Both the explicit `SR3`/`ST3` total and total non-SBIR DoD obligations are reported separately in the **Dossier**.

### 3. Deterministic Mill Risk Score (`0–100`)
- **Minimum History Floor**: Vendors with `< 3` total SBIR Phase I/II awards **and** `< 2` Phase II awards are capped at `Mill Risk Score <= 34` (tagged `INSUFFICIENT_HISTORY`).
- **Formula** (integer sum of 3 deterministic components, clamped to `[0, 100]`):
  1. **Non-Transition Volume (`0–50` pts)**:
     - `volume_factor = clamp((total_sbir_awards - 2) / 8.0, 0.0, 1.0)`
     - `transition_relief = 1.0` if `sr3_st3_obligations >= total_sbir_dollars`, else `clamp(post_phase2_non_sbir_dod_obligations / max(1.0, total_sbir_dollars), 0.0, 1.0)` (or `0` penalty if USASpending is `UNRESOLVED`/unavailable)
     - `pts = 50 * volume_factor * (1.0 - transition_relief)`
  2. **Intra-Vendor Abstract Recycling (`0–30` pts)**:
     - Mean pairwise cosine similarity (`mean_sim`) across the vendor's `gemini-embedding-001` (768-dim) SBIR abstracts (`0` pts if `< 2` abstracts).
     - `pts = 30 * clamp((mean_sim - 0.75) / 0.20, 0.0, 1.0)`
  3. **IP Absence (`0–20` pts)**:
     - `0` granted USPTO patents (`150` or `250`) -> `20` pts; `1–2` granted -> `8` pts; `>= 3` granted -> `0` pts (`0` pts if USPTO is `UNRESOLVED`/unavailable).
- **Threshold Bands**: `LOW` (`0–34`), `MODERATE` (`35–64`), `HIGH` (`65–100`).

### 4. Phase II Window & USPTO IP Weighting
- **Phase II Window** (based on latest Phase II `Contract End Date`, falling back to `Proposal Award Date + 24 months`, then `Award Year + 2`):
  - `ACTIVE`: `end_date >= today` (with `EXPIRING_SOON = true` when `end_date <= today + 180 days`)
  - `RECENT`: `today - 24 months <= end_date < today`
  - `HISTORICAL`: `end_date < today - 24 months` or no Phase II
  - Both `ACTIVE` and `RECENT` satisfy sole-source Phase III teaming eligibility.
- **USPTO Patent Weighting**:
  - Active granted patents (`applicationStatusCode == 150` with `patentNumber`/`grantDate`): `1.0` credit each.
  - Expired granted patents (`applicationStatusCode == 250` with `patentNumber`/`grantDate`): `0.25` credit each.
  - Pending applications (no `patentNumber`): `0.20` credit each, capped at `1.0` total pending credit.
  - `PARTNER / TEAM` requires `>= 1` **active** granted patent (`150`).

### 5. Two-Layer Scoring, Vendor Classification, Landscape Verdict & HITL Weights
- **Layer 1 — Continuous Sub-Scores (`0–100`) & HITL Weighted Composite Rank**:
  - `ip_strength`: `min(100, round(weighted_patent_credit * 20))`
  - `phase2_readiness`: `ACTIVE + EXPIRING_SOON` = `100`, `ACTIVE` = `85`, `RECENT` = `65`, `HISTORICAL` = `15`, none = `0`
  - `production_maturity`: `min(100, min(70, round(70 * post_phase2_non_sbir_dod_obligations / 10_000_000)) + (20 if active_dod_idv else 0) + (10 if explicit_sr3_st3 else 0))`
  - `mill_risk_avoidance`: `100 - mill_risk_score`
  - **HITL Adjustable Weights** (non-negative, normalized to sum to `1.0`):
    - `mill_risk_avoidance` (default `0.30`)
    - `ip_strength` (default `0.25`)
    - `phase2_readiness` (default `0.25`)
    - `production_maturity` (default `0.20`)
  - Adjusting weights in HITL deterministically recomputes **Composite Rank Score** and re-sorts the vendor table without mutating **Mill Risk Score** or underlying federal counts/dollars.
- **Layer 2 — Deterministic Vendor Classification & Classification Rationale** (evaluated in priority order):
  1. **`BUY / INTEGRATE`** (`MATURE_IDV_INCUMBENT`): (`post_phase2_non_sbir_dod_obligations >= $5M` **OR** active DoD IDV with task-order activity) **AND** (`>= 1` active granted patent **OR** explicit `SR3`/`ST3` Phase III).
  2. **`PARTNER / TEAM`** (`SOLE_SOURCE_IP_PARTNER`): Not `BUY / INTEGRATE`, `Phase II Window` in `{ACTIVE, RECENT}`, `>= 1` active granted patent (`150`), and `Mill Risk Score < 65`.
  3. **`BUILD`**: Otherwise — paired with `Classification Rationale` = `SBIR_MILL` (when `Mill Risk Score >= 65`), `INCOMPLETE_DATA` (when `data_completeness != COMPLETE` and Mill Risk `< 65`), or `EARLY_STAGE_UNPROVEN` (default).
- **Landscape Verdict** (aggregated over top `K = 10` domain-matched vendors):
  1. **`BUY / INTEGRATE`** if `>= 1` top-K vendor is `BUY / INTEGRATE`
  2. **`PARTNER / TEAM`** else if `>= 1` top-K vendor is `PARTNER / TEAM`
  3. **`BUILD`** otherwise.
