# Design citation verification guardrails and Dossier output contract

Type: grilling
Status: resolved
Blocked by: 01, 05, 07

## Question

Grounded in [Research Google ADK for Kotlin/JVM capabilities and parity](./01-research-kotlin-adk-capabilities.md), [Design vendor entity resolution and deterministic scoring model](./05-design-entity-resolution-and-scoring-model.md), and [Design Kotlin ADK workflow topology and HITL re-ranking flow](./07-design-adk-workflow-and-hitl-interaction.md):

1. **Dossier output contract**: What is the exact JSON schema and Markdown layout for the **Dossier** (including the primary **Landscape Verdict**, ranked **Vendor Classifications**, evidence citations, and caveats/warnings)?
2. **Citation verification guardrail**: How does the deterministic guardrail (`afterModelCallback` or equivalent) extract and verify every SBIR contract number, USPTO patent/application number, USASpending Award ID, and dollar figure against tool outputs — and what happens on a violation (hard block + bounded retry vs. strip/flag)?
3. **Graceful degradation**: When USPTO ODP or USASpending v2 times out, rate-limits, or returns zero matches for a vendor, how is partial evidence represented in scoring, **Vendor Classifications**, and the final **Dossier** without hallucinating or crashing?

## Answer

### 1. Dual Markdown + JSON Assembly & Delivery
- **Deterministic JSON + LLM Markdown separation**: `DossierAssemblerNode` deterministically serializes the canonical `@Serializable Dossier` (`schemaVersion = "1.0"`) directly from `ScoredLandscape` and `VerifiedCitationRegistry` so scores, classifications, dollar totals, and federal IDs can never be corrupted by LLM transcription. `SynthesizerAgent` generates *only* the cited Markdown narrative, which is verified and attached as `markdownNarrative`.
- **Delivery channels**:
  - Always persist the canonical `Dossier` JSON in ADK `Session` state under `dossier_json` (consumed by `AdkApiServer`, `AdkDevServer`'s State inspector, and automated evals).
  - Emit the verified Markdown **Dossier** as the final chat message. Keep inline fenced JSON **off by default** (`includeInlineJson: Boolean = false`) to keep the UI readable.

### 2. Canonical `Dossier` JSON Schema (`schemaVersion = "1.0"`) & Markdown Layout
- **Top-level `@Serializable Dossier` fields**:
  - `schemaVersion: String` (`"1.0"`), `generatedAt: String` (ISO-8601 UTC), `capabilityArea: ScopeSpec`
  - `landscapeVerdict: LandscapeVerdict` (`BUILD` | `PARTNER_TEAM` | `BUY_INTEGRATE`), `verdictRationale: String`
  - `appliedWeights: ScoringWeights`, `hitlIterations: Int`
  - `dataCompletenessSummary: DataCompletenessSummary` (`overallStatus`: `COMPLETE` | `PARTIAL` | `DEGRADED`, `usptoStatus`, `usaSpendingStatus`, `affectedVendorCount`, `bannerMessage: String?`)
  - `vendors: List<DossierVendor>` (all scored vendors, up to 25: top 20 SBIR + up to 5 non-SBIR incumbents, sorted by `compositeRankScore` descending; each carries `rank`, `inTopK: Boolean`, `vendorId`, `canonicalName`, `aliases`, `duns`, `uei`, `isNonSbirIncumbent`, `classification`, `classificationRationale`, `compositeRankScore`, `millRiskScore: Int?` (`null` for non-SBIR incumbents) + `millRiskBand`, `subScores`, `phase2Window` + `expiringSoon`, `sbirSummary`, `ipSummary` with `SourceStatus` + `MatchConfidence`, `spendSummary` reporting `sr3St3Obligations` and `postPhase2NonSbirDodObligations` separately + `activeDodIdv` + `SourceStatus` + `MatchConfidence`, `dataCompleteness`, and `citations: List<VerifiedCitation>`)
  - `citationAudit: CitationAudit` (`verificationStatus`: `VERIFIED` | `VERIFIED_AFTER_RETRY` | `FALLBACK_TEMPLATE`, `attempts: Int`, `verifiedIdentifierCount: Int`, `verifiedDollarCount: Int`, `rejectedTokensByAttempt: List<List<String>>`)
  - `markdownNarrative: String`
- **6-Section Markdown Layout**:
  1. **Executive Header & Data Completeness Banner** (banner rendered only when any source degraded or any top-10 vendor is `PARTIAL`/`UNRESOLVED`)
  2. **Landscape Verdict** (`BUILD` / `PARTNER / TEAM` / `BUY / INTEGRATE`, deterministic trigger rationale, applied HITL weights)
  3. **Ranked Vendor Comparison Table** (top 10 vendors)
  4. **Vendor Deep-Dive Profiles** (top 10, with inline citations)
  5. **Additional Screened Vendors** (compact appendix table for ranks 11–25, if present)
  6. **Caveats, Methodology & Verified Citation Appendix** (full citation list grouped by source)

### 3. Deterministic Citation Verification Guardrail & Bounded Retry Loop
- **Verification Scope**: Pure Kotlin `CitationVerifier` validates **both**:
  1. **Federal Identifiers**: Instructs `SynthesizerAgent` to use explicit bracketed tags (`[SBIR:<id>]`, `[USPTO:<number>]`, `[USASpending:<award_id>]`) **and** runs secondary bare-ID regex scanners across all prose (catching unbracketed patent numbers and DoD PIIDs). Normalization is case-insensitive, strips hyphens/spaces/commas, and strips optional `US` prefixes and `A1`/`B1`/`B2` kind-codes on USPTO numbers before matching against `VerifiedCitationRegistry`.
  2. **Dollar Figures**: Scans all `$X`, `$X.XK`, `$X.XM`, `$X.XB` tokens in prose against a deterministic allowlist of exact and standard 1–2 decimal rounded representations derived from `ScoredLandscape` (per-vendor and landscape totals/award amounts) plus fixed policy thresholds (`$1M`, `$5M`).
  3. **User-Prompt Exemptions**: Seeds a `userInputExemptions` allowlist from any solicitation numbers or dollar figures present in the user's original prompt so quoting the user's solicitation does not cause false positives.
- **ADK Graph Wiring & Violation Policy**:
  - `CitationVerifier` runs in a dedicated deterministic `CitationVerificationNode` in the ADK Graph DSL (`SynthesizerAgent` -> `CitationVerificationNode`), while `AfterModelCallback` on `SynthesizerAgent` is reserved for lightweight verification telemetry/logging.
  - On any unverified token, `CitationVerificationNode` rejects the draft and routes via `context.routes` back to `SynthesizerAgent` with a targeted `correctionFeedback` payload (offending tokens + allowed `VerifiedCitationRegistry` subset) for up to **2 retries** (3 total attempts).
  - If attempt 3 still fails verification, route to `DeterministicFallbackRendererNode`, which renders a 100% verified Kotlin Markdown **Dossier** directly from `ScoredLandscape` + `VerifiedCitationRegistry` with a `GUARDRAIL_FALLBACK` notice (`citationAudit.verificationStatus = FALLBACK_TEMPLATE`), then hand off to `DossierAssemblerNode` -> `End`.

### 4. Graceful Degradation & White-Space Edge Cases
- **Four Explicit Per-Source States** (`SourceStatus`) for USPTO and USASpending on every vendor:
  - `VERIFIED_MATCH`: `HTTP 200` with deterministic match(es) (`COMPLETE`).
  - `VERIFIED_ZERO`: `HTTP 200` with confirmed 0 records (`COMPLETE`; renders as `0` / `$0` and applies normal **Mill Risk Score** rules).
  - `AMBIGUOUS_UNRESOLVED`: ambiguous multi-recipient hit (`PARTIAL`/`UNRESOLVED`; non-penalized per Ticket 05; renders as `N/A (Unresolved)` — never `0` or `$0`).
  - `SOURCE_UNAVAILABLE`: timeout, `429`, or `5xx` (`PARTIAL`/`UNRESOLVED`; non-penalized per Ticket 05; renders as `N/A (API Unavailable)` — never `0` or `$0`).
- **Degradation Banner**: Any vendor with `SOURCE_UNAVAILABLE` or `AMBIGUOUS_UNRESOLVED` triggers the top-level **Data Completeness & Degradation Banner** listing affected sources, vendor counts, and the non-penalization caveat.
- **Zero-Vendor (White-Space) Edge Case**: If an in-scope **Capability Area** returns `0` SBIR vendors and `0` non-SBIR incumbents, bypass `HitlReviewNode`, set `Landscape Verdict = BUILD` with a deterministic white-space rationale, and emit a concise **Dossier** listing the exact `ScopeSpec` queries, NAICS, and PSC codes searched (still verified by `CitationVerificationNode`).
