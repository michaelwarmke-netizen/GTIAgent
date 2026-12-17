# `:core`

Shared domain models, deterministic scoring, citation verification, storage readers, API clients, and observability helpers reused by all other modules.

## Key Packages
- `model/` — Domain enums, vendor evidence DTOs, dossier contracts, tool error payloads, and `AppJson`.
- `clients/` — `HttpTransport`, `CachedHttpClient`, `UsptoClient`, and `UsaSpendingClient` (+ codec/models).
- `cache/` — `ApiCachePort`, `InMemoryApiCache`, and DuckDB-backed `ApiCacheStore` (with `inMemory()` and `purgeExpired()`).
- `storage/` — `SbirSearchPort`, DuckDB `SbirRepository` (hybrid semantic + keyword search), and `DuckDbVectors`.
- `scoring/` — Deterministic `Phase2WindowEvaluator`, `MillRiskScorer`, `VendorClassifier`, `CompletenessEvaluator`, and `LandscapeScorer`.
- `dossier/` — `VerifiedCitationRegistryBuilder`, `CitationVerifier`, `DeterministicFallbackRenderer`, `DossierFormatters`, and `DossierAssembler`.
- `resolution/`, `embedding/`, `config/`, `security/`, `observability/` — Company normalization, Gemini embedding client, `.env` loader, SHA-256 hashing/redaction, and structured JSON audit logging.

## Testing
```bash
./gradlew :core:test
```
