# Design Kotlin SBIR ingestion pipeline and DuckDB/vector schema

Type: grilling
Status: resolved
Blocked by: 02, 03, 04

## Question

Grounded in [Research Kotlin/JVM DuckDB and local vector search options](./02-research-kotlin-duckdb-vector-stack.md), [Research SBIR.gov bulk export, USPTO ODP, and USASpending v2 APIs](./03-research-federal-data-apis-and-schemas.md), and [Provision USPTO ODP & Gemini API keys and download SBIR bulk sample](./04-provision-credentials-and-sample-sbir-data.md):

1. **DuckDB schema & indexing**: What tables, columns, primary keys, and indexes should store SBIR awards, normalized vendor keys, and abstract embeddings?
2. **Vector search & embedding strategy**: Which embedding model and vector search mechanism (DuckDB `vss`/HNSW vs. exact cosine scan vs. alternative) will we use, and what is the expected ingestion time/cost and query latency?
3. **Ingestion & refresh workflow**: How is the Kotlin offline ingestion job invoked (Gradle task / CLI), how does it handle idempotent re-runs or incremental refreshes of new SBIR bulk drops, and what data validation checks fail the load?
4. **External API caching**: How should local response caching for USPTO ODP and USASpending v2 be structured (DuckDB cache tables vs. disk cache, TTL, cache keys) to avoid rate limits and keep repeated runs fast?

## Answer

### 1. Dual-File DuckDB Architecture & Schema
Keep the pre-built SBIR knowledge base strictly separated from the runtime API cache to allow read-only Docker image baking and lock-free concurrent reads:
- **`data/sbir_intel.duckdb`** (opened `ACCESS_MODE = READ_ONLY` by the agent at runtime; 4 tables):
  1. **`sbir_awards`**: Keyed by deterministic `award_key` (`SHA-256` of canonical CSV fields + occurrence index for exact duplicate rows, since `Contract` is blank on 52k rows and duplicated on 8.9k). Stores cleaned/typed fields: `award_amount_usd DOUBLE`, `proposal_award_date DATE`, `contract_end_date DATE`, `award_year INT`, `phase`, `program`, `agency`, `branch`, `contract`, `agency_tracking_number`, `duns_clean` (`NULL` when invalid/sentinel), `company_raw`, `normalized_company_name`, `dba_alias`, `award_title`, `abstract`, `vendor_key`.
  2. **`sbir_award_embeddings`**: Separate table (`award_key VARCHAR PRIMARY KEY`, `content_hash VARCHAR`, `embedding_model VARCHAR`, `embedding FLOAT[768]`, `embedded_at TIMESTAMP`) so CSV reloads and relational schema changes never wipe or re-pay for unchanged embeddings.
  3. **`vendor_entities`**: Materialized during ingestion (`vendor_key VARCHAR PRIMARY KEY` — validated 9-digit DUNS when available, else normalized company name; `canonical_name`, `duns_clean`, `aliases VARCHAR[]`, `total_sbir_awards INT`, `phase1_count INT`, `phase2_count INT`, `total_sbir_dollars DOUBLE`, `latest_phase2_end_date DATE`, `embedded_award_count INT`, `intra_vendor_mean_sim DOUBLE`).
     - **`intra_vendor_mean_sim` precomputation**: Computed over each vendor's **most recent 30 embedded awards** (`<= 435` pairwise comparisons) to stay fast and deterministic for prolific SBIR mills; stored as `NULL` (0 pts penalty) when a vendor has `< 2` embedded awards.
  4. **`ingestion_runs`**: Audit log recording run ID, CSV SHA-256 hash, row counts, invalid/sentinel DUNS count, skipped-abstract count, embedding counts, and timestamps.
- **`data/api_cache.duckdb`** (read-write at runtime, serialized via a single Kotlin `Mutex` writer):
  - Single table **`external_api_cache`**: `cache_key VARCHAR PRIMARY KEY` (`SHA-256(source | endpoint | canonical_sorted_request_json)`), `source VARCHAR`, `endpoint VARCHAR`, `request_json VARCHAR`, `http_status INT`, `response_json VARCHAR`, `fetched_at TIMESTAMP`, `expires_at TIMESTAMP`.

### 2. Corpus Scope, Embeddings & Exact Vector Search
- **Relational Ingest**: Ingest **all 207,731 rows** (all agencies, 1983–2024) from the public-domain SBIR.gov bulk CSV (`award_data.csv`, 0 network calls during ingest) so vendor award counts and cross-agency mill history are complete.
- **Default Embedding Slice**: Default to **`DoD, Award Year >= 2020`** (`13,816` rows, ~4.7M tokens, ~140 batched requests, ~$0.70 paid — small enough to stay within Gemini Free Tier's 1,000 RPD when throttled). Expose CLI flags `--agency all`, `--min-year <YYYY>`, `--embed-all`, `--max-rpm`, and `--max-tpm` to widen coverage on demand.
- **Embedding Model & Input**: `gemini-embedding-001` (`outputDimensionality = 768`) via `com.google.genai:google-genai`. Embed `"${awardTitle}\n\n${abstract}"` truncated to `6,000` characters (~1,500 tokens, safely under the 2,048-token model cap) with `taskType = RETRIEVAL_DOCUMENT` at ingest time and `RETRIEVAL_QUERY` at search time.
- **Execution Mode & Search**: Resumable online batched `embedContent` checkpointed to `sbir_award_embeddings` per batch, with configurable RPM/TPM throttling and exponential backoff + jitter on `429`. Search via exact DuckDB SIMD `ORDER BY array_cosine_distance(...) LIMIT k` (skipping experimental `vss` HNSW).

### 3. Offline Ingestion CLI, Refresh Semantics & Validation Gates
- **Invocation**: Standalone Kotlin CLI / Gradle subproject (`:ingest`, e.g., `./gradlew :ingest:run --args="--csv data/raw/award_data.csv"`). Never auto-download the 351 MB CSV on agent startup.
- **Idempotent Refresh**: Full-CSV rebuild of `sbir_awards` and `vendor_entities` via staging tables + atomic swap, combined with **incremental embedding** of only new or changed `content_hash` rows in `sbir_award_embeddings`.
- **Validation Gates**:
  - **Hard fail (abort before atomic swap)**: Missing any required CSV header (`Company`, `Award Title`, `Agency`, `Phase`, `Award Year`, `Award Amount`, `Duns`, `Abstract`), total parsed rows `< 100,000`, or `> 5%` unrecoverable numeric/year parse failures.
  - **Soft warn / normalize (log to `ingestion_runs`)**: Invalid/sentinel DUNS -> `duns_clean = NULL`; missing dates -> `NULL` (handled by **Phase II Window** fallbacks); missing/blank `Abstract` -> keep relational row, skip embedding.

### 4. External API Caching & Rate-Limit Concurrency
- **TTLs & Caching Rules**: **14-day TTL** for USPTO ODP and **7-day TTL** for USASpending v2. Cache `HTTP 200` responses only (including deterministic empty results); never cache `429`/`5xx` errors. Support a runtime `--no-cache` / bypass flag.
- **Client Concurrency Guards** (per official TOS):
  - **USPTO ODP**: Enforce `concurrency = 1` via a Kotlin `Mutex` (strict single-flight per API key; 5M metadata calls/week quota).
  - **USASpending v2**: Cap `concurrency <= 4` with token-bucket throttling well below the 1,000 req / 5 min per-IP guideline.
