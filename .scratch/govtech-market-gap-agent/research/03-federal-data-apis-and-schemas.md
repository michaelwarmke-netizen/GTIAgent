# Federal Data APIs and Schemas: SBIR.gov, USPTO ODP, and USASpending v2

Research findings from official primary documentation for the three federal datasets in `plan.md`.

---

## 1. SBIR.gov Bulk Awards Export & API

### Official URLs & Formats
- **Bulk Data Portal & Data Dictionary**:
  - Data resources page: `https://www.sbir.gov/data-resources`
  - Official Data Dictionary: `https://www.sbir.gov/sites/default/files/data_dictionary.html`
  - API documentation: `https://www.sbir.gov/api/documentation`
- **Direct Bulk CSV URL**:
  - `https://data.www.sbir.gov/awarddatapublic/award_data.csv` (unauthenticated direct download, refreshed monthly).
  - SBIR.gov provides two bulk CSV variants: **with award abstracts (~290 MB)** and **without award abstracts (~65 MB)**.
- **REST API (JSON / XML)**:
  - Endpoint: `https://api.www.sbir.gov/public/api/awards` (query params: `agency`, `firm`, `year`, etc.).
  - **Quirk**: The live REST API occasionally returns intermittent `403` / maintenance errors, and web UI exports (`Portfolio > Award Data`) are capped at **10,000 records per download**. For ingestion, use the monthly bulk CSV (`award_data.csv`).

### Dataset Size
- **~220,000+ historical SBIR/STTR awards** spanning the inception of the program to present (~290 MB with abstracts; ~65 MB without abstracts).

### Exact Column Names (CSV Headers vs. JSON API Tags)
From the SBIR.gov Award Data Dictionary (`data_dictionary.html`) and `award_data.csv`:

| Concept | Bulk CSV Column Header | REST API JSON Tag | Notes / Format |
|---|---|---|---|
| Company Name | `Company` | `firm` | Legal name of Small Business Concern (SBC), 1–255 chars |
| Award Title | `Award Title` | `award_title` | R&D project title, 1–255 chars |
| Agency | `Agency` | `agency` | Federal department (e.g., `DOD`, `HHS`, `NASA`, `DOE`, `NSF`) |
| Sub-Agency / Branch | `Branch` | `branch` | Mandatory for DoD (e.g., `Air Force`, `Navy`, `Army`, `DARPA`) |
| Phase | `Phase` | `phase` | `Phase I`, `Phase II` (or `1` / `2` in API; includes Direct-to-Phase-II) |
| Program | `Program` | `program` | `SBIR` or `STTR` |
| Contract / Grant # | `Contract` | `contract` | Federal vehicle / contract number |
| Agency Tracking # | `Agency Tracking Number` | `agency_tracking_number` | Unique agency-assigned tracking ID |
| Proposal Award Date | `Proposal Award Date` | `proposal_award_date` | Date award was issued |
| Award Year | `Award Year` | `award_year` | 4-digit fiscal year (YYYY) |
| Solicitation Info | `Solicitation Number`, `Solicitation Year`, `Topic Code` | `solicitation_number`, `solicitation_year`, `topic_code` | Solicitation and topic identifiers |
| Award Amount | `Award Amount` | `award_amount` | Dollar value of the funding agreement |
| UEI | `UEI` | `uei` | SAM.gov Unique Entity Identifier (replaces legacy DUNS) |
| Legacy DUNS | `Duns` | `duns` | Legacy 9-digit numeric DUNS (sparse on newer awards; UEI sparse on older awards) |
| Abstract | `Abstract` | `abstract` | Full project summary text (only in the ~290 MB abstract-included CSV) |
| Location / Contacts | `City`, `State`, `Zip`, `PI Name`, `RI Name` | `city`, `state`, `zip`, `pi_name`, `ri_name` | SBC address, Principal Investigator, STTR Research Institution |

*(Note: Strip whitespace from CSV headers on load; older historical rows lack `UEI` and only have `Duns` or company name, requiring fuzzy/normalized fallback matching.)*

