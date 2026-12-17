/**
 * Parses and validates SBIR.gov bulk CSV exports, normalizes company names,
 * filters overloaded or sentinel DUNS numbers, and builds deterministic award keys.
 */
package com.govtech.intel.ingest

import com.govtech.intel.resolution.CompanyNameNormalizer
import com.govtech.intel.resolution.DunsValidator
import com.govtech.intel.resolution.VendorKeyBuilder
import com.govtech.intel.security.Hashing
import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVParser
import org.apache.commons.csv.CSVRecord
import java.io.BufferedReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.LocalDate
import java.time.format.DateTimeFormatter

internal object SbirCsvParser {
    private val requiredHeaders = setOf(
        "Company", "Award Title", "Agency", "Phase", "Award Year", "Award Amount", "Duns", "Abstract",
    )
    private val dateFormats = listOf(
        DateTimeFormatter.ofPattern("MM/dd/yyyy"),
        DateTimeFormatter.ofPattern("M/d/yyyy"),
        DateTimeFormatter.ISO_LOCAL_DATE,
    )

    private data class RawRow(
        val companyRaw: String,
        val normalizedLegalName: String,
        val dbaAlias: String?,
        val awardTitle: String,
        val agency: String,
        val branch: String,
        val phase: String,
        val program: String,
        val agencyTrackingNumber: String,
        val contract: String,
        val proposalAwardDate: LocalDate?,
        val contractEndDate: LocalDate?,
        val awardYear: Int,
        val awardAmountUsd: Double,
        val dunsRaw: String,
        val abstractText: String,
    )

    fun parseAndValidate(options: IngestOptions): ParseResult {
        val rawRecords = mutableListOf<RawRow>()
        val dunsToCompanies = mutableMapOf<String, MutableSet<String>>()
        var parseFailures = 0
        var totalLines = 0

        Files.newBufferedReader(options.csvPath, StandardCharsets.UTF_8).use { reader ->
            val parser = buildCsvParser(reader)
            val missing = requiredHeaders - parser.headerMap.keys.map { it.trim() }.toSet()
            if (missing.isNotEmpty()) {
                throw IllegalArgumentException("Missing required CSV header(s): ${missing.sorted().joinToString(", ")}")
            }
            for (record in parser) {
                totalLines++
                val parsed = parseRawRecord(record)
                if (parsed == null) {
                    parseFailures++
                    continue
                }
                rawRecords.add(parsed)
                DunsValidator.clean(parsed.dunsRaw)?.let { duns ->
                    dunsToCompanies.getOrPut(duns) { mutableSetOf() }.add(parsed.normalizedLegalName)
                }
            }
        }

        validateRowCounts(rawRecords.size, parseFailures, totalLines, options)
        return finalizeRows(rawRecords, DunsValidator.findOverloadedDuns(dunsToCompanies))
    }

    private fun validateRowCounts(validCount: Int, failures: Int, totalLines: Int, options: IngestOptions) {
        if (validCount < options.minRequiredRows) {
            throw IllegalStateException(
                "SBIR CSV parsed only $validCount valid rows, below minimum threshold ${options.minRequiredRows}",
            )
        }
        val failureRatio = if (totalLines == 0) 0.0 else failures.toDouble() / totalLines.toDouble()
        if (failureRatio > options.maxParseFailureRatio) {
            throw IllegalStateException(
                "SBIR CSV parse failure ratio ${"%.2f".format(failureRatio * 100)}% exceeded limit ${"%.2f".format(options.maxParseFailureRatio * 100)}%",
            )
        }
    }

    private fun finalizeRows(rawRecords: List<RawRow>, overloadedDuns: Set<String>): ParseResult {
        val occurrenceCounter = mutableMapOf<String, Int>()
        var invalidDunsCount = 0
        var skippedAbstractCount = 0

        val rows = rawRecords.map { raw ->
            val dunsClean = DunsValidator.clean(raw.dunsRaw, overloadedDuns)
            if (raw.dunsRaw.isNotBlank() && dunsClean == null) invalidDunsCount++
            if (raw.abstractText.isBlank()) skippedAbstractCount++

            val baseFingerprint = listOf(
                raw.companyRaw, raw.agency, raw.phase, raw.awardYear.toString(),
                raw.contract, raw.agencyTrackingNumber, raw.awardTitle,
            ).joinToString("|")
            val occ = occurrenceCounter.merge(baseFingerprint, 1, Int::plus) ?: 1

            ParsedAwardRow(
                awardKey = Hashing.sha256Hex("$baseFingerprint|$occ"),
                awardAmountUsd = raw.awardAmountUsd,
                proposalAwardDate = raw.proposalAwardDate,
                contractEndDate = raw.contractEndDate,
                awardYear = raw.awardYear,
                phase = raw.phase,
                program = raw.program,
                agency = raw.agency,
                branch = raw.branch,
                contract = raw.contract,
                agencyTrackingNumber = raw.agencyTrackingNumber,
                dunsRaw = raw.dunsRaw,
                dunsClean = dunsClean,
                companyRaw = raw.companyRaw,
                normalizedCompanyName = raw.normalizedLegalName,
                dbaAlias = raw.dbaAlias,
                awardTitle = raw.awardTitle,
                abstractText = raw.abstractText,
                vendorKey = VendorKeyBuilder.build(dunsClean, raw.normalizedLegalName),
            )
        }
        return ParseResult(rows, invalidDunsCount, skippedAbstractCount)
    }

    private fun parseRawRecord(record: CSVRecord): RawRow? {
        val companyRaw = record.field("Company").trim()
        val year = record.field("Award Year").trim().toIntOrNull() ?: return null
        val amount = parseDollarAmount(record.field("Award Amount")) ?: return null
        if (companyRaw.isEmpty()) return null

        val normalized = CompanyNameNormalizer.normalize(companyRaw)
        return RawRow(
            companyRaw = companyRaw,
            normalizedLegalName = normalized.legalName,
            dbaAlias = normalized.dbaAlias,
            awardTitle = record.field("Award Title").trim(),
            agency = record.field("Agency").trim(),
            branch = record.field("Branch").trim(),
            phase = record.field("Phase").trim(),
            program = record.field("Program").trim(),
            agencyTrackingNumber = record.field("Agency Tracking Number").trim(),
            contract = record.field("Contract").trim(),
            proposalAwardDate = parseDateOrNull(record.field("Proposal Award Date")),
            contractEndDate = parseDateOrNull(record.field("Contract End Date")),
            awardYear = year,
            awardAmountUsd = amount,
            dunsRaw = record.field("Duns").trim(),
            abstractText = record.field("Abstract").trim(),
        )
    }

    private fun CSVRecord.field(name: String): String = if (isMapped(name)) get(name).orEmpty() else ""

    private fun parseDollarAmount(raw: String): Double? {
        val cleaned = raw.trim().replace(",", "").replace("$", "")
        return if (cleaned.isEmpty()) 0.0 else cleaned.toDoubleOrNull()
    }

    private fun parseDateOrNull(raw: String): LocalDate? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return dateFormats.firstNotNullOfOrNull { fmt -> runCatching { LocalDate.parse(trimmed, fmt) }.getOrNull() }
    }

    private fun buildCsvParser(reader: BufferedReader): CSVParser =
        CSVFormat.DEFAULT.builder()
            .setHeader()
            .setSkipHeaderRecord(true)
            .setIgnoreHeaderCase(true)
            .setTrim(true)
            .setIgnoreEmptyLines(true)
            .get()
            .parse(reader)
}
