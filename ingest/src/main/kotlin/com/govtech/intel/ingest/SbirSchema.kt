/**
 * DuckDB DDL definitions for persistent ingestion tables (model-partitioned
 * embeddings and run history) and atomic-swap staging tables.
 */
package com.govtech.intel.ingest

import java.sql.Connection

internal object SbirSchema {
    fun ensurePersistentTables(conn: Connection) {
        recreateIfMissingColumn(conn, "sbir_award_embeddings", "dimensions")
        recreateIfMissingColumn(conn, "ingestion_runs", "config_fingerprint")

        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS sbir_award_embeddings (
                    award_key VARCHAR NOT NULL,
                    embedding_model VARCHAR NOT NULL,
                    dimensions INT NOT NULL,
                    content_hash VARCHAR NOT NULL,
                    embedding FLOAT[] NOT NULL,
                    embedded_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (award_key, embedding_model, dimensions)
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS ingestion_runs (
                    run_id VARCHAR PRIMARY KEY,
                    csv_sha256 VARCHAR NOT NULL,
                    config_fingerprint VARCHAR NOT NULL,
                    total_rows INT NOT NULL,
                    invalid_duns_count INT NOT NULL,
                    skipped_abstract_count INT NOT NULL,
                    embedded_new_count INT NOT NULL,
                    embedded_reused_count INT NOT NULL,
                    pruned_embeddings_count INT NOT NULL,
                    started_at TIMESTAMP NOT NULL,
                    completed_at TIMESTAMP NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    fun recreateAwardsStaging(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute("DROP TABLE IF EXISTS sbir_awards_staging")
            stmt.execute(
                """
                CREATE TABLE sbir_awards_staging (
                    award_key VARCHAR PRIMARY KEY,
                    award_amount_usd DOUBLE,
                    proposal_award_date DATE,
                    contract_end_date DATE,
                    award_year INT,
                    phase VARCHAR,
                    program VARCHAR,
                    agency VARCHAR,
                    branch VARCHAR,
                    contract VARCHAR,
                    agency_tracking_number VARCHAR,
                    duns_clean VARCHAR,
                    company_raw VARCHAR,
                    normalized_company_name VARCHAR,
                    dba_alias VARCHAR,
                    award_title VARCHAR,
                    abstract VARCHAR,
                    vendor_key VARCHAR
                )
                """.trimIndent(),
            )
        }
    }

    fun recreateVendorEntitiesStaging(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute("DROP TABLE IF EXISTS vendor_entities_staging")
            stmt.execute(
                """
                CREATE TABLE vendor_entities_staging (
                    vendor_key VARCHAR PRIMARY KEY,
                    canonical_name VARCHAR,
                    duns_clean VARCHAR,
                    aliases_csv VARCHAR,
                    total_sbir_awards INT,
                    phase1_count INT,
                    phase2_count INT,
                    total_sbir_dollars DOUBLE,
                    latest_phase2_end_date DATE,
                    latest_phase2_award_date DATE,
                    latest_phase2_award_year INT,
                    embedded_award_count INT,
                    intra_vendor_mean_sim DOUBLE
                )
                """.trimIndent(),
            )
        }
    }

    fun tablesExist(conn: Connection, vararg names: String): Boolean {
        val sql = "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'main' AND table_name = ?"
        return names.all { name ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, name)
                stmt.executeQuery().use { rs -> rs.next() && rs.getInt(1) > 0 }
            }
        }
    }

    private fun recreateIfMissingColumn(conn: Connection, tableName: String, columnName: String) {
        if (!tablesExist(conn, tableName)) return
        val sql = "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = 'main' AND table_name = ? AND column_name = ?"
        val hasColumn = conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, tableName)
            stmt.setString(2, columnName)
            stmt.executeQuery().use { rs -> rs.next() && rs.getInt(1) > 0 }
        }
        if (!hasColumn) {
            conn.createStatement().use { it.execute("DROP TABLE $tableName") }
        }
    }
}
