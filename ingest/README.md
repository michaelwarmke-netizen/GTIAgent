# `:ingest`

Batch CLI pipeline that imports bulk SBIR/STTR federal R&D award CSV exports into a local DuckDB database (`data/sbir_intel.duckdb`) with incremental, model-partitioned embeddings.

## Key Files
- `IngestMain.kt` — Thin CLI entrypoint (`--csv`, `--db`, `--agency`, `--min-year`, `--embed-all`, `--skip-embeddings`, `--force-rebuild`, `--max-rpm`, `--min-rows`).
- `SbirIngestionPipeline.kt` — Orchestrates whole-CSV idempotency checks, parsing, embedding, table swap, and orphan pruning.
- `SbirCsvParser.kt` — Validates headers, parses rows, filters overloaded/sentinel DUNS numbers, and builds deterministic `awardKey` hashes.
- `SbirSchema.kt` — DuckDB DDL for `sbir_award_embeddings` (keyed by `(award_key, embedding_model, dimensions)`), `ingestion_runs`, and staging tables.
- `SbirEmbeddingStage.kt` — Hashes award text to reuse unchanged embeddings and computes intra-vendor pairwise cosine similarity.
- `SbirTableWriter.kt` — Bulk-loads via DuckDB Appender, aggregates `vendor_entities`, swaps tables atomically, and prunes orphaned embeddings.

## Usage & Testing
```bash
# SBIR/STTR bulk CSV ingestion
./gradlew :ingest:run --args="--csv data/raw/award_data.csv --skip-embeddings --min-rows 1"

# Supporting document ingestion (TXT, MD, HTML, PDF, DOCX, PPTX, XLSX, JSON, XML, YAML, CSV, TSV)
./gradlew :ingest:run --args="docs add path/to/notes.md path/to/docs_dir --skip-embeddings"
./gradlew :ingest:run --args="docs add path/to/report.pdf --strategy pdf=recursive:800:100 --skip-embeddings"
./gradlew :ingest:run --args="docs sync path/to/docs_dir --skip-embeddings"
./gradlew :ingest:run --args="docs remove doc-1234567890abcdef --strategy recursive:800:100"
./gradlew :ingest:run --args="docs list"

./gradlew :ingest:test
```
