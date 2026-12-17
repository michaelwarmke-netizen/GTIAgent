# 03: Side-by-side strategy overrides and incremental corpus management (`docs remove` & `docs sync`)

**What to build:** Full incremental corpus lifecycle management at the ingestion CLI level so operators can add, re-chunk with alternative strategies, remove, or synchronize documents without ever reindexing the entire database. Overriding a chunking strategy for a document type (e.g., comparing sentence vs. recursive chunking on PDFs) stores the new chunks in a separate strategy partition alongside the old ones for A/B comparison. `docs remove` transactionally removes a document's chunks and metadata (either across all strategy partitions or for a single specified strategy) and prunes any embeddings no longer referenced by any chunk. `docs sync` reconciles a directory root by adding new files, updating changed ones, skipping unchanged ones, and removing deleted files that belong to that root without disturbing files added from other locations.

**Blocked by:** 01: Tracer-bullet document ingestion (`docs add` & `docs list` for plain text and Markdown)

**Status:** ready-for-agent

- [ ] Ingestion accepts per-document-type strategy overrides (strategy name, chunk size, and overlap) in addition to registry defaults
- [ ] Re-ingesting a document with a different strategy writes its new chunks under the new strategy partition without deleting or overwriting chunks stored under previous strategy partitions
- [ ] Running `docs remove` for a document path or ID transactionally deletes all strategy partitions and the document record by default, leaving all other documents in the database untouched
- [ ] Passing a strategy filter to `docs remove` deletes only that strategy's chunk partition (keeping other partitions and the document record intact until no partitions remain)
- [ ] After `docs remove` or `docs sync` deletions, content-addressed embeddings no longer referenced by any remaining chunk row are pruned, while embeddings still shared with another chunk are preserved
- [ ] Running `docs sync` on a directory adds new files, updates modified files (or files whose active config fingerprint changed), skips unchanged files, and removes deleted files previously recorded under that same corpus root without removing manually added files from outside that root
- [ ] Unit tests verify zero full reindex on single-file add/edit/remove/sync, side-by-side partition preservation, and orphan embedding pruning, and the 200-line file-length convention test remains green
