# Research SBIR.gov bulk export, USPTO ODP, and USASpending v2 APIs

Type: research
Status: resolved

## Question

From official primary documentation, what are the exact schemas, endpoints, query parameters, rate limits, and data quirks for the three federal datasets in `plan.md`?

Specifically investigate:
1. **SBIR.gov bulk awards export**: Official bulk download URL(s), file formats (CSV/JSON), exact column names (e.g., company name, abstract, phase, agency, contract number, UEI/DUNS, award year, award amount), approximate dataset size, and critically: **are Phase III awards included in SBIR.gov bulk exports, or only Phase I/II?**
2. **USPTO Open Data Portal (`data.uspto.gov`)**: Exact Patent File Wrapper API base URL, authentication header format (`X-API-KEY` etc.), assignee search endpoint & query syntax, fields returned (distinguishing granted patents vs. pending applications, filing/grant dates, patent numbers), and rate limits/pagination.
3. **USASpending.gov v2 API (`api.usaspending.gov/api/v2/`)**: Exact request/response schemas for `/search/spending_by_award/` and `/idvs/activity/`, pagination and rate limits, how to filter by DoD / Air Force / CDAO offices, and how SBIR Phase III awards or recipient UEI/name lookups work in USASpending.

## Answer

See full cited findings in [03-federal-data-apis-and-schemas.md](../research/03-federal-data-apis-and-schemas.md).

**Key Summary:**
- **SBIR.gov Bulk Export**: Direct unauthenticated CSV at `https://data.www.sbir.gov/awarddatapublic/award_data.csv` (~220k+ rows; ~290 MB with abstracts / ~65 MB without, refreshed monthly). Key columns: `Company`, `Award Title`, `Agency`, `Branch`, `Phase`, `Program`, `Contract`, `Agency Tracking Number`, `Proposal Award Date`, `Award Year`, `Award Amount`, `UEI`, `Duns`, `Abstract`. **Critical**: SBIR.gov effectively contains **only Phase I & Phase II** awards—Phase III awards are non-SBIR-funded and not reliably reported to SBIR.gov, so Phase III / commercialization must be detected via USASpending.gov by UEI.
- **USPTO ODP (`https://api.uspto.gov`)**: Requires `X-API-KEY` header (ID.me-verified account). Search via `GET`/`POST /api/v1/patent/applications/search` querying **both** `applicationMetaData.applicantBag.applicantNameText` and `assignmentBag.assigneeBag.assigneeNameText`. Granted patents have `applicationStatusCode == 150` (`"Patented Case"`) with `patentNumber` and `grantDate` populated. **Critical**: 5M calls/week pooled quota, 10k pagination ceiling, and **strictly 1 concurrent active request per API key** (must serialize calls to avoid `429`).
- **USASpending v2 (`https://api.usaspending.gov/api/v2/`)**: Keyless (~1,000 req / 5 min per IP). `POST /search/spending_by_award/` (max `limit: 100`, 10k pagination ceiling) **requires `award_type_codes` and forbids mixing groups** (query Contracts `["A","B","C","D"]` and IDVs `["IDV_A"...]` in separate calls). `POST /idvs/activity/` requires the parent's `generated_internal_id` as `award_id` (supports `hide_edge_cases: true`). Filter DoD via `toptier`, Air Force via `subtier`, and CDAO via DoD/`Washington Headquarters Services` + `keywords` (CDAO is not a standalone subtier). Lookup recipients via `recipient_search_text` (accepts UEI/DUNS/name) or `/autocomplete/recipient/`; detect Phase III via FPDS `research` codes (`SR3`/`ST3` on `/awards/{id}/`) plus total post-Phase-II non-SBIR contract obligations (since `SR3`/`ST3` is widely under-coded).
