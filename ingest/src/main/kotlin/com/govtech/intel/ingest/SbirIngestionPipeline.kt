/**
 * Orchestrates incremental, idempotent ingestion of SBIR.gov bulk award CSV files
 * into the local DuckDB intelligence database.
 */
package com.govtech.intel.ingest

import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.security.Hashing
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.util.UUID

/**
 * Coordinates CSV validation, embedding reuse, atomic table swap, and orphan pruning.
 * Accepts an injectable [connectionProvider] so tests can run against in-memory DuckDB.
 */
class SbirIngestionPipeline(
    private val embeddingClient: EmbeddingClient? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val connectionProvider: (Path) -> Connection = ::openFileConnection,
    private val closeConnection: Boolean = true,
) {
    /**
     * Ingests the CSV at [options].csvPath into DuckDB. Skips work when both the CSV
     * SHA-256 and embedding configuration match the latest recorded run.
     */
    suspend fun ingest(options: IngestOptions): IngestRunSummary {
        require(Files.isRegularFile(options.csvPath)) { "SBIR CSV not found at ${options.csvPath}" }

        val startedAt = clock.instant()
        val csvSha256 = Hashing.sha256File(options.csvPath)
        val activeModel = if (options.skipEmbeddings || embeddingClient == null) "" else embeddingClient.modelName
        val activeDims = if (options.skipEmbeddings || embeddingClient == null) 0 else embeddingClient.dimensions
        val configFingerprint = options.configFingerprint(activeModel, activeDims)

        val conn = connectionProvider(options.dbPath)
        return try {
            SbirSchema.ensurePersistentTables(conn)
            if (!options.forceRebuild) {
                SbirTableWriter.findLatestMatchingRun(conn, csvSha256, configFingerprint)?.let { return it }
            }

            val parsed = SbirCsvParser.parseAndValidate(options)
            val embedStats = if (options.skipEmbeddings || embeddingClient == null) {
                0 to 0
            } else {
                SbirEmbeddingStage.embedEligibleRows(conn, parsed.rows, options, embeddingClient, clock.instant())
            }

            SbirTableWriter.stageAndSwap(conn, parsed.rows, activeModel.takeIf { it.isNotEmpty() })
            val pruned = SbirTableWriter.pruneOrphanedEmbeddings(conn)

            val summary = IngestRunSummary(
                runId = UUID.randomUUID().toString(),
                csvSha256 = csvSha256,
                totalRows = parsed.rows.size,
                invalidDunsCount = parsed.invalidDunsCount,
                skippedAbstractCount = parsed.skippedAbstractCount,
                embeddedNewCount = embedStats.first,
                embeddedReusedCount = embedStats.second,
                prunedEmbeddingsCount = pruned,
                skippedUnchanged = false,
            )
            SbirTableWriter.recordRun(conn, summary, configFingerprint, startedAt, clock.instant())
            summary
        } finally {
            if (closeConnection) conn.close()
        }
    }

    private companion object {
        fun openFileConnection(dbPath: Path): Connection {
            dbPath.parent?.let { Files.createDirectories(it) }
            return DriverManager.getConnection("jdbc:duckdb:${dbPath.toAbsolutePath()}")
        }
    }
}
