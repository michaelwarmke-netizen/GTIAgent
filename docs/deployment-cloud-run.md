# Deploying GTIAgent to Google Cloud Run

**GTIAgent** is packaged so it can be deployed to Google Cloud Run (or any standard Linux container host) without code changes. You do **not** need to run a live Cloud Run deployment to develop, test, or evaluate the agent locally—this guide documents the exact container layout, configuration, and commands to deploy it whenever you are ready.

## 1. Container Architecture (Multi-Container Sidecar)

GTIAgent runs as a two-container Cloud Run service built from a single glibc-based Debian JVM image (`eclipse-temurin:21-jre`). Alpine Linux is intentionally avoided because DuckDB's native JDBC driver requires `glibc`.

| Container | Role | Port | Responsibilities |
| :--- | :--- | :--- | :--- |
| **`gti-agent`** (ingress) | Main Agent API (`AdkApiServer`) | `8080` (`$PORT`) | Runs the Kotlin ADK workflow, queries read-only `sbir_intel.duckdb`, calls USASpending v2, and calls the patent MCP sidecar over `localhost:8081/mcp`. |
| **`gti-patent-mcp-server`** (sidecar) | Patent Lookup MCP Server | `8081` (loopback only) | Runs the Kotlin Model Context Protocol (MCP) server over Streamable HTTP (`/mcp`), owns `USPTO_API_KEY`, enforces `concurrency = 1` rate limiting against the U.S. Patent and Trademark Office (USPTO) API, and validates Bearer tokens. |

### Data & Storage Layout
- **Federal R&D grant database (`data/sbir_intel.duckdb`)**: Pre-built offline by the `:ingest` CLI and baked into the container image in read-only mode (`duckdb.read_only=true`). For larger or frequently refreshed datasets, override `GTI_SBIR_DB_PATH` to point at a Cloud Storage (GCS) volume mount.
- **API response cache (`/tmp/api_cache.duckdb`)**: Stored in Cloud Run's ephemeral in-memory `/tmp` filesystem because v1 containers are stateless.

## 2. Secrets & Environment Variables

Store credentials in **Google Secret Manager** and bind them per container so the main agent container never has direct access to `USPTO_API_KEY`:

| Variable | Bound Container(s) | Source | Purpose |
| :--- | :--- | :--- | :--- |
| `GEMINI_API_KEY` | `gti-agent` only | Secret Manager | Authenticates Gemini model and embedding requests. |
| `USPTO_API_KEY` | `gti-patent-mcp-server` only | Secret Manager | Authenticates USPTO Open Data Portal (ODP) patent lookups. |
| `GTI_MCP_ACCESS_TOKEN` | Both containers | Secret Manager | Shared Bearer token authenticating `gti-adk-mcp-client` to `gti-patent-mcp-server`. |
| `GTI_MCP_SERVER_URL` | `gti-agent` | Plain env (`http://127.0.0.1:8081/mcp`) | Loopback URL for the MCP sidecar. |
| `GTI_SBIR_DB_PATH` | `gti-agent` | Plain env (`/app/data/sbir_intel.duckdb`) | Path to the read-only DuckDB file. |
| `GTI_INTAKE_MODEL` / `GTI_SYNTH_MODEL` | `gti-agent` | Plain env (`gemini-3.5-flash-lite`) | Configurable Gemini model IDs. |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `gti-agent` (optional) | Plain env | Enables OpenTelemetry trace export if configured. |

## 3. Resource Sizing & Health Probes

Recommended Cloud Run service defaults (`deploy/cloud-run-service.yaml`):

- **`gti-agent` container**: `2 vCPU`, `2 GiB RAM` (sized for the JVM plus in-memory 768-dimension cosine similarity scans).
- **`gti-patent-mcp-server` sidecar**: `1 vCPU`, `512 MiB RAM`.
- **Scaling & timeouts**: `min-instances: 0` (scales to zero when idle), `max-instances: 2`, request timeout `300s` (covers parallel enrichment, human-in-the-loop weight review, and synthesis).
- **Startup & liveness probes**:
  - `gti-patent-mcp-server`: `GET http://127.0.0.1:8081/healthz` (must pass before `gti-agent` receives traffic via Cloud Run `dependsOn`).
  - `gti-agent`: `GET http://127.0.0.1:8080/healthz` (verifies `sbir_intel.duckdb` is readable and `gti-patent-mcp-server` is reachable).

## 4. Step-by-Step Deployment Procedure

When you are ready to deploy to a Google Cloud project:

1. **Build the offline SBIR database locally** (if not already generated):
   ```bash
   ./gradlew :ingest:run --args="--csv data/raw/award_data.csv --out data/sbir_intel.duckdb"
   ```

2. **Build and push the container image to Artifact Registry**:
   ```bash
   export PROJECT_ID="your-gcp-project-id"
   export REGION="us-central1"
   export IMAGE="${REGION}-docker.pkg.dev/${PROJECT_ID}/gti-agent/gti-agent:v1"

   docker build -t "${IMAGE}" .
   docker push "${IMAGE}"
   ```

3. **Create the three secrets in Google Secret Manager** (one-time setup):
   ```bash
   printf '%s' "${GEMINI_API_KEY}" | gcloud secrets create gti-gemini-api-key --data-file=-
   printf '%s' "${USPTO_API_KEY}" | gcloud secrets create gti-uspto-api-key --data-file=-
   printf '%s' "${GTI_MCP_ACCESS_TOKEN}" | gcloud secrets create gti-mcp-access-token --data-file=-
   ```

4. **Deploy the multi-container service**:
   ```bash
   gcloud run services replace deploy/cloud-run-service.yaml \
     --region="${REGION}" \
     --project="${PROJECT_ID}"
   ```

5. **Verify the deployment**:
   ```bash
   SERVICE_URL="$(gcloud run services describe gti-agent --region="${REGION}" --format='value(status.url)')"
   curl -fsS "${SERVICE_URL}/healthz"
   ```

## 5. Running on Another Container Host

Because `Dockerfile` packages both entrypoints (`gti-agent` and `gti-patent-mcp-server`) into a standard OCI image, you can deploy the exact same two-container topology on Docker Compose, Kubernetes, or AWS ECS by running `gti-patent-mcp-server` on port `8081` alongside `gti-agent` on port `8080` and passing the environment variables listed in Section 2.
