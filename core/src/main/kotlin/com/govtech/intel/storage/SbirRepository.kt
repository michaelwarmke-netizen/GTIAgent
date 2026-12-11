package com.govtech.intel.storage

import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.SbirSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.VerifiedCitation
import kotlinx.serialization.Serializable
import java.io.Closeable
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

@Serializable
data class SbirVendorMatch(
    val vendorKey: String,
    val canonicalName: String,
    val dunsClean: String?,
    val aliases: List<String>,
    val totalSbirAwards: Int,
    val phase1Count: Int,
    val phase2Count: Int,
    val totalSbirDollars: Double,
    val latestPhase2EndDate: String? = null,
    val latestPhase2AwardDate: String? = null,
    val latestPhase2AwardYear: Int? = null,
    val embeddedAwardCount: Int = 0,
    val intraVendorMeanSim: Double? = null,
    val relevanceScore: Double,
    val citations: List<VerifiedCitation>,
) {
    fun toSbirSummary(): SbirSummary = SbirSummary(
        totalSbirAwards = totalSbirAwards,
        phase1Count = phase1Count,
        phase2Count = phase2Count,
        totalSbirDollars = totalSbirDollars,
        latestPhase2EndDate = latestPhase2EndDate,
        latestPhase2AwardDate = latestPhase2AwardDate,
        latestPhase2AwardYear = latestPhase2AwardYear,
        embeddedAwardCount = embeddedAwardCount,
        intraVendorMeanSim = intraVendorMeanSim,
    )
}

fun interface SbirSearchPort {
    fun searchVendors(scope: ScopeSpec, queryEmbedding: FloatArray?, limit: Int): List<SbirVendorMatch>
}

class SbirRepository(dbPath: Path) : SbirSearchPort, Closeable {
    private val connection: Connection

    init {
        val props = Properties().apply {
            setProperty("duckdb.read_only", "true")
        }
        connection = DriverManager.getConnection("jdbc:duckdb:${dbPath.toAbsolutePath()}", props)
    }

    override fun searchVendors(scope: ScopeSpec, queryEmbedding: FloatArray?, limit: Int): List<SbirVendorMatch> {
        val candidateScores = linkedMapOf<String, Double>()

        if (queryEmbedding != null) {
            collectSemanticCandidates(queryEmbedding, limit * 5).forEach { (vendorKey, sim) ->
                val current = candidateScores[vendorKey] ?: 0.0
                if (sim > current) candidateScores[vendorKey] = sim
            }
        }

        collectKeywordCandidates(scope.keywords, limit * 5).forEach { (vendorKey, kwScore) ->
            val current = candidateScores[vendorKey] ?: 0.0
            candidateScores[vendorKey] = current + kwScore * 0.25
        }

        val topVendorKeys = candidateScores.entries
            .sortedByDescending { it.value }
            .take(limit)

        return topVendorKeys.mapNotNull { (vendorKey, score) ->
            loadVendorMatch(vendorKey, score)
        }
    }

