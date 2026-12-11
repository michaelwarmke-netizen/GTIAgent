# Design Gemini responseSchema enforcement for final Dossier output

Type: grilling
Status: resolved
Blocked by: 08, 11

## Question

Grounded in [Design citation verification guardrails and Dossier output contract](./08-design-citation-guardrails-and-dossier-contract.md) and [Research Kotlin ADK MCP client/server, @Tool contracts, and Gemini responseSchema](./11-research-kotlin-adk-mcp-tools-and-response-schema.md):

1. **Final Dossier schema enforcement**: How should Gemini `responseSchema` (via `GenerateContentConfig.responseSchema` in `google-genai`) be enforced on the agent's final `Dossier` output (the Kotlin equivalent of Python Pydantic schema enforcement) while preserving deterministic scoring math and the `CitationVerificationNode` guardrail?
2. **Schema shape & synthesis contract**: Should `SynthesizerAgent` emit a schema-enforced structured `Dossier` (or `DossierSynthesisOutput` containing structured verdict/profiles + cited Markdown sections) directly from Gemini, and how does `DossierAssembler` merge/validate it with deterministic fields?
3. **Intake schema alignment**: Should `IntakeAgent` (`ScopeSpec`) and `HitlFallbackParser` (`ScoringWeights`) also switch from prompt-only JSON to explicit Gemini `responseSchema` enforcement for consistency?

## Answer

### 1. Schema-Enforced Synthesis Projection (`DossierSynthesisOutput`)
- Switch `SynthesizerAgent` from raw Markdown text to ADK `.outputSchema(DossierSynthesisSchema)` (backed by Gemini `GenerateContentConfig.responseSchema`), keeping the schema shallow (`<= 3` nesting levels) and free of arbitrary `Map` / `additionalProperties` fields to avoid `400 INVALID_ARGUMENT` grammar-state rejections.
- `SynthesizerAgent` emits a structured `@Serializable DossierSynthesisOutput`:
  - `executiveSummary: String`
  - `verdictNarrative: String`
  - `vendorDeepDives: List<VendorNarrative>` (each with `vendorId: String` and `citedProfileMarkdown: String`)
  - `caveatsMarkdown: String`
  - `fullMarkdownNarrative: String`

### 2. Verification & Deterministic Assembly
1. `CitationVerificationNode` validates every prose field in `DossierSynthesisOutput` against `VerifiedCitationRegistry` (retaining max 2 correction retries before falling back to `DeterministicFallbackRendererNode`).
2. `DossierAssemblerNode` merges the verified `DossierSynthesisOutput` into the deterministic canonical `Dossier` JSON (`schemaVersion = "1.0"`), guaranteeing both Gemini `responseSchema` enforcement on the final synthesis output and 100% deterministic scores, **Vendor Classifications**, **Landscape Verdict**, and dollar totals that the LLM cannot mutate.

### 3. Intake & HITL Schema Alignment
- Enforce Gemini `responseSchema` (via ADK `.outputSchema(...)`) on **`IntakeAgent`** (`ScopeSpec`) and **`HitlFallbackParser`** (`ScoringWeights`) as well, removing all prompt-only JSON parsing and regex fence-stripping across the entire application.

Recorded in [ADR-0002](../../../docs/adr/0002-response-schema-synthesis-projection.md).
