# Design Cloud Run / Agent Runtime packaging and deployment

Type: grilling
Status: resolved
Blocked by: 01, 06, 12

## Question

Grounded in [Research Google ADK for Kotlin/JVM capabilities and parity](./01-research-kotlin-adk-capabilities.md), [Design Kotlin SBIR ingestion pipeline and DuckDB/vector schema](./06-design-sbir-ingestion-and-storage-pipeline.md), and [Design registered ADK tools, MCP server boundary, and structured error contracts](./12-design-registered-tools-and-mcp-server-architecture.md):

1. **Deployment target**: Should v1 target **Google Cloud Run** (standard glibc-based JVM container running `AdkApiServer`) or **Vertex AI Agent Runtime**, and what concrete deployment artifacts (`Dockerfile`, Cloud Run service manifest / `gcloud run deploy` command) are required to make it deployable out of the box?
2. **Runtime packaging of DuckDB & MCP server**: How should `data/sbir_intel.duckdb` (read-only) and the MCP server process be packaged and wired in the container (e.g., baked image / GCS mount + stdio subprocess vs. sidecar/separate Cloud Run service)?
3. **Configuration, secrets, and health checks**: How are `GEMINI_API_KEY`, `USPTO_API_KEY`, MCP access tokens, `PORT`, memory/CPU sizing, and startup/liveness checks configured for Cloud Run?

## Answer

### 1. Deploy-Ready Packaging Without Mandatory Live Deployment
- v1 is packaged to be **deployable to Google Cloud Run (or any standard container host)** without requiring an actual live Cloud Run deployment during development.
- Full deployment architecture, container layout, Secret Manager bindings, probes, and step-by-step `gcloud` commands are documented in [docs/deployment-cloud-run.md](../../../docs/deployment-cloud-run.md).

### 2. Container & Sidecar Architecture
- **Base image**: glibc-based `eclipse-temurin:21-jre` (Debian — *not* Alpine, per DuckDB's glibc requirement in Ticket 02).
- **Cloud Run multi-container (sidecar) service** (`Dockerfile` + `deploy/cloud-run-service.yaml`):
  - **Ingress container**: `GTIAgent` (`AdkApiServer` on `$PORT`, default `8080`), with pre-built read-only `data/sbir_intel.duckdb` baked into the image (overridable via `GTI_SBIR_DB_PATH` for GCS mounts) and ephemeral `/tmp/api_cache.duckdb`.
  - **Sidecar container**: `gti-patent-mcp-server` on `localhost:8081/mcp` (same image, alternate entrypoint), communicating over real Streamable HTTP + Bearer token on loopback, with a startup probe ensuring the MCP sidecar is healthy before ingress serves traffic.

### 3. Secrets, Sizing & Health Probes
- **Secrets (Google Secret Manager)**: `GEMINI_API_KEY` on the main container only; `USPTO_API_KEY` isolated to the MCP sidecar **only** (never exposed to the main agent container); `GTI_MCP_ACCESS_TOKEN` shared across both.
- **Sizing & timeouts**: Main container `2 vCPU / 2 GiB RAM`, MCP sidecar `1 vCPU / 512 MiB RAM`, request timeout `300s`, `min-instances = 0`, `max-instances = 2`.
- **Health checks**: `/healthz` on `:8080` (verifies `sbir_intel.duckdb` is readable and `gti-patent-mcp-server` is reachable) and `/healthz` on `:8081` for the MCP sidecar.
