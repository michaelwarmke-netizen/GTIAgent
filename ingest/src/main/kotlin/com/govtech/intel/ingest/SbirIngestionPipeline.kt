package com.govtech.intel.ingest

import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.resolution.CompanyNameNormalizer
import com.govtech.intel.resolution.DunsValidator
import com.govtech.intel.resolution.VendorKeyBuilder
import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVParser
import org.apache.commons.csv.CSVRecord
import org.duckdb.DuckDBConnection
import java.io.BufferedReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.Date
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.sqrt

data class IngestOptions(
    val csvPath: Path,
    val dbPath: Path = Path.of("data/sbir_intel.duckdb"),
    val agencyFilter: String? = "DOD",
    val minYear: Int? = 2020,
    val embedAll: Boolean = false,
    val skipEmbeddings: Boolean = false,
    val batchSize: Int = 100,
    val minRequiredRows: Int = 100_000,
    val maxParseFailureRatio: Double = 0.05,
)

data class IngestRunSummary(
    val runId: String,
    val csvSha256: String,
    val totalRows: Int,
    val invalidDunsCount: Int,
    val skippedAbstractCount: Int,
    val embeddedNewCount: Int,
    val embeddedReusedCount: Int,
)

private data class ParsedAwardRow(
    val awardKey: String,
    val awardAmountUsd: Double,
    val proposalAwardDate: LocalDate?,
    val contractEndDate: LocalDate?,
    val awardYear: Int,
    val phase: String,
    val program: String,
    val agency: String,
    val branch: String,
    val contract: String,
    val agencyTrackingNumber: String,
    val dunsRaw: String,
    val dunsClean: String?,
    val companyRaw: String,
    val normalizedCompanyName: String,
    val dbaAlias: String?,
    val awardTitle: String,
    val abstractText: String,
    val vendorKey: String,
)

