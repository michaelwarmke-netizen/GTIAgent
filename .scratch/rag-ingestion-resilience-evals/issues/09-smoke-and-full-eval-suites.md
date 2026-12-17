# 09: High-signal offline smoke eval (`smokeEval`) and scored comprehensive eval (`fullEval`)

**What to build:** Two complementary evaluation suites sitting alongside the existing golden and live evals: (1) a small, fast, offline `smokeEval` suite (4–5 high-signal cases) designed to catch glaring regressions immediately in CI with a strict 100% pass gate, and (2) an expanded, comprehensive `fullEval` suite (~20–30 cases) that measures overall agent quality across realistic tasks and edge cases and outputs a structured JSON and Markdown scorecard (plus a concise console summary) with per-dimension scores and an overall weighted score. `fullEval` is informational by default so teams can track score trends without brittle CI breaks, and optionally fails if invoked with a minimum score threshold property.

**Blocked by:** 04: Supporting document retrieval in the Dossier workflow with verified `[DOC]` citations, 05: Resilient LLM calls with exponential backoff, jitter, fallback model, and prominent errors, 07: Two-layer context management (token-threshold session compaction and priority prompt budgeting)

**Status:** ready-for-agent

- [ ] A root Gradle task (`smokeEval`) runs 4–5 fast, offline, deterministic high-signal cases covering happy-path `Landscape Verdict`, prompt-injection refusal, citation-hallucination guardrail fallback, degraded external-source handling, and supporting document RAG grounding, failing the build unless 100% of cases pass
- [ ] A root Gradle task (`fullEval`) runs an expanded offline dataset of roughly 20–30 cases spanning multi-format document retrieval (recall@k / MRR), ambiguous or mixed vendor landscapes, multi-turn human-in-the-loop weight re-ranking, entity-resolution edge cases, partial and full source outages, prompt-injection variants, model fallback under outage, non-retriable error handling, and citation fidelity
- [ ] `fullEval` computes per-dimension scores (verdict accuracy, `Vendor Classification` accuracy, citation fidelity, trajectory conformance, retrieval quality, refusal precision, resilience handling) and an overall weighted score, writing both JSON and Markdown scorecard reports and printing a concise console summary
- [ ] `fullEval` passes as an informational scorecard by default and fails only when an optional minimum-score property is supplied and the overall weighted score falls below it
- [ ] Existing golden and live evaluation suites remain intact and passing
