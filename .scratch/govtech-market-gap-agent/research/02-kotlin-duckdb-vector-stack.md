# Research: Kotlin/JVM DuckDB and Local Vector Search Stack

**Ticket:** [02-research-kotlin-duckdb-vector-stack.md](../issues/02-research-kotlin-duckdb-vector-stack.md)  
**Date:** 2026-12-09  
**Conclusion:** **No hard blocker** to keeping the offline SBIR ingestion pipeline and local semantic search store 100% pure Kotlin/JVM. Use `org.duckdb:duckdb_jdbc:2.0.1.0` + `com.google.genai:google-genai:2.7.0` (`gemini-embedding-001` at 768 MRL dimensions) + exact brute-force `array_cosine_distance` on `FLOAT[768]` in a glibc-based container (Debian/Ubuntu, not Alpine).

---

## 1. DuckDB JDBC on Kotlin/JVM

### Latest Gradle Coordinates
- **Artifact:** `org.duckdb:duckdb_jdbc`
- **Latest stable version:** `2.0.1.0` (extended-support `1.5.6.0` and `1.4.5.0` streams are also published on Maven Central).
- **Gradle (Kotlin DSL):**
  ```kotlin
  implementation("org.duckdb:duckdb_jdbc:2.0.1.0")
  ```