class SbirIngestionPipeline(
    private val embeddingClient: EmbeddingClient? = null,
) {
    private val requiredHeaders = setOf(
        "Company",
        "Award Title",
        "Agency",
        "Phase",
        "Award Year",
        "Award Amount",
        "Duns",
        "Abstract",
    )

    private val dateFormats = listOf(
        DateTimeFormatter.ofPattern("MM/dd/yyyy"),
        DateTimeFormatter.ofPattern("M/d/yyyy"),
        DateTimeFormatter.ISO_LOCAL_DATE,
    )

    suspend fun ingest(options: IngestOptions): IngestRunSummary {
        require(Files.isRegularFile(options.csvPath)) { "SBIR CSV not found at ${options.csvPath}" }
        options.dbPath.parent?.let { Files.createDirectories(it) }

        val startedAt = Instant.now()
        val csvSha256 = sha256File(options.csvPath)
        val parsed = parseAndValidateCsv(options)

        DriverManager.getConnection("jdbc:duckdb:${options.dbPath.toAbsolutePath()}").use { conn ->
            ensureSchema(conn)
            val embedStats = if (options.skipEmbeddings || embeddingClient == null) {
                0 to 0
            } else {
                embedEligibleRows(conn, parsed.rows, options, embeddingClient)
            }
            stageAndSwapTables(conn, parsed.rows)

            val runId = UUID.randomUUID().toString()
            val summary = IngestRunSummary(
                runId = runId,
                csvSha256 = csvSha256,
                totalRows = parsed.rows.size,
                invalidDunsCount = parsed.invalidDunsCount,
                skippedAbstractCount = parsed.skippedAbstractCount,
                embeddedNewCount = embedStats.first,
                embeddedReusedCount = embedStats.second,
            )
            recordIngestionRun(conn, summary, startedAt, Instant.now())
            return summary
        }
    }

    private data class ParseResult(
        val rows: List<ParsedAwardRow>,
        val invalidDunsCount: Int,
        val skippedAbstractCount: Int,
    )

    private fun parseAndValidateCsv(options: IngestOptions): ParseResult {
        val rawRecords = mutableListOf<RawRow>()
        val dunsToCompanies = mutableMapOf<String, MutableSet<String>>()
        var parseFailures = 0
        var totalLines = 0

        Files.newBufferedReader(options.csvPath, StandardCharsets.UTF_8).use { reader ->
            val parser = buildCsvParser(reader)
            val headers = parser.headerMap.keys.map { it.trim() }.toSet()
            val missing = requiredHeaders - headers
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
                val tentativeDuns = DunsValidator.clean(parsed.dunsRaw)
                if (tentativeDuns != null) {
                    dunsToCompanies.getOrPut(tentativeDuns) { mutableSetOf() }.add(parsed.normalizedLegalName)
                }
            }
        }

        if (rawRecords.size < options.minRequiredRows) {
            throw IllegalStateException(
                "SBIR CSV parsed only ${rawRecords.size} valid rows, below minimum threshold ${options.minRequiredRows}",
            )
        }
        val failureRatio = if (totalLines == 0) 0.0 else parseFailures.toDouble() / totalLines.toDouble()
        if (failureRatio > options.maxParseFailureRatio) {
            throw IllegalStateException(
                "SBIR CSV parse failure ratio ${"%.2f".format(failureRatio * 100)}% exceeded limit ${"%.2f".format(options.maxParseFailureRatio * 100)}%",
            )
        }

        val overloadedDuns = DunsValidator.findOverloadedDuns(dunsToCompanies)
        val occurrenceCounter = mutableMapOf<String, Int>()
        var invalidDunsCount = 0
        var skippedAbstractCount = 0

        val rows = rawRecords.map { raw ->
            val dunsClean = DunsValidator.clean(raw.dunsRaw, overloadedDuns)
            if (raw.dunsRaw.isNotBlank() && dunsClean == null) invalidDunsCount++
            if (raw.abstractText.isBlank()) skippedAbstractCount++

            val baseFingerprint = listOf(
                raw.companyRaw,
                raw.agency,
                raw.phase,
                raw.awardYear.toString(),
                raw.contract,
                raw.agencyTrackingNumber,
                raw.awardTitle,
            ).joinToString("|")
            val occ = occurrenceCounter.merge(baseFingerprint, 1, Int::plus) ?: 1
            val awardKey = sha256String("$baseFingerprint|$occ")
            val vendorKey = VendorKeyBuilder.build(dunsClean, raw.normalizedLegalName)

            ParsedAwardRow(
                awardKey = awardKey,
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
                vendorKey = vendorKey,
            )
        }

        return ParseResult(rows, invalidDunsCount, skippedAbstractCount)
    }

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

    private fun CSVRecord.field(name: String): String =
        if (isMapped(name)) get(name).orEmpty() else ""

    private fun parseDollarAmount(raw: String): Double? {
        val cleaned = raw.trim().replace(",", "").replace("$", "")
        if (cleaned.isEmpty()) return 0.0
        return cleaned.toDoubleOrNull()
    }

    private fun parseDateOrNull(raw: String): LocalDate? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        for (formatter in dateFormats) {
            runCatching { return LocalDate.parse(trimmed, formatter) }
        }
        return null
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

    private fun ensureSchema(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS sbir_award_embeddings (
                    award_key VARCHAR PRIMARY KEY,
                    content_hash VARCHAR NOT NULL,
                    embedding_model VARCHAR NOT NULL,
                    embedding FLOAT[768] NOT NULL,
                    embedded_at TIMESTAMP NOT NULL
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS ingestion_runs (
                    run_id VARCHAR PRIMARY KEY,
                    csv_sha256 VARCHAR NOT NULL,
                    total_rows INT NOT NULL,
                    invalid_duns_count INT NOT NULL,
                    skipped_abstract_count INT NOT NULL,
                    embedded_new_count INT NOT NULL,
                    embedded_reused_count INT NOT NULL,
                    started_at TIMESTAMP NOT NULL,
                    completed_at TIMESTAMP NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    private suspend fun embedEligibleRows(
        conn: Connection,
        rows: List<ParsedAwardRow>,
        options: IngestOptions,
        client: EmbeddingClient,
    ): Pair<Int, Int> {
        val existingHashes = loadExistingContentHashes(conn)
        val eligible = rows.filter { row -> isEligibleForEmbedding(row, options) }

        val toEmbed = mutableListOf<Triple<String, String, String>>()
        var reusedCount = 0

        for (row in eligible) {
            val text = "${row.awardTitle}\n\n${row.abstractText}".take(6_000)
            val hash = sha256String(text)
            if (existingHashes[row.awardKey] == hash) {
                reusedCount++
                continue
            }
            toEmbed.add(Triple(row.awardKey, hash, text))
        }

        var embeddedNew = 0
        for (batch in toEmbed.chunked(options.batchSize)) {
            val vectors = client.embedBatch(batch.map { it.third }, EmbeddingTaskType.RETRIEVAL_DOCUMENT)
            upsertEmbeddings(conn, batch, vectors, client.modelName)
            embeddedNew += batch.size
        }
        return embeddedNew to reusedCount
    }

    private fun isEligibleForEmbedding(row: ParsedAwardRow, options: IngestOptions): Boolean {
        if (row.abstractText.isBlank()) return false
        if (options.embedAll) return true
        val agencyOk = options.agencyFilter == null ||
            options.agencyFilter.equals("all", ignoreCase = true) ||
            row.agency.equals(options.agencyFilter, ignoreCase = true)
        val yearOk = options.minYear == null || row.awardYear >= options.minYear
        return agencyOk && yearOk
    }

    private fun loadExistingContentHashes(conn: Connection): Map<String, String> {
        val hashes = mutableMapOf<String, String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT award_key, content_hash FROM sbir_award_embeddings").use { rs ->
                while (rs.next()) {
                    hashes[rs.getString(1)] = rs.getString(2)
                }
            }
        }
        return hashes
    }

    private fun upsertEmbeddings(
        conn: Connection,
        batch: List<Triple<String, String, String>>,
        vectors: List<FloatArray>,
        modelName: String,
    ) {
        val sql = """
            INSERT OR REPLACE INTO sbir_award_embeddings (
                award_key, content_hash, embedding_model, embedding, embedded_at
            ) VALUES (?, ?, ?, ?::FLOAT[768], ?)
        """.trimIndent()
        val now = Timestamp.from(Instant.now())
        conn.prepareStatement(sql).use { stmt ->
            batch.forEachIndexed { idx, (awardKey, hash, _) ->
                val vec = vectors[idx]
                val boxed = Array(vec.size) { i -> vec[i] }
                val sqlArray = conn.createArrayOf("FLOAT", boxed)
                try {
                    stmt.setString(1, awardKey)
                    stmt.setString(2, hash)
                    stmt.setString(3, modelName)
                    stmt.setObject(4, sqlArray)
                    stmt.setTimestamp(5, now)
                    stmt.executeUpdate()
                } finally {
                    sqlArray.free()
                }
            }
        }
    }

    private fun stageAndSwapTables(conn: Connection, rows: List<ParsedAwardRow>) {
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

        val embeddingsByVendor = loadVendorEmbeddingsCapped(conn)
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

    private fun loadVendorEmbeddingsCapped(conn: Connection): Map<String, List<FloatArray>> {
        val sql = """
            SELECT vendor_key, embedding
            FROM (
                SELECT a.vendor_key, e.embedding,
                       ROW_NUMBER() OVER (PARTITION BY a.vendor_key ORDER BY a.award_year DESC, a.award_key) AS rn
                FROM sbir_awards_staging a
                JOIN sbir_award_embeddings e ON e.award_key = a.award_key
            )
            WHERE rn <= 30
        """.trimIndent()

        val map = mutableMapOf<String, MutableList<FloatArray>>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                while (rs.next()) {
                    val vendorKey = rs.getString(1)
                    val arr = rs.getArray(2)?.array as? Array<*> ?: continue
                    val vec = FloatArray(arr.size) { i -> (arr[i] as Number).toFloat() }
                    map.getOrPut(vendorKey) { mutableListOf() }.add(vec)
                }
            }
        }
        return map
    }

    private fun stageVendorEntities(
        conn: Connection,
        rows: List<ParsedAwardRow>,
        embeddingsByVendor: Map<String, List<FloatArray>>,
    ) {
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

        val grouped = rows.groupBy { it.vendorKey }
        val insertSql = """
            INSERT INTO vendor_entities_staging VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        conn.prepareStatement(insertSql).use { stmt ->
            for ((vendorKey, vendorRows) in grouped) {
                val canonicalName = vendorRows.maxBy { it.awardYear }.companyRaw
                val dunsClean = vendorRows.firstNotNullOfOrNull { it.dunsClean }
                val aliases = vendorRows.flatMap { listOfNotNull(it.normalizedCompanyName, it.dbaAlias) }.distinct()
                val phase1Count = vendorRows.count { it.phase.equals("Phase I", ignoreCase = true) }
                val phase2Rows = vendorRows.filter { it.phase.equals("Phase II", ignoreCase = true) }
                val totalDollars = vendorRows.sumOf { it.awardAmountUsd }
                val latestP2End = phase2Rows.mapNotNull { it.contractEndDate }.maxOrNull()
                val latestP2Award = phase2Rows.mapNotNull { it.proposalAwardDate }.maxOrNull()
                val latestP2Year = phase2Rows.maxOfOrNull { it.awardYear }
                val vectors = embeddingsByVendor[vendorKey].orEmpty()
                val meanSim = computeMeanPairwiseCosine(vectors)

                stmt.setString(1, vendorKey)
                stmt.setString(2, canonicalName)
                stmt.setString(3, dunsClean)
                stmt.setString(4, aliases.joinToString("|"))
                stmt.setInt(5, vendorRows.size)
                stmt.setInt(6, phase1Count)
                stmt.setInt(7, phase2Rows.size)
                stmt.setDouble(8, totalDollars)
                if (latestP2End != null) stmt.setDate(9, Date.valueOf(latestP2End)) else stmt.setNull(9, java.sql.Types.DATE)
                if (latestP2Award != null) stmt.setDate(10, Date.valueOf(latestP2Award)) else stmt.setNull(10, java.sql.Types.DATE)
                if (latestP2Year != null) stmt.setInt(11, latestP2Year) else stmt.setNull(11, java.sql.Types.INTEGER)
                stmt.setInt(12, vectors.size)
                if (meanSim != null) stmt.setDouble(13, meanSim) else stmt.setNull(13, java.sql.Types.DOUBLE)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    private fun computeMeanPairwiseCosine(vectors: List<FloatArray>): Double? {
        if (vectors.size < 2) return null
        val norms = DoubleArray(vectors.size) { idx ->
            var sumSq = 0.0
            for (v in vectors[idx]) sumSq += v.toDouble() * v.toDouble()
            sqrt(sumSq)
        }
        var totalSim = 0.0
        var pairCount = 0
        for (i in vectors.indices) {
            for (j in i + 1 until vectors.size) {
                val denom = norms[i] * norms[j]
                if (denom == 0.0) continue
                var dot = 0.0
                for (k in vectors[i].indices) dot += vectors[i][k].toDouble() * vectors[j][k].toDouble()
                totalSim += dot / denom
                pairCount++
            }
        }
        return if (pairCount == 0) null else totalSim / pairCount.toDouble()
    }

    private fun recordIngestionRun(conn: Connection, summary: IngestRunSummary, startedAt: Instant, completedAt: Instant) {
        val sql = "INSERT INTO ingestion_runs VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, summary.runId)
            stmt.setString(2, summary.csvSha256)
            stmt.setInt(3, summary.totalRows)
            stmt.setInt(4, summary.invalidDunsCount)
            stmt.setInt(5, summary.skippedAbstractCount)
            stmt.setInt(6, summary.embeddedNewCount)
            stmt.setInt(7, summary.embeddedReusedCount)
            stmt.setTimestamp(8, Timestamp.from(startedAt))
            stmt.setTimestamp(9, Timestamp.from(completedAt))
            stmt.executeUpdate()
        }
    }

    private fun sha256String(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun sha256File(path: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
