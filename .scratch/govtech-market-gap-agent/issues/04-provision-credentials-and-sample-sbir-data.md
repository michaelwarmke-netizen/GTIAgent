# Provision USPTO ODP & Gemini API keys and download SBIR bulk sample

Type: task
Status: resolved

## Question

Manual prerequisite task (HITL) to unblock schema, entity-resolution, and API client design with real data and verified credentials:

1. Verify a working `GEMINI_API_KEY` (for Gemini LLM + embeddings).
2. Provision and verify a `USPTO_API_KEY` from the USPTO Open Data Portal (`data.uspto.gov`, ensuring all required `USPTO.gov` profile fields are completed).
3. Download a real SBIR.gov bulk awards export sample into `data/raw/` (gitignored) so downstream tickets can inspect real column names, company-name noise, missing UEIs, and Phase I/II/III coverage.
4. Record where credentials are configured locally (e.g., `.env`, never committed), confirm a smoke-test call to USPTO ODP succeeds, and record the downloaded SBIR file format, row count, and column headers.

## Answer

### 1. Local Credentials & Ignore Rules
- **Location**: `.env` at the repository root (contains `GEMINI_API_KEY` and `USPTO_API_KEY`).
- **Gitignore**: Added `.gitignore` covering `.env`, `.env.*`, `data/raw/`, and `data/*.duckdb*`.

### 2. API Smoke Tests
- **Gemini API (`GEMINI_API_KEY`)**:
  - `POST /v1beta/models/gemini-embedding-001:embedContent` (`outputDimensionality: 768`) -> **`HTTP 200`**, returned 768-dim vector.
  - `POST /v1beta/models/gemini-3.5-flash-lite:generateContent` -> **`HTTP 200`**, reply `'OK'`.
  - **Model availability quirk**: `gemini-2.5-flash` returned `HTTP 404` ("no longer available to new users", recommending `gemini-3.5-flash-lite` / Gemini 3.x models).
- **USPTO Open Data Portal (`USPTO_API_KEY`)**:
  - `POST https://api.uspto.gov/api/v1/patent/applications/search` (`X-API-KEY` header, querying both `applicantNameText` and `assigneeNameText` for `"ATA ENGINEERING"`) -> **`HTTP 200`**, `count=15`, `returned=2`.
  - **Operational & schema quirks**: Newly generated keys take ~3–5 minutes to propagate (returning `403 ForbiddenException` until active). Expired granted patents can have `applicationStatusCode == 250` (`"Patent Expired Due to NonPayment of Maintenance Fees Under 37 CFR 1.362"`) while still having `patentNumber` and `grantDate` populated — so granted-patent detection should check `patentNumber`/`grantDate` presence and distinguish active (`150`) vs. expired (`250`) rather than assuming `150` is the only granted status.

### 3. SBIR.gov Bulk Export Sample (`data/raw/award_data.csv`)
- **Source**: `https://data.www.sbir.gov/awarddatapublic/award_data.csv` (last-modified `2026-01-01`).
- **Format & Size**: UTF-8 CSV, **351 MB**, **207,731 rows**, **41 columns**, `Award Year` range **1983–2024**.
- **Exact Column Headers (41)**:
  `Company`, `Award Title`, `Agency`, `Branch`, `Phase`, `Program`, `Agency Tracking Number`, `Contract`, `Proposal Award Date`, `Contract End Date`, `Solicitation Number`, `Solicitation Year`, `Solicitation Close Date`, `Proposal Receipt Date`, `Date of Notification`, `Topic Code`, `Award Year`, `Award Amount`, `Duns`, `HUBZone Owned`, `Socially and Economically Disadvantaged`, `Women Owned`, `Number Employees`, `Company Website`, `Address1`, `Address2`, `City`, `State`, `Zip`, `Abstract`, `Contact Name`, `Contact Title`, `Contact Phone`, `Contact Email`, `PI Name`, `PI Title`, `PI Phone`, `PI Email`, `RI Name`, `RI POC Name`, `RI POC Phone`
- **Key Data Quirks for Downstream Tickets**:
  - **No `UEI` column**: Only `Duns` is present (populated on 125,935 / 207,731 = **60.6%** overall; 25,892 / 27,145 = **95.4%** for `Award Year >= 2020`; 13,497 / 13,816 = **97.7%** for DoD `>= 2020`).
  - **Quoted & sentinel DUNS**: Values are wrapped in literal single quotes (e.g., `'081315312'`, length 11) and include shared sentinel/garbage values (`'000000000'`, `'999999999'`, `'111111111'`, `'9'`) mapped to dozens of unrelated companies.
  - **Phase & Program coverage**: Strictly `Phase I` (144,660) and `Phase II` (63,071) — **zero Phase III rows**; `SBIR` (187,907) and `STTR` (19,824). DoD accounts for 99,253 rows (Air Force: 32,845).
  - **Abstracts**: 99.9% populated (207,578 / 207,731).
  - **Formatting**: `Award Amount` contains comma separators (e.g., `1,880,681`); `Proposal Award Date` and `Contract End Date` use `MM/DD/YYYY`; `Company` names vary in casing, punctuation, and legal suffixes (`ATA ENGINEERING, INC.`, `Gamma Reality Inc.`, `INTELLISENSE SYSTEMS INC`).
