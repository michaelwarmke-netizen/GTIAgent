# 02: Multi-format parsing, per-type chunking registry, and scanned-PDF OCR

**What to build:** Full multi-format document ingestion extending the tracer bullet so users can feed mixed corpora containing HTML, PDF (including scanned image-only PDFs), Word documents, presentations, spreadsheets, JSON, XML, YAML, and generic CSV/TSV files alongside plain text and Markdown. Incoming files are classified by Apache Tika MIME-type detection (magic bytes plus filename) and routed through a configurable document-type registry pairing an off-the-shelf parser (and optional transformer) with a sensible default chunking strategy for that format. Scanned PDFs automatically run Tesseract OCR only on pages lacking extractable text when Tesseract is installed locally, with an opt-out flag and a graceful warning-and-skip when Tesseract is unavailable. Corrupt, empty, oversized, or unsupported files are isolated and recorded as failed without aborting the rest of the batch.

**Blocked by:** 01: Tracer-bullet document ingestion (`docs add` & `docs list` for plain text and Markdown)

**Status:** ready-for-human

- [x] Apache Tika and Jsoup HTML-to-text LangChain4j packages are added strictly to the ingestion module, reusing the repository's existing JSON and CSV libraries for JSON pretty-printing and generic CSV/TSV row formatting
- [x] No hand-rolled document parsers or text splitters are introduced; every format maps to an off-the-shelf parser/transformer and LangChain4j chunking strategy (including Markdown heading-aware, HTML Jsoup + paragraph-first, PDF sentence-aware, Word recursive, presentations paragraph-first, spreadsheets/CSV line-based, and JSON/XML/YAML structural regex with recursive/line fallback)
- [x] MIME-type detection routes files accurately even when extensions vary, with external XML entity (XXE) expansion disabled and a configurable maximum extracted character cap per document
- [x] PDF parsing configures Apache Tika OCR in automatic mode via Tesseract so text-based PDFs skip OCR while scanned image-only PDFs are OCR'd when Tesseract is present on the host; passing a disable-OCR flag skips OCR, and running on a host without Tesseract logs a clear warning instead of crashing
- [x] Corrupt, empty, oversized, or unsupported files are recorded with failed status and an error message in the documents table while remaining valid files in the same batch still succeed
- [x] Unit tests using real tiny fixture files for PDF, DOCX, HTML, XML, JSON, YAML, Markdown, CSV, and TXT—plus corrupt/empty/oversized edge cases and a scanned-PDF OCR test gated on local Tesseract availability—pass offline, and the 200-line file-length convention test remains green
