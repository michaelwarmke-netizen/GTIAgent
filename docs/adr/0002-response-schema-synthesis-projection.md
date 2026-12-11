# Enforce Gemini responseSchema on a Shallow DossierSynthesisOutput Projection

We enforce Gemini `responseSchema` (via ADK `.outputSchema(...)`) on `SynthesizerAgent` using a shallow (`<= 3`-level, map-free) `DossierSynthesisOutput` projection rather than having Gemini emit the full canonical `Dossier` JSON directly. `CitationVerificationNode` validates every prose field in `DossierSynthesisOutput` against `VerifiedCitationRegistry`, and `DossierAssemblerNode` deterministically merges the verified narrative into the canonical `Dossier` (`schemaVersion = "1.0"`).

This satisfies strict structured-output enforcement on every LLM call (`IntakeAgent`, `HitlFallbackParser`, and `SynthesizerAgent`) while guaranteeing that the language model can never alter deterministic **Mill Risk Scores**, **Vendor Classifications**, **Landscape Verdicts**, or federal obligation totals—and avoids Gemini `400 INVALID_ARGUMENT` grammar-state rejections caused by deeply nested schemas or `additionalProperties` maps.

## Considered Options

- **Emit the full `Dossier` JSON directly from Gemini via `responseSchema`**: Rejected because the canonical `Dossier` contains deep nested structures and numeric fields that must remain 100% deterministic; overwriting numeric fields post-hoc adds drift risk and risks hitting Gemini's grammar-state complexity limits.
- **Keep `SynthesizerAgent` on free-form Markdown text**: Rejected because it leaves the final synthesis output without Gemini `responseSchema` enforcement.

## Consequences

- `DossierAssemblerNode` remains the single source of truth for all numeric scores, classifications, and verified federal identifiers in `dossier_json`.
- If `SynthesizerAgent` fails citation verification after 2 retries, `DeterministicFallbackRendererNode` can still populate the same `Dossier` contract cleanly without any schema mismatch.