### Critical Quirk: Are Phase III Awards Included in SBIR.gov Bulk Exports?
**No — SBIR.gov bulk exports effectively cover only Phase I and Phase II awards (plus Direct-to-Phase-II).**
- Per SBIR.gov official documentation and SBA annual reports, Phase III awards are funded from **non-SBIR/STTR** agency procurement budgets rather than SBIR set-asides.
- Small businesses are **not legally required** to report Phase III contracts to SBIR/STTR program offices, and contracting officers frequently omit Phase III coding in FPDS.
- The SBA Data Dictionary natively defines `phase` values as `1` or `2`.
- **Architectural implication**: Do **not** rely on SBIR.gov to determine whether a company transitioned to Phase III / production. You **must** cross-reference the company's `UEI` (and normalized company name) against **USASpending.gov** to detect Phase III and follow-on production contracts.

---

## 2. USPTO Open Data Portal (`data.uspto.gov`) — Patent File Wrapper API

### Base URL & Authentication
- **Portal / Account Management**: `https://data.uspto.gov`
- **API Base URL**: `https://api.uspto.gov`
- **Authentication Header**: `X-API-KEY: <your_api_key>`
  - Obtained by registering a USPTO.gov account, completing ID.me identity verification, and generating a key under **Manage API Key** on `data.uspto.gov`.
- **Coverage**: Public patent applications and file wrapper metadata filed on or after **January 1, 2001**.

### Assignee / Applicant Search Endpoint & Query Syntax
- **Endpoints**:
  - `GET https://api.uspto.gov/api/v1/patent/applications/search` (simplified Lucene query string in `q` + URL query params `offset`, `limit`)
  - `POST https://api.uspto.gov/api/v1/patent/applications/search` (advanced JSON payload with `q`, `filters`, `rangeFilters`, `pagination`, `sort`)
  - Single-application metadata: `GET /api/v1/patent/applications/{applicationNumberText}` (or `/meta-data`, `/documents`, `/transactions`)
  - Status code reference table: `GET /api/v1/patent/status-codes`
- **Critical Assignee vs. Applicant Field Distinction**:
  - `applicationMetaData.applicantBag.applicantNameText` (and `applicationMetaData.firstApplicantName`): The legal **applicant** listed during prosecution (often the company for post-AIA filings, or inventors for older/individual filings).
  - `assignmentBag.assigneeBag.assigneeNameText`: The **assignee** recorded via ownership transfer (WIPO ST.9 INID Code 73).
  - **Best practice**: Query **both** fields with an `OR` clause so you catch patents filed directly by the company *and* patents originally filed by inventors and later assigned to the company:
    ```json
    {
      "q": "applicationMetaData.applicantBag.applicantNameText:\"ACME DEFENSE\" OR assignmentBag.assigneeBag.assigneeNameText:\"ACME DEFENSE\"",
      "pagination": { "offset": 0, "limit": 100 },
      "sort": [{ "field": "applicationMetaData.filingDate", "order": "Desc" }]
    }
    ```

### Response Schema & Granted vs. Pending Distinction
Response envelope:
```json
{
  "count": 42,
  "patentFileWrapperDataBag": [
    {
      "applicationNumberText": "16330077",
      "applicationMetaData": {
        "inventionTitle": "...",
        "filingDate": "2019-03-01",
        "grantDate": "2022-05-10",
        "patentNumber": "11328000",
        "applicationStatusCode": 150,
        "applicationStatusDescriptionText": "Patented Case",
        "applicationTypeCode": "UTL",
        "applicationTypeLabelName": "Utility"
      }
    }
  ]
}
```
- **Distinguishing Granted Patents vs. Pending Applications**:
  - **Granted Patent**: `applicationMetaData.applicationStatusCode == 150` (`"Patented Case"`) AND `patentNumber` / `grantDate` are populated.
  - **Pending / Abandoned**: Status codes other than `150` (look up exact definitions via `GET /api/v1/patent/status-codes`), with `patentNumber` and `grantDate` absent/null.

