# Multi-stage glibc-based OCI image packaging both GTIAgent (:agent) and
# gti-patent-mcp-server (:mcp-server) for Google Cloud Run multi-container sidecar deployment.
# Uses Debian-based eclipse-temurin (NOT Alpine) because DuckDB's native JDBC driver requires glibc.

FROM eclipse-temurin:21-jdk AS builder
WORKDIR /src

COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY core ./core
COPY ingest ./ingest
COPY mcp-server ./mcp-server
COPY agent ./agent

RUN chmod +x ./gradlew \
    && ./gradlew :agent:installDist :mcp-server:installDist --no-daemon

FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app

# Create non-root runtime user
RUN groupadd --system gti && useradd --system --gid gti --create-home gti \
    && mkdir -p /app/data /tmp \
    && chown -R gti:gti /app

COPY --from=builder --chown=gti:gti /src/agent/build/install/agent /app/agent
COPY --from=builder --chown=gti:gti /src/mcp-server/build/install/mcp-server /app/mcp-server

# Optional: bake pre-built read-only SBIR DuckDB database into image (or mount via GCS and set GTI_SBIR_DB_PATH).
# Including data/.gitkeep ensures COPY succeeds in clean checkouts where sbir_intel.duckdb is absent.
COPY --chown=gti:gti data/.gitkeep data/sbir_intel.duckdb* /app/data/

USER gti

ENV PORT=8080 \
    GTI_SBIR_DB_PATH=/app/data/sbir_intel.duckdb \
    GTI_API_CACHE_DB_PATH=/tmp/api_cache.duckdb \
    GTI_MCP_SERVER_URL=http://127.0.0.1:8081/mcp \
    GTI_MCP_PORT=8081 \
    GTI_MCP_HOST=127.0.0.1

EXPOSE 8080 8081

# Default entrypoint runs GTIAgent headless API server; override command in Cloud Run sidecar
# to ["/app/mcp-server/bin/mcp-server"] for gti-patent-mcp-server.
ENTRYPOINT ["/app/agent/bin/agent"]
CMD ["--api"]
