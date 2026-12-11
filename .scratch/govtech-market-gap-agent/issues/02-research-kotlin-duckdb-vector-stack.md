# Research Kotlin/JVM DuckDB and local vector search options

Type: research
Status: resolved

## Question

What are the primary-source capabilities, limitations, and Gradle dependencies for running a pure-Kotlin/JVM offline SBIR ingestion pipeline and local semantic search store?

Specifically investigate from primary sources (DuckDB official docs, Google GenAI Java/Kotlin SDK docs, JVM vector search docs):
1. **DuckDB JDBC on Kotlin/JVM**: Latest `org.duckdb:duckdb_jdbc` coordinates, native library packaging on macOS/Linux (including Docker/Alpine vs. Debian), and bulk CSV/JSON ingestion (`read_csv_auto` / `read_json_auto`).
2. **Local vector search in DuckDB**: Current status of DuckDB's `vss` (HNSW) extension — including persistence support (`hnsw_enable_experimental_persistence`), limitations, and whether `array_cosine_similarity` / exact brute-force scan over ~200k SBIR abstracts is fast enough without HNSW.
3. **Embedding generation from Kotlin/JVM**: Current Gemini embedding model name and Java/Kotlin SDK (`com.google.genai:google-genai`) batch embedding API & rate limits, vs. local ONNX/DJL embedding alternatives.
4. **Risks/blockers**: Any hard blocker that would force keeping Python for offline ETL instead of pure Kotlin/JVM.

## Answer

**No hard blocker** to keeping the offline SBIR ingestion pipeline and local semantic search store 100% pure Kotlin/JVM.

- **DuckDB JDBC (`org.duckdb:duckdb_jdbc:2.0.1.0`)**: Bundles native binaries for macOS (`arm64`/`x86_64`) and glibc Linux (`x86_64`/`arm64`) inside the JAR. Supports SQL-native `read_csv_auto` / `read_json_auto` for bulk file ingestion and `DuckDBAppender.append(floatArray)` for fast `FLOAT[N]` vector writes. **Docker requirement:** use glibc-based images (Debian/Ubuntu), not Alpine (`musl`).
- **Local vector search**: Skip DuckDB's `vss` HNSW extension initially (`hnsw_enable_experimental_persistence` lacks WAL crash-recovery, ignores `memory_limit`, and post-filters `WHERE` clauses). For ~200k SBIR abstracts at `FLOAT[768]` (~614 MB), exact brute-force `ORDER BY array_cosine_distance(...) LIMIT k` runs in tens of milliseconds via DuckDB's SIMD-vectorized engine with 100% recall and exact SQL pre-filtering.
- **Embeddings (`com.google.genai:google-genai:2.7.0`)**: Use `gemini-embedding-001` with MRL `outputDimensionality(768)` via `client.models.embedContent("gemini-embedding-001", List<String>, config)` or async `client.batches` (~$4.50–$6.00 one-time Batch API cost / ~$9–$12 online for ~200k abstracts). Pure-JVM ONNX fallback (`dev.langchain4j:langchain4j-embeddings-bge-small-en-v15-q:1.24.1`) is available if strictly offline/zero-cost embedding is needed.

Full cited findings: [02-kotlin-duckdb-vector-stack.md](../research/02-kotlin-duckdb-vector-stack.md)
