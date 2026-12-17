/**
 * DuckDB bulk-loading, vendor aggregation, atomic table swap, orphan-embedding
 * pruning, and ingestion-run audit persistence.
 */
package com.govtech.intel.ingest

import org.duckdb.DuckDBConnection
import java.sql.Connection
import java.sql.Date
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant

internal object SbirTableWriter {
    fun stageAndSwap(conn: Connection, rows: List<ParsedAwardRow>, embeddingModel: String?) {
        SbirSchema.recreateAwardsStaging(conn)
        appendAwards(conn, rows)
        val embeddingsByVendor = SbirEmbeddingStage.loadVendorEmbeddingsCapped(conn, embeddingModel)
        stageVendorEntities(conn, rows, embeddingsByVendor)

        conn.autoCommit = false
        try {
            conn.createStatement().use { stmt ->
                stmt.execute("DROP TABLE IF EXISTS sbir_awards")
                stmt.execute("ALTER TABLE sbir_awards_staging RENAME TO sbir_awards")
                stmt.execute("DROP TABLE IF EXISTS vendor_entities")
                stmt.execute("ALTER TABLE vendor_entities_staging RENAME TO vendor_entities")
            }
            conn.commit()
        } catch (ex: Exception) {
            conn.rollback()
            throw ex
        } finally {
            conn.autoCommit = true
        }
    }

    fun pruneOrphanedEmbeddings(conn: Connection): Int {
        val sql = "DELETE FROM sbir_award_embeddings WHERE award_key NOT IN (SELECT award_key FROM sbir_awards)"
        return conn.createStatement().use { it.executeUpdate(sql) }
    }

    fun findLatestMatchingRun(conn: Connection, csvSha256: String, configFingerprint: String): IngestRunSummary? {
        if (!SbirSchema.tablesExist(conn, "sbir_awards", "vendor_entities")) return null
        val sql = """
            SELECT run_id, total_rows, invalid_duns_count, skipped_abstract_count,
                   embedded_new_count, embedded_reused_count, csv_sha256, config_fingerprint
            FROM ingestion_runs
            ORDER BY completed_at DESC
            LIMIT 1
        """.trimIndent()
        return conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                if (!rs.next()) return null
                if (rs.getString("csv_sha256") != csvSha256) return null
                if (rs.getString("config_fingerprint") != configFingerprint) return null
                IngestRunSummary(
                    runId = rs.getString("run_id"),
                    csvSha256 = csvSha256,
                    totalRows = rs.getInt("total_rows"),
                    invalidDunsCount = rs.getInt("invalid_duns_count"),
                    skippedAbstractCount = rs.getInt("skipped_abstract_count"),
                    embeddedNewCount = 0,
                    embeddedReusedCount = rs.getInt("embedded_new_count") + rs.getInt("embedded_reused_count"),
                    prunedEmbeddingsCount = 0,
                    skippedUnchanged = true,
                )
            }
        }
    }

    fun recordRun(
        conn: Connection,
        summary: IngestRunSummary,
        configFingerprint: String,
        startedAt: Instant,
        completedAt: Instant,
    ) {
        val sql = "INSERT INTO ingestion_runs VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, summary.runId)
            stmt.setString(2, summary.csvSha256)
            stmt.setString(3, configFingerprint)
            stmt.setInt(4, summary.totalRows)
            stmt.setInt(5, summary.invalidDunsCount)
            stmt.setInt(6, summary.skippedAbstractCount)
            stmt.setInt(7, summary.embeddedNewCount)
            stmt.setInt(8, summary.embeddedReusedCount)
            stmt.setInt(9, summary.prunedEmbeddingsCount)
            stmt.setTimestamp(10, Timestamp.from(startedAt))
            stmt.setTimestamp(11, Timestamp.from(completedAt))
            stmt.executeUpdate()
        }
    }

    private fun appendAwards(conn: Connection, rows: List<ParsedAwardRow>) {
        val duckConn = conn.unwrap(DuckDBConnection::class.java)
        duckConn.createAppender("main", "sbir_awards_staging").use { appender ->
            for (row in rows) {
                appender.beginRow()
                appender.append(row.awardKey)
                appender.append(row.awardAmountUsd)
                appender.append(row.proposalAwardDate)
                appender.append(row.contractEndDate)
                appender.append(row.awardYear)
                appender.append(row.phase)
                appender.append(row.program)
                appender.append(row.agency)
                appender.append(row.branch)
                appender.append(row.contract)
                appender.append(row.agencyTrackingNumber)
                appender.append(row.dunsClean)
                appender.append(row.companyRaw)
                appender.append(row.normalizedCompanyName)
                appender.append(row.dbaAlias)
                appender.append(row.awardTitle)
                appender.append(row.abstractText)
                appender.append(row.vendorKey)
                appender.endRow()
            }
        }
    }

    private fun stageVendorEntities(
        conn: Connection,
        rows: List<ParsedAwardRow>,
        embeddingsByVendor: Map<String, List<FloatArray>>,
    ) {
        SbirSchema.recreateVendorEntitiesStaging(conn)
        val insertSql = "INSERT INTO vendor_entities_staging VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        conn.prepareStatement(insertSql).use { stmt ->
            for ((vendorKey, vendorRows) in rows.groupBy { it.vendorKey }) {
                val phase2Rows = vendorRows.filter { it.phase.equals("Phase II", ignoreCase = true) }
                val aliases = vendorRows.flatMap { listOfNotNull(it.normalizedCompanyName, it.dbaAlias) }.distinct()
                val vectors = embeddingsByVendor[vendorKey].orEmpty()
                val meanSim = SbirEmbeddingStage.computeMeanPairwiseCosine(vectors)

                stmt.setString(1, vendorKey)
                stmt.setString(2, vendorRows.maxBy { it.awardYear }.companyRaw)
                stmt.setString(3, vendorRows.firstNotNullOfOrNull { it.dunsClean })
                stmt.setString(4, aliases.joinToString("|"))
                stmt.setInt(5, vendorRows.size)
                stmt.setInt(6, vendorRows.count { it.phase.equals("Phase I", ignoreCase = true) })
                stmt.setInt(7, phase2Rows.size)
                stmt.setDouble(8, vendorRows.sumOf { it.awardAmountUsd })
                phase2Rows.mapNotNull { it.contractEndDate }.maxOrNull()?.let { stmt.setDate(9, Date.valueOf(it)) } ?: stmt.setNull(9, Types.DATE)
                phase2Rows.mapNotNull { it.proposalAwardDate }.maxOrNull()?.let { stmt.setDate(10, Date.valueOf(it)) } ?: stmt.setNull(10, Types.DATE)
                phase2Rows.maxOfOrNull { it.awardYear }?.let { stmt.setInt(11, it) } ?: stmt.setNull(11, Types.INTEGER)
                stmt.setInt(12, vectors.size)
                meanSim?.let { stmt.setDouble(13, it) } ?: stmt.setNull(13, Types.DOUBLE)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }
}
