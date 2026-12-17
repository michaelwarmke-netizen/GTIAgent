# 04: Supporting document retrieval in the Dossier workflow with verified `[DOC]` citations

**What to build:** End-to-end integration of indexed multi-format documents into the market-gap intelligence workflow so the agent retrieves relevant passages during enrichment and uses them as grounded supporting context inside the generated Dossier. Search combines semantic cosine similarity with keyword matching and queries only the active chunking strategy partition per document type (defaulting to the registry's default and overridable via configuration) so side-by-side strategy partitions never produce duplicate hits. Retrieved chunks run in parallel during enrichment and flow strictly as supporting narrative context without altering deterministic `Landscape Verdict`, `Vendor Classification`, or `Mill Risk Score` calculations. The synthesizer can cite them using `[DOC:<id>]`, and dollar amounts and contract/patent identifiers extracted from the retrieved chunks are added to the verified citation registry so grounded quotes pass the citation guardrail while fabricated citations continue to be rejected.

**Blocked by:** 01: Tracer-bullet document ingestion (`docs add` & `docs list` for plain text and Markdown)

**Status:** ready-for-human

- [x] A document search port and DuckDB-backed repository perform hybrid semantic and keyword retrieval over indexed document chunks, filtering to a single active strategy key per document type (defaulted from the registry and overridable via configuration)
- [x] Querying a database where document tables have not been created yet returns an empty result list cleanly without failing the workflow
- [x] A `search_documents` tool is registered and executed in parallel during the workflow's enrichment phase, saving retrieved document matches into session state for synthesis
- [x] Deterministic `Landscape Verdict`, `Vendor Classification`, `Classification Rationale`, and `Mill Risk Score` outputs are completely unchanged by retrieved document chunks
- [x] A `DOCUMENT` citation source and `[DOC:<id>]` tag format are supported by the synthesizer prompt and verified by the citation guardrail
- [x] Dollar figures and contract or patent identifiers appearing in retrieved document chunks are extracted into the verified citation registry so quoting them alongside `[DOC:<id>]` passes verification, while fabricated `[DOC]` tags or ungrounded numbers/IDs are still flagged and rejected
- [x] Unit tests verify active-strategy filtering, missing-table gracefulness, workflow wiring, citation verification for valid and hallucinated `[DOC]` quotes, and the 200-line file-length convention test remains green
