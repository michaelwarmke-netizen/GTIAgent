/**
 * Local KSP-registered Google ADK tools for federal R&D grant search,
 * government spending lookups, and deterministic landscape scoring.
 */
package com.govtech.intel.agent

import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import com.govtech.intel.model.VendorEvidence
import com.govtech.intel.resolution.CompanyNameNormalizer
import com.govtech.intel.scoring.LandscapeScorer
import com.govtech.intel.security.SecretRedactor
import com.govtech.intel.storage.DocumentSearchPort
import com.govtech.intel.storage.SbirSearchPort
import com.govtech.intel.storage.SbirVendorMatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import java.time.LocalDate

/**
 * Exposes deterministic local tools wired into the ADK workflow graph via KSP codegen.
 */
class GovTechLocalTools(
    private val sbirSearch: SbirSearchPort,
    private val embeddingClient: EmbeddingClient?,
    private val usaSpendingLookup: UsaSpendingLookupPort,
    private val documentSearch: DocumentSearchPort = DocumentSearchPort { _, _, _, _ -> emptyList() },
    private val documentStrategyOverrides: Map<String, String> = emptyMap(),
    private val today: LocalDate = LocalDate.now(),
    private val knownSecrets: Collection<String> = emptyList(),
) {
    /**
     * Searches the read-only local federal R&D grant database (SBIR/STTR) using hybrid semantic and keyword matching.
     */
    @Tool(name = TOOL_SEARCH_SBIR)
    suspend fun searchSbirAwards(
        @Param("Serialized ScopeSpec JSON for the target Capability Area.") scopeJson: String,
        @Param("Maximum number of distinct SBIR vendors to return.") limit: Int? = null,
    ): Map<String, Any?> {
        val scope = decodeOrNull<ScopeSpec>(scopeJson) ?: return invalidInputError("Invalid ScopeSpec JSON provided to $TOOL_SEARCH_SBIR.")
        val boundedLimit = (limit ?: 20).coerceIn(1, 50)
        return runCatching {
            val matches = sbirSearch.searchVendors(scope, embedQuery(scope), limit = boundedLimit)
            mapOf("status" to "OK", "vendorCount" to matches.size, "result" to AppJson.withDefaults.encodeToString(SbirIntel(matches)))
        }.onFailure { if (it is CancellationException) throw it }.getOrElse { error ->
            upstreamError(error.message ?: "Local SBIR DuckDB search failed.", retryable = false)
        }
    }

    /**
     * Searches indexed local supporting documents using hybrid semantic and keyword matching
     * over a single active chunking strategy partition per document type.
     */
    @Tool(name = TOOL_SEARCH_DOCUMENTS)
    suspend fun searchDocuments(
        @Param("Serialized ScopeSpec JSON for the target Capability Area.") scopeJson: String,
        @Param("Maximum number of document chunks to return.") limit: Int? = null,
    ): Map<String, Any?> {
        val scope = decodeOrNull<ScopeSpec>(scopeJson) ?: return invalidInputError("Invalid ScopeSpec JSON provided to $TOOL_SEARCH_DOCUMENTS.")
        val boundedLimit = (limit ?: 8).coerceIn(1, 25)
        return runCatching {
            val matches = documentSearch.searchDocuments(scope, embedQuery(scope), boundedLimit, documentStrategyOverrides)
            mapOf("status" to "OK", "chunkCount" to matches.size, "result" to AppJson.withDefaults.encodeToString(DocumentIntel(matches)))
        }.onFailure { if (it is CancellationException) throw it }.getOrElse { error ->
            upstreamError(error.message ?: "Local supporting document search failed.", retryable = false)
        }
    }

    /**
     * Queries USASpending v2 for production contracts, active DoD contract vehicles (IDVs), and top non-SBIR incumbents.
     */
    @Tool(name = TOOL_LOOKUP_USASPENDING)
    suspend fun lookupUsaSpendingAwards(
        @Param("Serialized ScopeSpec JSON used to discover non-SBIR incumbents.") scopeJson: String,
        @Param("Serialized SbirIntel JSON containing SBIR vendors to enrich.") sbirIntelJson: String,
        @Param("Maximum number of non-SBIR DoD incumbents to discover.") incumbentLimit: Int? = null,
    ): Map<String, Any?> {
        val scope = decodeOrNull<ScopeSpec>(scopeJson)
            ?: return invalidInputError("Invalid ScopeSpec JSON provided to $TOOL_LOOKUP_USASPENDING.")
        val sbirIntel = decodeOrNull<SbirIntel>(sbirIntelJson)
            ?: return invalidInputError("Invalid SbirIntel JSON provided to $TOOL_LOOKUP_USASPENDING.")
        val resolvedLimit = (incumbentLimit ?: 5).coerceIn(1, 10)

        return runCatching {
            val spendIntel = fetchSpendIntel(scope, sbirIntel.vendors, resolvedLimit)
            mapOf(
                "status" to "OK",
                "enrichedVendorCount" to spendIntel.byVendorKey.size,
                "incumbentCount" to spendIntel.nonSbirIncumbents.size,
                "result" to AppJson.withDefaults.encodeToString(spendIntel),
            )
        }.onFailure { if (it is CancellationException) throw it }.getOrElse { error ->
            upstreamError(error.message ?: "USASpending lookup failed.", retryable = true)
        }
    }

    /**
     * Deterministically computes Mill Risk Score, Phase II Window, Vendor Classifications, and Landscape Verdict.
     */
    @Tool(name = TOOL_SCORE_LANDSCAPE)
    fun scoreGovtechLandscape(
        @Param("Serialized List<VendorEvidence> JSON joined across all datasets.") evidencesJson: String,
        @Param("Serialized ScoringWeights JSON controlling ranking priority.") weightsJson: String,
        @Param("Number of human-in-the-loop weight review iterations completed.") hitlIterations: Int? = null,
    ): Map<String, Any?> {
        val evidences = decodeOrNull<List<VendorEvidence>>(evidencesJson)
            ?: return invalidInputError("Invalid VendorEvidence list provided to $TOOL_SCORE_LANDSCAPE.")
        val weights = decodeOrNull<ScoringWeights>(weightsJson)
            ?: return invalidInputError("Invalid ScoringWeights JSON provided to $TOOL_SCORE_LANDSCAPE.")

        val landscape = LandscapeScorer.score(evidences, weights, today, hitlIterations = hitlIterations ?: 0)
        return mapOf(
            "status" to "OK",
            "verdict" to landscape.landscapeVerdict.name,
            "vendorCount" to landscape.vendors.size,
            "result" to AppJson.withDefaults.encodeToString(landscape),
        )
    }

    private suspend fun fetchSpendIntel(
        scope: ScopeSpec,
        vendors: List<SbirVendorMatch>,
        incumbentLimit: Int,
    ): SpendIntel = coroutineScope {
        val normalizedByKey = vendors.associate { it.vendorKey to CompanyNameNormalizer.normalize(it.canonicalName) }
        val sbirNames = normalizedByKey.values.map { it.legalName }.toSet()

        val vendorJobs = vendors.map { vendor ->
            async { vendor.vendorKey to lookupSingleVendor(vendor, normalizedByKey.getValue(vendor.vendorKey)) }
        }
        val incumbentsJob = async {
            runCatching { usaSpendingLookup.searchNonSbirIncumbents(scope, sbirNames, limit = incumbentLimit) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrElse { emptyList<NonSbirIncumbent>() }
        }

        val byVendorKey = linkedMapOf<String, UsaSpendingLookupResult>()
        vendorJobs.awaitAll().forEach { (key, value) -> byVendorKey[key] = value }
        SpendIntel(byVendorKey = byVendorKey, nonSbirIncumbents = incumbentsJob.await())
    }

    private suspend fun lookupSingleVendor(
        vendor: SbirVendorMatch,
        normalized: com.govtech.intel.resolution.NormalizedCompanyName,
    ): UsaSpendingLookupResult = runCatching {
        usaSpendingLookup.lookupVendor(
            dunsClean = vendor.dunsClean,
            normalizedName = normalized.legalName,
            dbaAlias = normalized.dbaAlias,
            knownSbirContracts = vendor.citations.map { it.identifier }.toSet(),
        )
    }.onFailure { if (it is CancellationException) throw it }.getOrElse { UsaSpendingLookupResult.unavailable() }

    private suspend fun embedQuery(scope: ScopeSpec): FloatArray? {
        val client = embeddingClient ?: return null
        return try {
            client.embedBatch(listOf(scope.semanticQuery.ifBlank { scope.capabilityAreaSummary }), EmbeddingTaskType.RETRIEVAL_QUERY).firstOrNull()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            logger.warn("Query embedding failed; degrading to keyword-only search: {}", SecretRedactor.sanitizeSummary(ex.message ?: ex.javaClass.simpleName, knownSecrets))
            null
        }
    }

    private inline fun <reified T> decodeOrNull(raw: String): T? =
        runCatching { AppJson.withDefaults.decodeFromString<T>(raw) }.getOrNull()

    private fun invalidInputError(message: String): Map<String, Any?> =
        ToolErrorPayload.sanitized(ToolErrorCode.INVALID_INPUT, false, message, SourceStatus.SOURCE_UNAVAILABLE, knownSecrets)
            .toAdkErrorMap()

    private fun upstreamError(message: String, retryable: Boolean): Map<String, Any?> =
        ToolErrorPayload.sanitized(ToolErrorCode.UPSTREAM_5XX, retryable, message, SourceStatus.SOURCE_UNAVAILABLE, knownSecrets)
            .toAdkErrorMap()

    companion object {
        private val logger = LoggerFactory.getLogger(GovTechLocalTools::class.java)
        const val TOOL_SEARCH_SBIR = "search_sbir_awards"
        const val TOOL_LOOKUP_USASPENDING = "lookup_usaspending_awards"
        const val TOOL_SCORE_LANDSCAPE = "score_govtech_landscape"
        const val TOOL_SEARCH_DOCUMENTS = "search_documents"
    }
}