### Rate Limits, Concurrency & Pagination
- **Weekly Quotas** (reset **Sunday 00:00 UTC**):
  - Metadata Retrieval APIs (including `/applications/search`): **5,000,000 calls/week** (pooled).
  - Patent File Wrapper Documents API: **1,200,000 calls/week**.
- **Critical Concurrency Restriction**: USPTO ODP enforces **1 active concurrent API call per API key**. Sending parallel requests with the same key triggers `HTTP 429 Too Many Requests`. Client code MUST serialize USPTO requests (e.g., semaphore/mutex of 1) and implement retry with backoff on `429`.
- **Pagination**: 0-indexed `offset` and `limit` (commonly 25–100 per page), with a deep-pagination ceiling of **10,000 records** (`offset + limit <= 10,000`).

---

## 3. USASpending.gov v2 API (`api.usaspending.gov/api/v2/`)

Primary source: `fedspendingtransparency/usaspending-api` GitHub repository (`usaspending_api/api_contracts/`).

### Authentication & Rate Limits
- **Authentication**: **None required** (open/keyless public API).
- **Rate Limits**: ~**1,000 requests per 300-second (5-minute) window** per source IP. Bursting or rapid parallel pagination triggers `HTTP 429` or intermittent `500` errors.

### Endpoint A: `POST /api/v2/search/spending_by_award/`
- **Request Schema**:
  ```json
  {
    "filters": {
      "time_period": [{ "start_date": "2021-10-01", "end_date": "2026-09-30" }],
      "award_type_codes": ["A", "B", "C", "D"],
      "agencies": [
        { "type": "awarding", "tier": "subtier", "name": "Department of the Air Force" }
      ],
      "recipient_search_text": ["EXAMPLEUEI12"]
    },
    "fields": [
      "Award ID",
      "Recipient Name",
      "Recipient UEI",
      "Award Amount",
      "Start Date",
      "End Date",
      "Awarding Agency",
      "Awarding Sub Agency",
      "Description",
      "generated_internal_id"
    ],
    "page": 1,
    "limit": 100,
    "sort": "Award Amount",
    "order": "desc"
  }
  ```
- **Response Schema**:
  - `results`: Array of objects keyed by the requested `fields` strings, including `generated_internal_id` (used as the path/body ID for `GET /api/v2/awards/{generated_internal_id}/` and `/api/v2/idvs/activity/`).
  - `page_metadata`: `{ "page": 1, "hasNext": true, "limit": 100, ... }`.
- **Critical Quirks**:
  1. **`award_type_codes` is mandatory and CANNOT mix award groups**:
     - **Contracts**: `["A", "B", "C", "D"]`
     - **IDVs**: `["IDV_A", "IDV_B", "IDV_B_A", "IDV_B_B", "IDV_B_C", "IDV_C", "IDV_D", "IDV_E"]`
     - **Grants**: `["02", "03", "04", "05"]`
     - Mixing codes across groups (e.g., `["A", "IDV_A"]`) fails with `HTTP 422` or `500`. You **must** issue separate requests for Contracts vs. IDVs and merge client-side.
  2. **Pagination limits**: Max `limit` is **100** per page; deep pagination hits a hard ceiling at **10,000 records** (where `page_metadata.hasNext` flips to `false` or errors). Shard large queries by fiscal year/agency or use `POST /api/v2/bulk_download/awards/`.

### Endpoint B: `POST /api/v2/idvs/activity/`
Returns child and grandchild awards (delivery orders, task orders) rolling up under a parent Indefinite Delivery Vehicle (IDV).
- **Request Schema**:
  ```json
  {
    "award_id": "CONT_IDV_FA864920D0001_9700",
    "limit": 100,
    "page": 1,
    "hide_edge_cases": true
  }
  ```
  - `award_id` (required): Must be the USASpending `generated_unique_award_id` / `generated_internal_id` (not the raw contract PIID).
  - `hide_edge_cases` (boolean): Filters out FPDS structural reporting anomalies (circular references / unlinked artifacts).