- **Primary sources:** [DuckDB Java (JDBC) Docs](https://duckdb.org/docs/api/java), [duckdb/duckdb-java](https://github.com/duckdb/duckdb-java), [Maven Central (`org.duckdb:duckdb_jdbc`)](https://central.sonatype.com/artifact/org.duckdb/duckdb_jdbc).

### Native Library Packaging (macOS, Linux, Docker)
- **Fat JAR with multi-platform binaries:** `org.duckdb:duckdb_jdbc` bundles native shared libraries inside the JAR and loads the matching platform binary automatically at runtime — covering **macOS (`arm64` Apple Silicon & `x86_64`)**, **Linux (`x86_64` & `aarch64`/`arm64`)**, and Windows (`x86_64`). No separate native install is required on macOS or glibc Linux.
- **Docker constraint — Avoid Alpine (`musl`):** The bundled Linux `.so` binaries are compiled against **glibc**. Running `duckdb_jdbc` on Alpine Linux (`musl libc`) fails with `UnsatisfiedLinkError` or dynamic linker errors (`/lib/ld-linux-x86-64.so.2`). While `apk add libc6-compat libstdc++` is a known workaround, DuckDB's official guidance is to use **glibc-based Linux images** (e.g., Debian-slim, Ubuntu, or `eclipse-temurin:21-jre-jammy`) for stability and performance.
- **Primary sources:** [DuckDB Installation / Platform Support](https://duckdb.org/docs/installation/), [duckdb/duckdb-java](https://github.com/duckdb/duckdb-java).

### Bulk CSV/JSON Ingestion & Writing Embeddings
DuckDB gives the Kotlin pipeline two complementary high-throughput ingestion paths:
1. **Declarative SQL file ingestion (`read_csv_auto` / `read_json_auto`):**
   - For bulk SBIR award dumps on disk (CSV or NDJSON/JSON arrays), DuckDB's native C++ CSV/JSON sniffers infer schema and stream directly into tables via JDBC `Statement.execute(...)` without hydrating rows on the JVM heap:
     ```sql
     CREATE TABLE sbir_awards AS SELECT * FROM read_csv_auto('sbir_awards.csv');
     CREATE TABLE sbir_raw    AS SELECT * FROM read_json_auto('sbir_awards.json');
     ```
2. **Programmatic bulk loading (`org.duckdb.DuckDBAppender`):**
   - For writing computed embeddings back into DuckDB, `DuckDBAppender` bypasses SQL parsing and supports `FLOAT[N]` fixed-size array columns directly via `appender.append(floatArray)` (with optional null-mask overload).
   - Standard `PreparedStatement` also supports array binding via `conn.createArrayOf("FLOAT", boxedFloatArray)` + `pstmt.setObject(idx, sqlArray)`, though `DuckDBAppender` is significantly faster for bulk writes.
- **Primary sources:** [DuckDB Java Appender Docs](https://duckdb.org/docs/clients/java#appender), [DuckDB CSV Import Docs](https://duckdb.org/docs/data/csv/overview), [DuckDB JSON Import Docs](https://duckdb.org/docs/data/json/overview).

---

## 2. Local Vector Search in DuckDB (`vss` HNSW vs. Exact Brute-Force)

### Current Status & Limitations of `vss` (HNSW)
DuckDB's `vss` extension provides an HNSW index backed by USearch (`INSTALL vss; LOAD vss;`). It has **four critical limitations** documented by DuckDB:
1. **Experimental persistence:** By default, HNSW indexes are restricted to **in-memory databases**. Creating an HNSW index on a file-backed `.duckdb` database requires:
   ```sql
   SET hnsw_enable_experimental_persistence = true;
   ```
   DuckDB explicitly warns that **WAL crash-recovery is not implemented** for custom extension indexes; an abrupt crash during writes can corrupt the index. *(Note: if the `.duckdb` file is built offline and opened `READ_ONLY` at agent runtime, write-time WAL corruption is avoided — though the flag remains experimental.)*
2. **Fixed-size `FLOAT[N]` only:** Only 32-bit `FLOAT[N]` fixed-size `ARRAY` columns can be indexed (variable-length `LIST` and `DOUBLE[N]` are not supported).
3. **RAM outside DuckDB's buffer manager:** The HNSW graph must fit entirely in RAM and is allocated by USearch *outside* DuckDB's buffer manager, so it **does not respect `memory_limit`**.
4. **Post-filtering caveat:** `WHERE` predicates combined with an HNSW `ORDER BY array_cosine_distance(...) LIMIT k` query are applied *after* top-$k$ index retrieval, which can return **fewer than `k` rows** on selective filters (e.g., filtering SBIR awards by agency, phase, or fiscal year).
5. **Metric function requirement:** HNSW index acceleration requires **`array_cosine_distance`** (lower = closer, `0` = identical) with `WITH (metric = 'cosine')` — **not** `array_cosine_similarity` (higher = closer, `1` = identical).

- **Primary source:** [DuckDB `vss` Extension Docs](https://duckdb.org/docs/extensions/vss).

### Is Exact Brute-Force Fast Enough for ~200k SBIR Abstracts?
**Yes — exact brute-force is the recommended starting point for ~200k rows.**
- **Footprint math:**
  - `200,000 × 768 floats × 4 bytes` (`FLOAT[768]`) ≈ **614 MB** uncompressed.
  - `200,000 × 3,072 floats × 4 bytes` (`FLOAT[3072]`) ≈ **2.46 GB** uncompressed.
- **Execution speed:** DuckDB stores `FLOAT[N]` contiguously without pointer chasing and executes `array_cosine_distance` / `array_cosine_similarity` across 2,048-row columnar chunks using its multi-threaded, SIMD-vectorized engine. Scanning ~614 MB in RAM across CPU cores completes in **tens of milliseconds** (~20–150 ms depending on hardware), and even faster when SQL `WHERE` predicates (agency, year, program, phase) prune rows *before* computing vector distances.
- **Operational win:** Exact brute-force gives **100% exact recall**, **exact SQL pre-filtering** (never returns fewer than `k` rows), **zero experimental flags**, and **zero `vss` extension loading risk**. You can add `vss` HNSW later without changing the `FLOAT[768]` schema or `ORDER BY array_cosine_distance(...) LIMIT k` query syntax if the corpus grows into the millions.
- **Primary sources:** [DuckDB `ARRAY` Type Docs](https://duckdb.org/docs/sql/data_types/array), [DuckDB `vss` Extension Docs](https://duckdb.org/docs/extensions/vss).

---

## 3. Embedding Generation from Kotlin/JVM

### Google Gemini Embeddings (`com.google.genai:google-genai`)
- **Gradle dependency (latest):**
  ```kotlin
  implementation("com.google.genai:google-genai:2.7.0")
  ```
- **Current recommended model:** **`gemini-embedding-001`** (supersedes legacy `text-embedding-004`; `gemini-embedding-2` also exists for multimodal embeddings).
  - **Max input length:** `2,048` tokens per text (easily covers SBIR abstracts, which are typically 200–500 tokens).
  - **Dimensions:** `3,072` default; supports **Matryoshka Representation Learning (MRL)** truncation to `1,536` or **`768`** via `EmbedContentConfig.builder().outputDimensionality(768)` (4× smaller storage and 4× faster brute-force scans with minimal retrieval quality loss).
  - **Task types:** Supports `RETRIEVAL_DOCUMENT` (offline indexing) and `RETRIEVAL_QUERY` (online agent search) via `EmbedContentConfig.builder().taskType(...)`.
- **Batching & Java SDK API:**
  - **Synchronous batched calls:** `client.models.embedContent("gemini-embedding-001", List<String>, config)` embeds a list of texts in a single HTTP round trip.
  - **Asynchronous Batch API:** `client.batches.create(...)` supports JSONL file-backed batch jobs (up to 1,000,000 requests per job) at **50% cost** outside tight real-time RPM/TPM pools.
- **Pricing & Rate Limits (Google AI Studio):**
  - **Online API:** `$0.15` / 1M input tokens.
  - **Batch API:** `$0.075` / 1M input tokens.
  - **Estimated one-time cost for ~200k SBIR abstracts** (~60–80M tokens at 300–400 tokens/abstract): **~$4.50–$6.00 via Batch API** or **~$9.00–$12.00 online**.
  - **Rate limits:** Enforced per project across RPM (thousands of RPM on paid tiers), TPM (e.g., 1M TPM Tier 1, 5M TPM Tier 2), and RPD (unlimited on paid tiers). Implement exponential backoff on HTTP `429 RESOURCE_EXHAUSTED` for synchronous bulk runs, or use the Batch API.
- **Primary sources:** [Maven Central (`com.google.genai:google-genai`)](https://central.sonatype.com/artifact/com.google.genai/google-genai), [googleapis/java-genai](https://github.com/googleapis/java-genai), [Gemini API Embeddings Docs](https://ai.google.dev/gemini-api/docs/embeddings), [Gemini API Rate Limits & Pricing](https://ai.google.dev/gemini-api/docs/rate-limits).

### Local JVM Alternatives (ONNX Runtime / DJL / LangChain4j)
If zero API cost or strictly air-gapped offline embedding is ever required, pure-JVM local inference is mature:
- **LangChain4j self-contained ONNX artifacts** bundle Microsoft ONNX Runtime, the tokenizer, and quantized INT8 model weights directly in Maven JARs (zero Python, zero external files):
  ```kotlin
  implementation("dev.langchain4j:langchain4j-embeddings-bge-small-en-v15-q:1.24.1") // 384-dim, strong MTEB
  // or:
  implementation("dev.langchain4j:langchain4j-embeddings-all-minilm-l6-v2-q:1.24.1") // 384-dim, fastest
  ```
- **Trade-offs vs. `gemini-embedding-001`:**
  - **Pros:** `$0` marginal cost, no rate limits, works offline, 384-dim vectors take half the RAM (~307 MB for 200k rows).
  - **Cons:** Lower retrieval quality than `gemini-embedding-001` on domain-heavy technical/GovTech abstracts, slower CPU-only bulk embedding of 200k abstracts unless run on a multi-core machine or GPU, and ONNX Runtime shares the same glibc Linux requirement as DuckDB.
- **Recommendation:** Use **`gemini-embedding-001` (768-dim MRL)** for SBIR indexing and query embedding — the one-time corpus cost is ~$5–$12 and reuses the `com.google.genai:google-genai` SDK already in the Google ADK Kotlin stack. Keep ONNX (`langchain4j-embeddings-bge-small-en-v15-q`) as a fallback only if offline/zero-cost embedding becomes a hard requirement.
- **Primary sources:** [LangChain4j Embeddings GitHub](https://github.com/langchain4j/langchain4j-embeddings), [ONNX Runtime Java](https://onnxruntime.ai/docs/get-started/with-java.html).

---

## 4. Risks & Blockers Assessment

| Risk / Concern | Severity | Mitigation |
|---|---|---|
| **Alpine Linux (`musl`) Docker images** | High if overlooked | Use glibc-based images (`eclipse-temurin:21-jre-jammy` or Debian-slim). Do **not** use Alpine. |
| **`vss` HNSW experimental persistence & post-filtering** | Medium | Skip `vss` initially; use exact brute-force `array_cosine_distance` on `FLOAT[768]`. If `vss` is added later, build the `.duckdb` offline and mount `READ_ONLY`. |
| **Gemini API `429 RESOURCE_EXHAUSTED` during 200k backfill** | Low | Use Gemini Batch API (`client.batches`) or chunked synchronous `embedContent(List<String>)` with exponential backoff and checkpointing into DuckDB. |
| **JVM heap pressure during bulk ETL** | Low | Let DuckDB ingest raw CSV/JSON via `read_csv_auto` / `read_json_auto` in C++, stream batches of abstracts to Gemini, and write vectors via `DuckDBAppender`. |

**Verdict:** There is **no hard blocker** that would force keeping Python for the offline SBIR ETL pipeline. A pure Kotlin/JVM stack cleanly handles bulk CSV/JSON ingestion, batched Gemini embeddings, and fast local semantic search in a single Gradle project.
