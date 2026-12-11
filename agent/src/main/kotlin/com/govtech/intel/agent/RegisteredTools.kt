package com.govtech.intel.agent

import com.google.adk.kt.agents.Context
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import com.govtech.intel.model.VendorEvidence
import com.govtech.intel.resolution.CompanyNameNormalizer
import com.govtech.intel.scoring.LandscapeScorer
import com.govtech.intel.storage.SbirSearchPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate

/**
 * Local KSP-registered ADK tools for federal R&D grant search, government spending lookups,
 * and deterministic GovTech landscape scoring.
 */
class GovTechLocalTools(
    private val sbirSearch: SbirSearchPort,
    private val embeddingClient: EmbeddingClient?,
    private val usaSpendingLookup: UsaSpendingLookupPort,
    private val today: LocalDate = LocalDate.now(),
    private val knownSecrets: Collection<String> = emptyList(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Searches the read-only local federal R&D grant database (SBIR/STTR) using hybrid semantic and keyword matching.
     *
     * @param scopeJson Serialized ScopeSpec describing the Capability Area, semantic query, and keywords.
     * @param limit Maximum number of distinct companies to return (default 20).
     * @return JSON map containing serialized SbirIntel under "result", or a structured ToolErrorPayload under "error".
     */
    @Tool(name = TOOL_SEARCH_SBIR)
    suspend fun searchSbirAwards(
        @Param("Serialized ScopeSpec JSON for the target Capability Area.") scopeJson: String,
        @Param("Maximum number of distinct SBIR vendors to return.") limit: Int? = null,
    ): Map<String, Any?> {
        val scope = runCatching { json.decodeFromString<ScopeSpec>(scopeJson) }.getOrNull()
            ?: return invalidInputError("Invalid ScopeSpec JSON provided to $TOOL_SEARCH_SBIR.")

        val boundedLimit = (limit ?: 20).coerceIn(1, 50)
        return runCatching {
            val queryVector = runCatching {
                embeddingClient
                    ?.embedBatch(
                        listOf(scope.semanticQuery.ifBlank { scope.capabilityAreaSummary }),
                        EmbeddingTaskType.RETRIEVAL_QUERY,
                    )
                    ?.firstOrNull()
            }.getOrNull()

            val matches = sbirSearch.searchVendors(scope, queryVector, limit = boundedLimit)
            val intel = SbirIntel(vendors = matches)
            mapOf(
                "status" to "OK",
                "vendorCount" to matches.size,
                "result" to json.encodeToString(intel),
            )
        }.onFailure { if (it is CancellationException) throw it }.getOrElse { error ->
            ToolErrorPayload.sanitized(
                code = ToolErrorCode.UPSTREAM_5XX,
                retryable = false,
                rawMessage = error.message ?: "Local SBIR DuckDB search failed.",
                sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                knownSecrets = knownSecrets,
            ).toAdkErrorMap()
        }
    }

    /**
     * Queries USASpending v2 for production contracts, active DoD contract vehicles (IDVs), and top non-SBIR incumbents.
     *
     * @param scopeJson Serialized ScopeSpec JSON used for incumbent discovery filters.
     * @param sbirIntelJson Serialized SbirIntel JSON containing candidate SBIR companies to enrich.
     * @param incumbentLimit Maximum number of non-SBIR defense incumbents to discover (default 5).
     * @return JSON map containing serialized SpendIntel under "result", or a structured ToolErrorPayload under "error".
     */
    @Tool(name = TOOL_LOOKUP_USASPENDING)
    suspend fun lookupUsaSpendingAwards(
        @Param("Serialized ScopeSpec JSON used to discover non-SBIR incumbents.") scopeJson: String,
        @Param("Serialized SbirIntel JSON containing SBIR vendors to enrich.") sbirIntelJson: String,
        @Param("Maximum number of non-SBIR DoD incumbents to discover.") incumbentLimit: Int? = null,
    ): Map<String, Any?> {
        val scope = runCatching { json.decodeFromString<ScopeSpec>(scopeJson) }.getOrNull()
            ?: return invalidInputError("Invalid ScopeSpec JSON provided to $TOOL_LOOKUP_USASPENDING.")
        val sbirIntel = runCatching { json.decodeFromString<SbirIntel>(sbirIntelJson) }.getOrNull()
            ?: return invalidInputError("Invalid SbirIntel JSON provided to $TOOL_LOOKUP_USASPENDING.")

        val resolvedIncumbentLimit = (incumbentLimit ?: 5).coerceIn(1, 10)
        return runCatching {
            val normalizedByKey = sbirIntel.vendors.associate {
                it.vendorKey to CompanyNameNormalizer.normalize(it.canonicalName)
            }
            val sbirNormalizedNames = normalizedByKey.values.map { it.legalName }.toSet()

            val (vendorEntries, incumbents) = coroutineScope {
                val vendorJobs = sbirIntel.vendors.map { vendor ->
                    async {
                        val normalized = normalizedByKey.getValue(vendor.vendorKey)
                        val knownContracts = vendor.citations.map { it.identifier }.toSet()
                        val lookup = runCatching {
                            usaSpendingLookup.lookupVendor(
                                dunsClean = vendor.dunsClean,
                                normalizedName = normalized.legalName,
                                dbaAlias = normalized.dbaAlias,
                                knownSbirContracts = knownContracts,
                            )
                        }.onFailure { if (it is CancellationException) throw it }.getOrElse {
                            UsaSpendingLookupResult(
                                canonicalUei = null,
                                spendSummary = SpendSummary(
                                    sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                                    matchConfidence = MatchConfidence.UNRESOLVED,
                                ),
                                citations = emptyList(),
                            )
                        }
                        vendor.vendorKey to lookup
                    }
                }
                val incumbentsJob = async {
                    runCatching {
                        usaSpendingLookup.searchNonSbirIncumbents(scope, sbirNormalizedNames, limit = resolvedIncumbentLimit)
                    }.onFailure { if (it is CancellationException) throw it }.getOrElse { emptyList<NonSbirIncumbent>() }
                }
                vendorJobs.awaitAll() to incumbentsJob.await()
            }

            val byVendorKey = linkedMapOf<String, UsaSpendingLookupResult>()
            vendorEntries.forEach { (key, value) -> byVendorKey[key] = value }
            val spendIntel = SpendIntel(byVendorKey = byVendorKey, nonSbirIncumbents = incumbents)
            mapOf(
                "status" to "OK",
                "enrichedVendorCount" to byVendorKey.size,
                "incumbentCount" to incumbents.size,
                "result" to json.encodeToString(spendIntel),
            )
        }.onFailure { if (it is CancellationException) throw it }.getOrElse { error ->
            ToolErrorPayload.sanitized(
                code = ToolErrorCode.UPSTREAM_5XX,
                retryable = true,
                rawMessage = error.message ?: "USASpending lookup failed.",
                sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                knownSecrets = knownSecrets,
            ).toAdkErrorMap()
        }
    }

    /**
     * Deterministically computes Mill Risk Score, Phase II Window, Vendor Classifications, and Landscape Verdict.
     *
     * @param evidencesJson Serialized list of VendorEvidence records joined across SBIR, USPTO, and USASpending.
     * @param weightsJson Serialized ScoringWeights controlling vendor ranking order.
     * @param hitlIterations Number of completed human-in-the-loop weight adjustments.
     * @return JSON map containing serialized ScoredLandscape under "result", or a structured ToolErrorPayload under "error".
     */
    @Tool(name = TOOL_SCORE_LANDSCAPE)
    fun scoreGovtechLandscape(
        @Param("Serialized List<VendorEvidence> JSON joined across all datasets.") evidencesJson: String,
        @Param("Serialized ScoringWeights JSON controlling ranking priority.") weightsJson: String,
        @Param("Number of human-in-the-loop weight review iterations completed.") hitlIterations: Int? = null,
    ): Map<String, Any?> {
        val evidences = runCatching { json.decodeFromString<List<VendorEvidence>>(evidencesJson) }.getOrNull()
            ?: return invalidInputError("Invalid VendorEvidence list provided to $TOOL_SCORE_LANDSCAPE.")
        val weights = runCatching { json.decodeFromString<ScoringWeights>(weightsJson) }.getOrNull()
            ?: return invalidInputError("Invalid ScoringWeights JSON provided to $TOOL_SCORE_LANDSCAPE.")

        val landscape: ScoredLandscape = LandscapeScorer.score(
            evidences = evidences,
            weights = weights,
            today = today,
            hitlIterations = hitlIterations ?: 0,
        )
        return mapOf(
            "status" to "OK",
            "verdict" to landscape.landscapeVerdict.name,
            "vendorCount" to landscape.vendors.size,
            "result" to json.encodeToString(landscape),
        )
    }

    private fun invalidInputError(message: String): Map<String, Any?> =
        ToolErrorPayload.sanitized(
            code = ToolErrorCode.INVALID_INPUT,
            retryable = false,
            rawMessage = message,
            sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
            knownSecrets = knownSecrets,
        ).toAdkErrorMap()

    companion object {
        const val TOOL_SEARCH_SBIR = "search_sbir_awards"
        const val TOOL_LOOKUP_USASPENDING = "lookup_usaspending_awards"
        const val TOOL_SCORE_LANDSCAPE = "score_govtech_landscape"
    }
}

/**
 * Intercepts uncaught tool exceptions and converts them into a sanitized ToolErrorPayload map
 * under ADK's standard "error" key.
 */
class GovTechToolErrorCallback(
    private val knownSecrets: Collection<String> = emptyList(),
) : OnToolErrorCallback {
    override suspend fun call(
        context: ToolContext,
        tool: BaseTool,
        args: Map<String, Any?>,
        error: Throwable,
    ): CallbackChoice<Unit, Map<String, Any?>> {
        val code = classifyErrorCode(error)
        val payload = ToolErrorPayload.sanitized(
            code = code,
            retryable = code in setOf(
                ToolErrorCode.RATE_LIMITED,
                ToolErrorCode.UPSTREAM_TIMEOUT,
                ToolErrorCode.UPSTREAM_5XX,
                ToolErrorCode.MCP_DISCONNECTED,
            ),
            rawMessage = error.message ?: "Tool '${tool.name}' failed with ${error::class.simpleName}.",
            sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
            knownSecrets = knownSecrets,
        )
        return CallbackChoice.Break(payload.toAdkErrorMap())
    }

    companion object {
        fun classifyErrorCode(error: Throwable): ToolErrorCode {
            val msg = error.message.orEmpty().lowercase()
            return when {
                "401" in msg || "unauthorized" in msg || "403" in msg -> ToolErrorCode.AUTH_REJECTED
                "429" in msg || "rate limit" in msg -> ToolErrorCode.RATE_LIMITED
                "timeout" in msg || "timed out" in msg -> ToolErrorCode.UPSTREAM_TIMEOUT
                "blocked" in msg -> ToolErrorCode.TOOL_BLOCKED
                "connect" in msg || "refused" in msg || "disconnect" in msg -> ToolErrorCode.MCP_DISCONNECTED
                else -> ToolErrorCode.UPSTREAM_5XX
            }
        }
    }
}

/**
 * Executes a registered ADK BaseTool deterministically from a Graph workflow node,
 * routing uncaught exceptions through OnToolErrorCallback.
 */
object DeterministicToolExecutor {
    suspend fun execute(
        context: Context,
        tool: BaseTool,
        args: Map<String, Any?>,
        onToolError: OnToolErrorCallback,
    ): Map<String, Any?> {
        val toolContext = ToolContext(context.invocationContext)
        return try {
            val raw = tool.run(toolContext, args)
            unwrapToolResult(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            when (val choice = onToolError.call(toolContext, tool, args, e)) {
                is CallbackChoice.Break -> choice.value
                else -> ToolErrorPayload.sanitized(
                    code = GovTechToolErrorCallback.classifyErrorCode(e),
                    retryable = false,
                    rawMessage = e.message ?: "Tool execution failed.",
                    sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                ).toAdkErrorMap()
            }
        }
    }

    private fun unwrapToolResult(raw: Any?): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        val outer = raw as? Map<String, Any?> ?: return mapOf("result" to raw)
        @Suppress("UNCHECKED_CAST")
        val nested = outer[BaseTool.RESULT_KEY] as? Map<String, Any?>
        return nested ?: outer
    }
}