- **Response Schema**: `results[]` containing child/grandchild records (including `award_id`, `generated_unique_award_id`, `obligated_amount`, recipient/agency/period metadata) plus `page_metadata`.
- **Companion IDV Endpoints**: `GET /api/v2/idvs/amounts/{award_id}/` (rollup totals), `POST /api/v2/idvs/awards/`, `POST /api/v2/idvs/funding/`.

### Filtering by DoD / Air Force / CDAO Offices
- **DoD (Top-Tier)**:
  `{ "type": "awarding", "tier": "toptier", "name": "Department of Defense" }` (use `"type": "funding"` to capture funding agency instead).
- **Air Force (Sub-Tier)**:
  `{ "type": "awarding", "tier": "subtier", "name": "Department of the Air Force" }`.
- **CDAO (Office-Level Quirk)**:
  The **Chief Digital and Artificial Intelligence Office (CDAO)** is an office within OSD/DoD, **not** a standalone sub-tier agency in USASpending. Many CDAO procurements are executed by **Washington Headquarters Services (WHS)** (`tier: "subtier", name: "Washington Headquarters Services"`) or other DoD contracting offices.
  - To target CDAO: combine DoD/WHS `agencies` filters with `keywords: ["Chief Digital and Artificial Intelligence Office", "CDAO"]`, and optionally resolve exact contracting office names via `POST /api/v2/autocomplete/awarding_agency_office/`.

### Recipient UEI/Name Lookups & SBIR Phase III Detection
- **Recipient Lookups**:
  - `POST /api/v2/autocomplete/recipient/` with `{"search_text": "<company name or UEI>", "limit": 10}` resolves legal names, parent names, and UEIs.
  - `filters.recipient_search_text` in `/search/spending_by_award/` accepts an array of UEIs, legacy DUNS, or company name strings.
- **SBIR Phase III Detection in USASpending / FPDS**:
  - FPDS classifies SBIR/STTR contract actions under the `research` field:
    - `SR1` / `ST1`: SBIR / STTR Phase I
    - `SR2` / `ST2`: SBIR / STTR Phase II
    - **`SR3` / `ST3`**: **SBIR / STTR Phase III**
  - **Quirk**: `/search/spending_by_award/` does not expose a native `research` filter parameter. To inspect FPDS `research` codes, fetch individual award details via `GET /api/v2/awards/{generated_internal_id}/` or use bulk downloads.
  - **Under-coding caveat**: Because contracting officers frequently omit `SR3`/`ST3` tags on Phase III sole-source awards, **do not filter solely on `SR3`/`ST3`**. Instead, treat *all* post-Phase-II non-SBIR federal contract and IDV task-order obligations for a company's UEI (filtering out `SR1`/`SR2`/`ST1`/`ST2` or known SBIR contract numbers) as the primary commercialization/transition signal.

---

## Primary Sources Cited
1. **SBIR.gov Data Resources & Bulk Downloads**: `https://www.sbir.gov/data-resources`, `https://data.www.sbir.gov/awarddatapublic/award_data.csv`
2. **SBIR.gov Official Award Data Dictionary & API Docs**: `https://www.sbir.gov/sites/default/files/data_dictionary.html`, `https://www.sbir.gov/api/documentation`
3. **USPTO Open Data Portal (ODP) & Patent File Wrapper API**: `https://data.uspto.gov`, `https://api.uspto.gov/api/v1/patent/applications/search`, `https://api.uspto.gov/api/v1/patent/status-codes`
4. **USASpending.gov API v2 Official Repository & Contracts**: `https://github.com/fedspendingtransparency/usaspending-api` (`api_contracts/search_filters.md`, `/api/v2/search/spending_by_award/`, `/api/v2/idvs/activity/`, `/api/v2/autocomplete/recipient/`, `/api/v2/autocomplete/awarding_agency_office/`)
5. **FPDS Data Element Dictionary (`Research` codes SR1–SR3 / ST1–ST3)**: `https://www.fpds.gov`