    private fun collectSemanticCandidates(queryEmbedding: FloatArray, awardLimit: Int): List<Pair<String, Double>> {
        val sql = """
            SELECT a.vendor_key,
                   MAX(1.0 - array_cosine_distance(e.embedding, ?::FLOAT[${queryEmbedding.size}])) AS max_sim
            FROM sbir_award_embeddings e
            JOIN sbir_awards a ON a.award_key = e.award_key
            GROUP BY a.vendor_key
            ORDER BY max_sim DESC
            LIMIT ?
        """.trimIndent()

        val boxed = Array(queryEmbedding.size) { idx -> queryEmbedding[idx] }
        val results = mutableListOf<Pair<String, Double>>()
        connection.prepareStatement(sql).use { stmt ->
            val sqlArray = connection.createArrayOf("FLOAT", boxed)
            try {
                stmt.setObject(1, sqlArray)
                stmt.setInt(2, awardLimit)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        results.add(rs.getString(1) to rs.getDouble(2))
                    }
                }
            } finally {
                sqlArray.free()
            }
        }
        return results
    }

    private fun collectKeywordCandidates(keywords: List<String>, limit: Int): List<Pair<String, Double>> {
        val cleaned = keywords.map { it.trim().lowercase() }.filter { it.length >= 2 }.distinct().take(10)
        if (cleaned.isEmpty()) return emptyList()

        val matchExpr = cleaned.joinToString(" + ") {
            "(CASE WHEN lower(coalesce(award_title, '') || ' ' || coalesce(abstract, '')) LIKE ? THEN 1 ELSE 0 END)"
        }
        val sql = """
            SELECT vendor_key, MAX($matchExpr) AS kw_hits
            FROM sbir_awards
            GROUP BY vendor_key
            HAVING kw_hits > 0
            ORDER BY kw_hits DESC
            LIMIT ?
        """.trimIndent()

        val results = mutableListOf<Pair<String, Double>>()
        connection.prepareStatement(sql).use { stmt ->
            cleaned.forEachIndexed { idx, kw ->
                stmt.setString(idx + 1, "%$kw%")
            }
            stmt.setInt(cleaned.size + 1, limit)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val ratio = rs.getDouble(2) / cleaned.size.toDouble()
                    results.add(rs.getString(1) to ratio)
                }
            }
        }
        return results
    }

    private fun loadVendorMatch(vendorKey: String, relevanceScore: Double): SbirVendorMatch? {
        val sql = """
            SELECT vendor_key, canonical_name, duns_clean, aliases_csv,
                   total_sbir_awards, phase1_count, phase2_count, total_sbir_dollars,
                   latest_phase2_end_date, latest_phase2_award_date, latest_phase2_award_year,
                   embedded_award_count, intra_vendor_mean_sim
            FROM vendor_entities
            WHERE vendor_key = ?
        """.trimIndent()

        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, vendorKey)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val aliasesCsv = rs.getString("aliases_csv").orEmpty()
                val aliases = aliasesCsv.split("|").map { it.trim() }.filter { it.isNotEmpty() }
                val meanSimObj = rs.getObject("intra_vendor_mean_sim")
                val latestYearObj = rs.getObject("latest_phase2_award_year")
                return SbirVendorMatch(
                    vendorKey = rs.getString("vendor_key"),
                    canonicalName = rs.getString("canonical_name"),
                    dunsClean = rs.getString("duns_clean"),
                    aliases = aliases,
                    totalSbirAwards = rs.getInt("total_sbir_awards"),
                    phase1Count = rs.getInt("phase1_count"),
                    phase2Count = rs.getInt("phase2_count"),
                    totalSbirDollars = rs.getDouble("total_sbir_dollars"),
                    latestPhase2EndDate = rs.getDate("latest_phase2_end_date")?.toLocalDate()?.toString(),
                    latestPhase2AwardDate = rs.getDate("latest_phase2_award_date")?.toLocalDate()?.toString(),
                    latestPhase2AwardYear = (latestYearObj as? Number)?.toInt(),
                    embeddedAwardCount = rs.getInt("embedded_award_count"),
                    intraVendorMeanSim = (meanSimObj as? Number)?.toDouble(),
                    relevanceScore = relevanceScore,
                    citations = loadVendorCitations(vendorKey),
                )
            }
        }
    }

    private fun loadVendorCitations(vendorKey: String): List<VerifiedCitation> {
        val sql = """
            SELECT contract, agency_tracking_number, award_title, award_amount_usd
            FROM sbir_awards
            WHERE vendor_key = ?
            ORDER BY award_year DESC
            LIMIT 25
        """.trimIndent()

        val citations = mutableListOf<VerifiedCitation>()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, vendorKey)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getString("contract")?.takeIf { it.isNotBlank() }
                        ?: rs.getString("agency_tracking_number")?.takeIf { it.isNotBlank() }
                        ?: continue
                    citations.add(
                        VerifiedCitation(
                            source = CitationSource.SBIR,
                            identifier = id,
                            label = rs.getString("award_title").orEmpty(),
                            amountUsd = rs.getDouble("award_amount_usd"),
                        ),
                    )
                }
            }
        }
        return citations
    }

    override fun close() {
        connection.close()
    }
}
