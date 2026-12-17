# 01: Tracer-bullet document ingestion (`docs add` & `docs list` for plain text and Markdown)

**What to build:** A working end-to-end document ingestion path inside the ingestion CLI that adds plain text and Markdown files (single file, multiple files, or a directory) into the existing local DuckDB database alongside the federal R&D grant (SBIR) tables, and lists what has been indexed. Off-the-shelf LangChain4j parsing and chunking packages are added only to the ingestion module so the deployed agent runtime image stays lean. Each document type uses its own default chunking strategy (recursive splitting for plain text, heading-aware regex splitting with recursive fallback for Markdown). Chunks are partitioned by chunking strategy key, and embeddings are stored in a content-addressed table keyed by content hash, embedding model, and vector dimensions. Re-running `docs add` on unchanged files skips them completely, and editing part of a file re-embeds only the chunks whose content actually changed.

**Blocked by:** None (can start immediately)

**Status:** ready-for-human

- [x] Off-the-shelf LangChain4j core parsing and splitting dependencies are added strictly to the ingestion module (not exposed to the agent runtime or core modules)
- [x] Persistent tables for documents, strategy-partitioned document chunks, content-addressed chunk embeddings, and document ingestion runs are created automatically in the existing DuckDB database without altering existing SBIR tables
- [x] Running `docs add` on plain text and Markdown files (individually or in a directory) parses them with the off-the-shelf text parser, splits plain text with recursive chunking and Markdown with heading-aware regex splitting backed by recursive fallback, embeds chunks, and records an ingestion-run audit entry
- [x] Running `docs add` a second time on unchanged files skips parsing, embedding, and database writes for those files
- [x] Editing a portion of an already-indexed document replaces only that document's updated chunk rows and calls the embedding client only for chunks with new content hashes (reusing existing vectors for unchanged chunks)
- [x] Running `docs list` displays indexed documents with their type, active strategy, chunk count, and status
- [x] Unit tests using real fixture files and in-memory DuckDB pass, and the repository's 200-line file-length convention test remains green
