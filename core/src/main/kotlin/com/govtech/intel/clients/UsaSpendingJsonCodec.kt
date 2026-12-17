/**
 * JSON request builders and response parsers for the USASpending.gov v2 API.
 */
package com.govtech.intel.clients

import com.govtech.intel.model.AppJson
import com.govtech.intel.model.ScopeSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal object UsaSpendingJsonCodec {
    private val awardFields = listOf(
        "Award ID",
        "Recipient Name",
        "Recipient UEI",
        "Award Amount",
        "Start Date",
        "End Date",
        "Awarding Agency",
        "Awarding Sub Agency",
        "Description",
        "generated_internal_id",
    )

    fun recipientSearchPayload(recipients: List<String>, awardTypeCodes: List<String>, limit: Int): String =
        buildJsonObject {
            put(
                "filters",
                buildJsonObject {
                    put("award_type_codes", JsonArray(awardTypeCodes.map(::JsonPrimitive)))
                    put("recipient_search_text", JsonArray(recipients.map(::JsonPrimitive)))
                },
            )
            putCommonSearchFields(limit)
        }.toString()

    fun landscapeSearchPayload(scope: ScopeSpec, awardTypeCodes: List<String>, limit: Int): String =
        buildJsonObject {
            put(
                "filters",
                buildJsonObject {
                    put("award_type_codes", JsonArray(awardTypeCodes.map(::JsonPrimitive)))
                    put(
                        "agencies",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "awarding")
                                    put("tier", "toptier")
                                    put("name", "Department of Defense")
                                },
                            )
                        },
                    )
                    if (scope.keywords.isNotEmpty()) {
                        put("keywords", JsonArray(scope.keywords.take(5).map(::JsonPrimitive)))
                    }
                    if (scope.naicsCodes.isNotEmpty()) {
                        put("naics_codes", JsonArray(scope.naicsCodes.map(::JsonPrimitive)))
                    }
                    if (scope.pscCodes.isNotEmpty()) {
                        put("psc_codes", JsonArray(scope.pscCodes.map(::JsonPrimitive)))
                    }
                },
            )
            putCommonSearchFields(limit)
        }.toString()

    fun idvActivityPayload(generatedInternalId: String): String =
        buildJsonObject {
            put("award_id", generatedInternalId)
            put("limit", 10)
            put("page", 1)
            put("hide_edge_cases", true)
        }.toString()

    fun parseAwardRows(body: String, isIdv: Boolean): List<AwardRow> {
        val root = runCatching { AppJson.default.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"]?.jsonArray ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val awardId = obj["Award ID"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val agency = obj["Awarding Agency"]?.jsonPrimitive?.content.orEmpty()
            AwardRow(
                awardId = awardId,
                recipientName = obj["Recipient Name"]?.jsonPrimitive?.content.orEmpty(),
                uei = obj["Recipient UEI"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                awardAmount = obj["Award Amount"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                isDod = agency.contains("Defense", ignoreCase = true) || agency.equals("DOD", ignoreCase = true),
                isIdv = isIdv,
                generatedInternalId = obj["generated_internal_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
            )
        }
    }

    fun hasActivityResults(body: String): Boolean =
        !runCatching { AppJson.default.parseToJsonElement(body).jsonObject["results"]?.jsonArray }
            .getOrNull()
            .isNullOrEmpty()

    fun parseResearchCode(body: String): String? {
        val root = runCatching { AppJson.default.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        return root["latest_transaction_contract_data"]
            ?.jsonObject
            ?.get("research")
            ?.jsonPrimitive
            ?.content
            ?.uppercase()
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putCommonSearchFields(limit: Int) {
        put("fields", JsonArray(awardFields.map(::JsonPrimitive)))
        put("page", 1)
        put("limit", limit)
        put("sort", "Award Amount")
        put("order", "desc")
    }
}
